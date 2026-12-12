package com.lunchcatch.campaign.service;

import com.lunchcatch.campaign.contract.CampaignFundingUpdater;
import com.lunchcatch.campaign.contract.FundingJudgement;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/*
 * 정산의 FundingJudgement를 캠페인 상태 전이로 옮긴다. 금액과 판정 계기는 캠페인이 보관하지
 * 않고 CampaignStatusLog.reason에 감사용으로만 남긴다.
 *
 * 가게가 요약을 거부한 캠페인(할인 대상 메뉴가 그 가게 메뉴가 아님)은 건너뛴다(#1524). 종료, 시작, 가게 요약 단계와 같은
 * 규칙이다. 예외를 올리면 데이터를 고칠 때까지 00:00 묶음이 매일 FAILED 로 닫히고, 충전 재예약은 같은 점주의 다른
 * 캠페인까지 되돌아간다. 건너뛴 캠페인은 판정 전 상태로 남고, 후보 적재도 같은 조건으로 빼서 광고가 나가지 않는다.
 *
 * 충전 재예약에서 건너뛴 캠페인의 예약은 커밋되고 다음 날 00:00 해제 때 점주에게 돌아온다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CampaignFundingUpdaterImpl implements CampaignFundingUpdater {

    private final CampaignStatusService campaignStatusService;

    @Override
    public void applyFundingJudgement(FundingJudgement judgement) {
        try {
            apply(judgement);
        } catch (StoreSummaryRejectedException e) {
            log.error("event=CAMPAIGN_FUNDING_JUDGEMENT_SKIPPED reason=DATA_ERROR campaignId={} businessDate={} judgement={} detail={}",
                    judgement.campaignId(), judgement.businessDate(), judgement.judgement(), e.getMessage(), e);
        }
    }

    private void apply(FundingJudgement judgement) {
        String note = judgementNote(judgement);
        switch (judgement.judgement()) {
            case NO_POINTS -> campaignStatusService.pauseFromFunding(
                    judgement.campaignId(), judgement.businessDate(), note);
            case RESUME -> campaignStatusService.resumeFromFunding(
                    judgement.campaignId(), judgement.businessDate(), note);
            case OK -> { }
        }
    }

    private String judgementNote(FundingJudgement judgement) {
        return "cause=%s reservedAmount=%d unitPrice=%d configuredDailyBudget=%d todaySpend=%d".formatted(
                judgement.cause(), judgement.reservedAmount(), judgement.unitPrice(),
                judgement.configuredDailyBudget(), judgement.todaySpend());
    }
}
