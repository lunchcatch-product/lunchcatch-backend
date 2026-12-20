package com.lunchcatch.coupon.job;

import com.lunchcatch.coupon.CouponBatchTask;
import com.lunchcatch.coupon.config.CouponProperties;
import com.lunchcatch.coupon.service.CouponBatchExecutionService;
import com.lunchcatch.coupon.service.CouponPreparationService;
import com.lunchcatch.ops.contract.BatchExecutionQueryService;
import com.lunchcatch.ops.scheduler.StandaloneJob;
import com.lunchcatch.ops.service.BatchExecutionService;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class CouponPreparationJob implements StandaloneJob {

    /*
     * 00:00 묶음에서 오늘 시작할 캠페인을 ACTIVE 로 바꾸는 단계의 이름이다.
     * campaign 의 같은 이름 상수와 문자열로만 이어진다. 쿠폰은 캠페인 내부 타입을 참조하지 않는다.
     */
    static final String CAMPAIGN_START_JOB_NAME = "CAMPAIGN_START_SCHEDULED";

    private final CouponPreparationService preparation;
    private final BatchExecutionService executions;
    private final CouponBatchExecutionService batchExecution;
    private final BatchExecutionQueryService executionQuery;
    private final CouponProperties properties;
    private final Clock clock;

    /*
     * 그날 캠페인 시작 단계가 성공한 뒤에 돈다.
     * 먼저 돌면 아직 SCHEDULED 인 오늘 시작 캠페인이 빠진 채 성공으로 끝난다.
     * 성공한 준비는 다시 돌릴 길이 없다.
     * 시작 단계가 아직 성공하지 않았으면 점유하지 않고 다음 주기를 기다린다.
     * 기다리는 마감 시각부터는 확인하지 않고 돈다. 이미 진행 중인 캠페인의 회차는 그날 만들어야 한다.
     */
    @Scheduled(cron = "${coupon.batch.preparation-cron}", zone = "#{@couponSchedule.zone()}")
    public void prepareCoupons() {
        LocalDate businessDate = executions.businessDate();
        // 마감부터는 조회하지 않아 조회가 계속 실패해도 준비가 막히지 않는다.
        boolean beforeWaitUntil = LocalTime.now(clock).isBefore(properties.batch().preparationWaitUntil());
        if (beforeWaitUntil && !campaignStarted(businessDate)) {
            log.info("event=COUPON_PREPARE_WAITING reason=CAMPAIGN_START_NOT_DONE businessDate={}", businessDate);
            return;
        }
        if (executions.claim(jobName(), businessDate)) {
            if (!beforeWaitUntil) {
                log.warn("event=COUPON_PREPARE_WITHOUT_CAMPAIGN_START businessDate={}", businessDate);
            }
            batchExecution.runClaimed(CouponBatchTask.PREPARE, businessDate,
                    attemptNo -> preparation.prepare(businessDate, attemptNo));
        }
    }

    // 그 영업일의 캠페인 시작 단계가 SUCCESS 로 끝났는지 본다.
    private boolean campaignStarted(LocalDate businessDate) {
        return !executionQuery.findSucceededBusinessDates(CAMPAIGN_START_JOB_NAME, businessDate, businessDate.plusDays(1))
                .isEmpty();
    }

    @Override
    public String jobName() {
        return CouponBatchTask.PREPARE.jobName();
    }

    @Override
    public void run(LocalDate businessDate, int attemptNo) {
        runCounting(businessDate, attemptNo);
    }

    @Override
    public Integer runCounting(LocalDate businessDate, int attemptNo) {
        return batchExecution.retry(CouponBatchTask.PREPARE, businessDate, attemptNo,
                () -> preparation.prepare(businessDate, attemptNo));
    }
}
