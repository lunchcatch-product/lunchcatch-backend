package com.lunchcatch.campaign.service;

import com.lunchcatch.campaign.entity.ActorType;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.repository.CampaignRepository;
import com.lunchcatch.ops.scheduler.PartialStepFailureException;
import com.lunchcatch.ops.scheduler.TargetFailures;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/*
 * 00:00 묶음에서 캠페인이 맡는 두 단계의 일이다(#569, 요구사항명세서 FR-099 (1), (2)).
 *
 * 캠페인마다 CampaignStatusService 의 전이를 따로 부른다. 전이 하나가 자기 트랜잭션과 행 잠금을 가지므로 여기는
 * 트랜잭션을 열지 않는다. 한 캠페인이 실패해도 나머지는 계속 처리하고, 끝에서 실패가 하나라도 있으면 예외를 던져 단계를
 * 실패시킨다. 수동 재실행이 같은 영업일로 다시 돌 때 이미 끝난 캠페인은 대상에서 빠져 결과가 같다(멱등).
 *
 * 종료와 시작의 일부 실패는 묶음을 멈추지 않는다(PartialStepFailureException, #1544). 종료하지 못한 캠페인은 집행 기간으로,
 * 시작하지 못한 캠페인은 상태로 예약과 후보 적재에서 빠진다. 예산 변경의 실패는 묶음을 멈춘다. 이어가면 점주가 낮춘
 * 예산이 적용되지 않은 채 예전의 큰 예산으로 예약되고 과금된다.
 * 실패의 원인을 예외에 담아, 일시적 오류면 실행기가 단계를 먼저 다시 돌린다.
 *
 * 다만 StoreSummaryRejectedException 은 캠페인 하나의 데이터 오류로 보고(예: 할인 대상 메뉴가 그 가게 메뉴가 아니라 가게
 * 요약 갱신이 거부됨, #842) 그 캠페인만 건너뛰고 ERROR 로그를 남긴다. 단계는 실패시키지 않는다. 캠페인 하나의 데이터
 * 때문에 전체 정산이 멈추면 다른 점주의 예약과 차감까지 막히기 때문이다. 건너뛴 캠페인은 전이 트랜잭션이 되돌아가 이전
 * 상태로 남고, 다음 실행이 다시 시도한다. 운영이 데이터를 고칠 때까지 같은 로그가 매일 남는다. 그 밖의 예외는 일반
 * IllegalArgumentException 도 코드 버그일 수 있어 건너뛰지 않고 실패로 모아 단계를 실패시킨다(#989).
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class CampaignDailyTransitionService {

    private final CampaignRepository campaignRepository;
    private final CampaignStatusService campaignStatusService;

    /*
     * 집행 기간이 끝난 ACTIVE, PAUSED 캠페인과 시작 전에 기간이 지나 버린 SCHEDULED 캠페인(#902)을 ENDED 로 바꾼다. 종료한
     * 개수를 돌려준다(데이터 오류로 건너뛴 것은 뺀다). SCHEDULED 는 시작 대상에도 종료 대상에도 들지 못해 남는 일이 없게 같은
     * 단계에서 함께 처리한다. 목록을 읽은 뒤 취소되거나 다시 예약돼 실제로 바뀌지 않은 SCHEDULED 는 개수에 세지 않는다.
     */
    public int endExpired(LocalDate businessDate) {
        TargetFailures failed = new TargetFailures();
        int ended = 0;
        for (Long campaignId : campaignRepository.findIdsToEnd(businessDate)) {
            try {
                campaignStatusService.end(campaignId, ActorType.SYSTEM, businessDate);
                ended++;
            } catch (StoreSummaryRejectedException e) {
                log.error("event=CAMPAIGN_DAILY_END_SKIPPED reason=DATA_ERROR campaignId={} businessDate={} detail={}",
                        campaignId, businessDate, e.getMessage());
            } catch (RuntimeException e) {
                log.error("event=CAMPAIGN_DAILY_END_FAILED campaignId={} businessDate={}", campaignId, businessDate, e);
                failed.add(campaignId, e);
            }
        }
        for (Long campaignId : campaignRepository.findScheduledIdsToEnd(businessDate)) {
            try {
                if (campaignStatusService.endExpiredScheduled(campaignId, businessDate)) {
                    ended++;
                }
            } catch (StoreSummaryRejectedException e) {
                log.error("event=CAMPAIGN_DAILY_END_SKIPPED reason=DATA_ERROR campaignId={} businessDate={} detail={}",
                        campaignId, businessDate, e.getMessage());
            } catch (RuntimeException e) {
                log.error("event=CAMPAIGN_DAILY_END_FAILED campaignId={} businessDate={}", campaignId, businessDate, e);
                failed.add(campaignId, e);
            }
        }
        failPartiallyIfAny("END_EXPIRED", failed, businessDate);
        return ended;
    }

    /*
     * 집행 시작일이 된 SCHEDULED 캠페인을 ACTIVE 로 바꾸고, 같은 가게에 아직 ACTIVE 인 다른 캠페인은 먼저 ENDED 로
     * 바꾼다(요구사항명세서 FR-044). 켜기 전에 포스터와 그 포스터의 검수 PASS 를 확인하고, 없으면 DRAFT 로 되돌려 켜지도 않고
     * 기존 ACTIVE 도 종료하지 않는다(#102). 되돌린 캠페인은 시작한 개수에 세지 않는다.
     *
     * 기존 캠페인을 끝내는 것과 새 캠페인을 켜는 것은 서로 다른 트랜잭션이라, 그 사이에
     * 실패하면 기존 캠페인만 끝난 채로 남는다. 이 단계가 실패로 끝나고 다시 돌 때 새 캠페인이 이어서 켜진다.
     */
    public int startScheduled(LocalDate businessDate) {
        List<Campaign> campaigns = campaignRepository.findToStart(businessDate);
        TargetFailures failed = new TargetFailures();
        int started = 0;
        for (Campaign campaign : campaigns) {
            try {
                if (campaignStatusService.revertToDraftIfUnreviewed(campaign.getId())) {
                    // 전이 트랜잭션이 커밋된 뒤에 남긴다. 커밋이 실패하면 예외가 여기까지 올라와 이 로그는 찍히지 않는다.
                    log.warn("event=CAMPAIGN_DAILY_START_REVERTED reason=UNREVIEWED_POSTER campaignId={} businessDate={}",
                            campaign.getId(), businessDate);
                    continue;
                }
                for (Long otherId : campaignRepository.findOtherActiveIdsByStoreId(campaign.getStoreId(), campaign.getId())) {
                    campaignStatusService.end(otherId, ActorType.SYSTEM, businessDate);
                }
                campaignStatusService.activate(campaign.getId(), businessDate);
                started++;
            } catch (StoreSummaryRejectedException e) {
                log.error("event=CAMPAIGN_DAILY_START_SKIPPED reason=DATA_ERROR campaignId={} businessDate={} detail={}",
                        campaign.getId(), businessDate, e.getMessage());
            } catch (RuntimeException e) {
                log.error("event=CAMPAIGN_DAILY_START_FAILED campaignId={} businessDate={}",
                        campaign.getId(), businessDate, e);
                failed.add(campaign.getId(), e);
            }
        }
        failPartiallyIfAny("START_SCHEDULED", failed, businessDate);
        return started;
    }

    /*
     * 하루 예산 변경 예약(pendingDailyBudget)이 있는 ACTIVE 캠페인에 그 값을 적용한다(#840). 캠페인마다 자기 트랜잭션과
     * 행 잠금 아래에서 적용하고, 하나가 실패해도 나머지를 처리한 뒤 단계를 실패시킨다. 적용한 개수를 돌려준다.
     */
    public int applyPendingDailyBudgets(LocalDate businessDate) {
        List<Long> campaignIds = campaignRepository.findIdsWithPendingDailyBudget();
        TargetFailures failed = new TargetFailures();
        int applied = 0;
        for (Long campaignId : campaignIds) {
            try {
                if (campaignStatusService.applyPendingDailyBudget(campaignId)) {
                    applied++;
                }
            } catch (RuntimeException e) {
                log.error("event=CAMPAIGN_DAILY_BUDGET_APPLY_FAILED campaignId={} businessDate={}",
                        campaignId, businessDate, e);
                failed.add(campaignId, e);
            }
        }
        if (!failed.isEmpty()) {
            throw new IllegalStateException(describe("APPLY_PENDING_BUDGET", failed, businessDate), failed.cause());
        }
        return applied;
    }

    private static void failPartiallyIfAny(String step, TargetFailures failed, LocalDate businessDate) {
        if (!failed.isEmpty()) {
            throw new PartialStepFailureException(describe(step, failed, businessDate), failed.cause());
        }
    }

    private static String describe(String step, TargetFailures failed, LocalDate businessDate) {
        return "campaign daily transition failed: step=" + step + " businessDate=" + businessDate
                + " failedCount=" + failed.targetIds().size() + " campaignIds=" + failed.targetIds();
    }
}
