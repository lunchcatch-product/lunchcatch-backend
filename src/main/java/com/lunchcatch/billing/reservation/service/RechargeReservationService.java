package com.lunchcatch.billing.reservation.service;

import com.lunchcatch.billing.deduction.repository.DeductionResultRepository;
import com.lunchcatch.billing.entity.PointLedger;
import com.lunchcatch.billing.repository.PointAccountRepository;
import com.lunchcatch.billing.repository.PointLedgerRepository;
import com.lunchcatch.billing.reservation.dto.PointCharged;
import com.lunchcatch.billing.contract.RechargeReservedEvent;
import com.lunchcatch.billing.reservation.dto.RechargeReserveIncreased;
import com.lunchcatch.billing.reservation.entity.BudgetDailyPlan;
import com.lunchcatch.billing.reservation.repository.BudgetDailyPlanRepository;
import com.lunchcatch.campaign.contract.CampaignFundingUpdater;
import com.lunchcatch.campaign.contract.CampaignInfo;
import com.lunchcatch.campaign.contract.CampaignQueryService;
import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.contract.Cause;
import com.lunchcatch.campaign.contract.FundingJudgement;
import com.lunchcatch.campaign.contract.Judgement;
import com.lunchcatch.campaign.contract.PauseReason;
import com.lunchcatch.global.logging.TransactionLogging;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/*
 * 충전 직후 재예약이다(V52 102행 (5)·51행, 배치 설계 I-03). 재예약 워커(RechargeReservationRetryService)가
 * 승인이 남긴 재예약 대기 행을 집어 자기 트랜잭션으로 부른다.
 *
 * 서빙이 하루 종일이라 시각 제한이 없다. 대상은 이 점주의 PAUSED(NO_POINTS) 캠페인 중 집행 기간 안이고 그날
 * 계획 행이 있는 것뿐이다. 00:00 예약이 아직 돌지 않아 계획이 없는 캠페인은 건너뛰고, 그 예약이 충전 뒤 잔액으로
 * 배분한다. 00:00 예약과 겹쳐도 둘 다 점주 계정 행을 먼저 잠가서 차례로 돈다.
 *
 * 한 트랜잭션이고 점주 계정 행을 먼저 잠근다. 캠페인 ID 오름차순으로 잔액이 남는 대로 채운다.
 *
 * 계정 행을 첫 조회로 잠근 뒤 영업일과 후보를 읽는다. 잠금을 기다리는 동안 만든 REPEATABLE READ 스냅샷을
 * 재사용하지 않아 최신 잔액과 영업일 안에서만 예약한다. 캠페인마다 원장을 쓰기 직전에
 * `CampaignQueryService.findByIdForUpdate`로 그 캠페인 하나도 다시 잠그고 최신 상태를 확인한다(#378).
 * 이미 재개됐거나 관리자·점주가 중단했거나 종료됐으면 건너뛴다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RechargeReservationService {

    private final Clock clock;
    private final CampaignQueryService campaignQuery;
    private final CampaignFundingUpdater fundingUpdater;
    private final PointAccountRepository accountRepository;
    private final PointLedgerRepository ledgerRepository;
    private final DeductionResultRepository deductionRepository;
    private final BudgetDailyPlanRepository planRepository;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserve(PointCharged charged) {
        accountRepository.lockByOwnerId(charged.ownerId());
        LocalDate businessDate = LocalDate.now(clock);
        List<CampaignInfo> targets = campaignQuery
                .findByOwnerIdAndStatusIn(charged.ownerId(), List.of(CampaignStatus.PAUSED)).stream()
                .filter(campaign -> campaign.pauseReason() == PauseReason.NO_POINTS)
                .filter(campaign -> isExecutingOn(campaign, businessDate))
                .sorted(Comparator.comparing(CampaignInfo::campaignId))
                .toList();
        if (targets.isEmpty()) {
            return;
        }
        long remaining = balanceOf(charged.ownerId());
        LocalDateTime now = LocalDateTime.now(clock);
        for (CampaignInfo campaign : targets) {
            remaining = reserveFor(charged, businessDate, campaign, remaining, now);
        }
    }

    /*
     * 계획이 없으면 건너뛴다. 있으면 캠페인을 잠그고(findByIdForUpdate, #378) 최신 상태를 다시 읽는다 —
     * 후보를 읽은 뒤 계정 행 잠금을 기다리는 동안 다른 트랜잭션이 같은 캠페인을 이미 재개했거나
     * 관리자·점주가 중단했거나 종료시켰을 수 있다. 그 경우 더 이상 대상이 아니므로 건너뛴다.
     * 해제가 끝난 계획도 건너뛴다. 시계가 늦은 서버는 자정 뒤에도 전날 계획을 고를 수 있는데, 그때 늘린 몫은 해제할 곳이 없다(#84).
     * 늘어난 몫이 없으면 그대로 두고, 어느 경우든 남은 잔액을 돌려준다.
     */
    private long reserveFor(PointCharged charged, LocalDate businessDate, CampaignInfo campaign,
                            long remaining, LocalDateTime now) {
        Optional<BudgetDailyPlan> maybePlan = planRepository.findByCampaignIdAndBusinessDate(
                campaign.campaignId(), businessDate);
        if (maybePlan.isEmpty()) {
            return remaining;
        }
        BudgetDailyPlan plan = maybePlan.get();
        if (plan.getReleasedAt() != null) {
            return remaining;
        }
        CampaignInfo latest = campaignQuery.findByIdForUpdate(campaign.campaignId()).orElse(null);
        if (latest == null || latest.status() != CampaignStatus.PAUSED || latest.pauseReason() != PauseReason.NO_POINTS) {
            return remaining;
        }
        long newReserved = Math.min(dailyBudgetOf(latest), plan.getDailyBudget() + remaining);
        long delta = newReserved - plan.getDailyBudget();
        if (delta <= 0) {
            return remaining;
        }
        PointLedger reserve = PointLedger.rechargeReserve(
                charged.ownerId(), charged.paymentId(), latest.campaignId(), businessDate, delta);
        int inserted = ledgerRepository.insertRechargeReserveIfAbsent(reserve.getOwnerId(), reserve.getPaymentId(),
                reserve.getCampaignId(), reserve.getBusinessDate(), reserve.getAmount(), now);
        if (inserted == 0) {
            // 같은 결제의 이벤트가 두 번 왔다. 이미 반영됐으므로 잔액도 다시 빼지 않는다
            return remaining;
        }
        plan.increaseDailyBudget(newReserved);
        eventPublisher.publishEvent(new RechargeReserveIncreased(latest.campaignId(), businessDate, newReserved));
        // 광고 서빙이 같은 트랜잭션에서 그 캠페인의 후보 예산을 고친다. 재개 판정보다 먼저 보내 재개된 후보가 새 예약액을 갖는다(#1540)
        eventPublisher.publishEvent(new RechargeReservedEvent(latest.campaignId(), businessDate, newReserved, plan.getUnitPrice()));
        if (newReserved >= plan.getUnitPrice()) {
            notifyResume(charged, businessDate, latest, plan, newReserved);
        }
        TransactionLogging.afterCommit(() -> log.info(
                "event=BILLING_RECHARGE_RESERVE_DONE businessDate={} campaignId={} paymentId={} delta={} newReserved={}",
                businessDate, latest.campaignId(), charged.paymentId(), delta, newReserved));
        return remaining - delta;
    }

    private void notifyResume(PointCharged charged, LocalDate businessDate, CampaignInfo campaign,
                              BudgetDailyPlan plan, long newReserved) {
        long todaySpend = deductionRepository.sumBilledForCampaignOn(campaign.campaignId(), businessDate);
        fundingUpdater.applyFundingJudgement(new FundingJudgement(campaign.campaignId(), charged.ownerId(),
                businessDate, Judgement.RESUME, Cause.RECHARGE, newReserved, plan.getUnitPrice(),
                dailyBudgetOf(campaign), todaySpend));
    }

    private static boolean isExecutingOn(CampaignInfo campaign, LocalDate businessDate) {
        return !businessDate.isBefore(campaign.startDate()) && !businessDate.isAfter(campaign.endDate());
    }

    // 서빙 대상이었던 캠페인은 하루 예산이 정해져 있다. 비어 있으면 캠페인 쪽 데이터가 어긋난 것이라 단계를 멈춘다
    private static long dailyBudgetOf(CampaignInfo campaign) {
        if (campaign.dailyBudget() == null) {
            throw new IllegalStateException("하루 예산이 없는 캠페인입니다. campaignId=" + campaign.campaignId());
        }
        return campaign.dailyBudget();
    }

    // 잔액이 음수면 0 으로 보고 ERROR 로 남긴다. 원장이 어긋났다는 신호지만 재예약을 멈출 이유는 아니다
    private long balanceOf(Long ownerId) {
        long balance = ledgerRepository.sumBalance(ownerId);
        if (balance < 0) {
            log.error("event=BILLING_RECHARGE_RESERVE_NEGATIVE_BALANCE ownerId={} balance={}", ownerId, balance);
            return 0L;
        }
        return balance;
    }
}
