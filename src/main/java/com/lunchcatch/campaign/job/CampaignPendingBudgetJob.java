package com.lunchcatch.campaign.job;

import com.lunchcatch.campaign.service.CampaignDailyTransitionService;
import com.lunchcatch.ops.scheduler.DailyJob;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/*
 * 00:00 묶음에서 ACTIVE 캠페인이 예약해 둔 하루 예산 변경을 적용한다(#840). 정산의 일일 예약(DailyReservationJob, 50)이
 * 새 하루 예산으로 예약하도록 그보다 앞에 둔다. 캠페인 전환(10, 20), 가게 요약(30) 뒤이고 정산 첫 단계(40) 앞이다.
 */
@Component
@Order(35)
@RequiredArgsConstructor
public class CampaignPendingBudgetJob implements DailyJob {

    static final String JOB_NAME = "CAMPAIGN_APPLY_PENDING_BUDGET";

    private final CampaignDailyTransitionService transitions;

    @Override
    public String jobName() {
        return JOB_NAME;
    }

    @Override
    public void run(LocalDate businessDate) {
        transitions.applyPendingDailyBudgets(businessDate);
    }

    /*
     * 예약 값은 다음 영업일부터 적용한다. 적용한 뒤 낮에 다시 돌면 점주가 그날 바꾼 예산이 그날의 재예약에 쓰인다(#1544).
     * 앞 단계가 늦게 시작한 캠페인에는 예약 값이 없어 다시 돌 까닭도 없다.
     */
    @Override
    public boolean rerunAfterEarlierStep() {
        return false;
    }
}
