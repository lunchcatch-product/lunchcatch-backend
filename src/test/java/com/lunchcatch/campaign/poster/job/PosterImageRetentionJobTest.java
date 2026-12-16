package com.lunchcatch.campaign.poster.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.campaign.poster.service.PosterImageRetentionService;
import com.lunchcatch.ops.service.BatchExecutionService;
import java.lang.reflect.Method;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;

/*
 * 배치 서버가 두 대라 같은 시각에 둘 다 시도한다. 겹치지 않는 것은 batch_execution_log 의 작업 점유가
 * 보장한다(배치 운영 문서 2장).
 */
@ExtendWith(MockitoExtension.class)
class PosterImageRetentionJobTest {

    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 12, 20);

    @Mock PosterImageRetentionService retention;
    @Mock BatchExecutionService executions;

    private PosterImageRetentionJob job;

    @BeforeEach
    void setUp() {
        job = new PosterImageRetentionJob(retention, executions);
    }

    @Test
    @DisplayName("매일 04:00 한국 시간에 돈다")
    void 매일_04시_한국_시간에_돈다() throws NoSuchMethodException {
        Method method = PosterImageRetentionJob.class.getMethod("purgeDiscardedImages");

        Scheduled scheduled = method.getAnnotation(Scheduled.class);

        assertThat(scheduled.cron()).isEqualTo("0 0 4 * * *");
        assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
    }

    @Test
    @DisplayName("점유에 성공하면 지우고 지운 건수와 함께 성공으로 닫는다")
    void 점유에_성공하면_지우고_성공으로_닫는다() {
        when(executions.businessDate()).thenReturn(BUSINESS_DATE);
        when(executions.claim(PosterImageRetentionJob.JOB_NAME, BUSINESS_DATE)).thenReturn(true);
        when(retention.purge()).thenReturn(5);

        job.purgeDiscardedImages();

        verify(executions).succeed(PosterImageRetentionJob.JOB_NAME, BUSINESS_DATE, 5);
    }

    @Test
    @DisplayName("다른 배치 서버가 점유했으면 지우지 않는다")
    void 다른_서버가_점유했으면_지우지_않는다() {
        when(executions.businessDate()).thenReturn(BUSINESS_DATE);
        when(executions.claim(PosterImageRetentionJob.JOB_NAME, BUSINESS_DATE)).thenReturn(false);

        job.purgeDiscardedImages();

        verifyNoInteractions(retention);
        verify(executions, never()).succeed(anyString(), eq(BUSINESS_DATE), anyInt());
    }

    @Test
    @DisplayName("정리가 터지면 점유한 행을 실패로 닫고 예외를 그대로 던진다")
    void 정리가_터지면_실패로_닫는다() {
        when(executions.businessDate()).thenReturn(BUSINESS_DATE);
        when(executions.claim(PosterImageRetentionJob.JOB_NAME, BUSINESS_DATE)).thenReturn(true);
        IllegalStateException failure = new IllegalStateException("boom");
        doThrow(failure).when(retention).purge();

        assertThatThrownBy(() -> job.purgeDiscardedImages()).isSameAs(failure);

        verify(executions).fail(eq(PosterImageRetentionJob.JOB_NAME), eq(BUSINESS_DATE), anyString());
        verify(executions, never()).succeed(anyString(), eq(BUSINESS_DATE), anyInt());
    }

    @Test
    @DisplayName("실패를 기록하다 터져도 원래 예외를 던지고 기록 실패는 덧붙인다")
    void 기록이_터져도_원래_예외를_던진다() {
        when(executions.businessDate()).thenReturn(BUSINESS_DATE);
        when(executions.claim(PosterImageRetentionJob.JOB_NAME, BUSINESS_DATE)).thenReturn(true);
        IllegalStateException failure = new IllegalStateException("boom");
        IllegalStateException recordFailure = new IllegalStateException("db down");
        doThrow(failure).when(retention).purge();
        doThrow(recordFailure).when(executions).fail(eq(PosterImageRetentionJob.JOB_NAME), eq(BUSINESS_DATE),
                anyString());

        assertThatThrownBy(() -> job.purgeDiscardedImages()).isSameAs(failure)
                .hasSuppressedException(recordFailure);
    }

    @Test
    @DisplayName("이어받거나 관리자가 다시 돌리면 지운 건수를 돌려줘 실행 기록이 그 건수로 닫힌다")
    void 이어받아_다시_돌리면_건수를_돌려준다() {
        when(retention.purge()).thenReturn(3);

        assertThat(job.runCounting(BUSINESS_DATE, 1)).isEqualTo(3);
        job.run(BUSINESS_DATE, 1);

        assertThat(job.jobName()).isEqualTo("CAMPAIGN_POSTER_IMAGE_RETENTION");
    }
}
