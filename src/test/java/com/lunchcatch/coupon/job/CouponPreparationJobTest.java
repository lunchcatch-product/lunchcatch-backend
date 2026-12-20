package com.lunchcatch.coupon.job;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.coupon.CouponTestProperties;
import com.lunchcatch.coupon.service.CouponBatchExecutionService;
import com.lunchcatch.coupon.service.CouponPreparationService;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.ops.contract.BatchExecutionQueryService;
import com.lunchcatch.ops.contract.BatchExecutionRecord;
import com.lunchcatch.ops.scheduler.RetryBackoff;
import com.lunchcatch.ops.service.BatchExecutionService;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CouponPreparationJobTest {

    private static final LocalDate DATE = LocalDate.of(2026, 10, 20);
    private static final String JOB = "COUPON_PREPARE";
    private static final String CAMPAIGN_START = "CAMPAIGN_START_SCHEDULED";

    private final CouponPreparationService preparation = mock(CouponPreparationService.class);
    private final BatchExecutionService executions = mock(BatchExecutionService.class);
    private final BatchExecutionQueryService query = mock(BatchExecutionQueryService.class);
    private final RetryBackoff backoff = mock(RetryBackoff.class);

    @BeforeEach
    void setUp() {
        when(executions.businessDate()).thenReturn(DATE);
        when(query.findByBusinessDate(DATE)).thenReturn(List.of(new BatchExecutionRecord(1L, JOB,
                DATE, "RUNNING", DATE.atStartOfDay(), null, null, "batch-1", 0, null, 1)));
    }

    // 그 시각에 도는 작업을 만들고 기다리는 마감은 기본 설정(09:00)을 쓴다.
    private CouponPreparationJob jobAt(LocalTime time) {
        Clock clock = Clock.fixed(DATE.atTime(time).atZone(ClockConfig.ZONE).toInstant(), ClockConfig.ZONE);
        return new CouponPreparationJob(preparation, executions,
                new CouponBatchExecutionService(CouponTestProperties.defaults(), executions, query, backoff),
                query, CouponTestProperties.defaults(), clock);
    }

    // 그 영업일의 캠페인 시작 단계가 성공했는지 정한다.
    private void campaignStart(boolean succeeded) {
        when(query.findSucceededBusinessDates(CAMPAIGN_START, DATE, DATE.plusDays(1)))
                .thenReturn(succeeded ? List.of(DATE) : List.of());
    }

    // 평소처럼 03:00 에 시작 단계가 끝나 있으면 바로 돈다.
    @Test
    void 캠페인_시작이_성공했으면_점유하고_준비한다() {
        campaignStart(true);
        when(executions.claim(JOB, DATE)).thenReturn(true);
        when(preparation.prepare(DATE, 1)).thenReturn(3);

        jobAt(LocalTime.of(3, 0)).prepareCoupons();

        verify(executions).succeedAttempt(JOB, DATE, 1, 3);
    }

    // 점유하면 다음 주기가 그 행을 잡지 못하므로 점유 전에 돌아선다.
    @Test
    void 캠페인_시작이_끝나지_않았으면_마감_전에는_점유하지_않고_기다린다() {
        campaignStart(false);

        jobAt(LocalTime.of(8, 50)).prepareCoupons();

        verify(executions, never()).claim(anyString(), any());
        verifyNoInteractions(preparation);
    }

    // 이미 진행 중인 캠페인의 회차는 그날 만들어야 해서 마감에는 확인 없이 돈다.
    @Test
    void 마감부터는_캠페인_시작을_기다리지_않고_준비한다() {
        when(executions.claim(JOB, DATE)).thenReturn(true);
        when(preparation.prepare(DATE, 1)).thenReturn(2);

        jobAt(LocalTime.of(9, 0)).prepareCoupons();

        verify(executions).succeedAttempt(JOB, DATE, 1, 2);
    }

    // 마감 뒤에 캠페인 시작 조회가 실패해도 그 실패가 준비를 막지 않는다.
    @Test
    void 마감부터는_캠페인_시작을_조회하지_않는다() {
        when(query.findSucceededBusinessDates(anyString(), any(), any()))
                .thenThrow(new IllegalStateException("조회 실패"));
        when(executions.claim(JOB, DATE)).thenReturn(true);
        when(preparation.prepare(DATE, 1)).thenReturn(2);

        jobAt(LocalTime.of(9, 50)).prepareCoupons();

        verify(executions).succeedAttempt(JOB, DATE, 1, 2);
    }

    // 10분마다 도는 주기가 이미 돈 날의 준비를 되풀이하지 않는다.
    @Test
    void 이미_점유된_날에는_다시_준비하지_않는다() {
        campaignStart(true);

        jobAt(LocalTime.of(3, 10)).prepareCoupons();

        verify(preparation, never()).prepare(any(), anyInt());
    }
}
