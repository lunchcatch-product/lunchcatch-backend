package com.lunchcatch.campaign.poster.job;

import com.lunchcatch.campaign.poster.service.PosterImageRetentionService;
import com.lunchcatch.global.logging.FailureLogDetails;
import com.lunchcatch.ops.scheduler.StandaloneJob;
import com.lunchcatch.ops.service.BatchExecutionService;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/*
 * 매일 04:00 에 보관 기간이 지난 채택되지 않은 생성 이미지를 S3 에서 지운다(#105).
 * 배치 서버 두 대가 같은 시각에 시도하고 batch_execution_log 점유로 한 대만 돈다. 멈추면 다른 서버가 runCounting 으로 이어받는다.
 * 분석의 EventLogRetentionJob 과 같은 틀이다. 지우기는 멱등이라 이어받은 서버가 다시 돌려도 남은 것만 지운다.
 * @EnableScheduling 은 lunchcatch.scheduler.enabled=true 인 배치 서버에서만 뜬다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PosterImageRetentionJob implements StandaloneJob {

    /** batch_execution_log.job_name 이다. 영업일은 붙이지 않는다. */
    public static final String JOB_NAME = "CAMPAIGN_POSTER_IMAGE_RETENTION";

    private final PosterImageRetentionService retention;
    private final BatchExecutionService executions;

    /*
     * 시간대를 값으로 적는다.
     * 서버 기본 시간대로 두면 컨테이너가 UTC 로 뜨는 순간 낮에 돈다.
     */
    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    public void purgeDiscardedImages() {
        LocalDate businessDate = executions.businessDate();
        if (!executions.claim(JOB_NAME, businessDate)) {
            log.info("event=POSTER_IMAGE_RETENTION_SKIPPED reason=ALREADY_CLAIMED businessDate={}", businessDate);
            return;
        }
        executions.succeed(JOB_NAME, businessDate, purgeOrClose(businessDate));
    }

    private int purgeOrClose(LocalDate businessDate) {
        try {
            return retention.purge();
        } catch (RuntimeException failure) {
            throw closeAsFailed(businessDate, failure);
        }
    }

    /*
     * 점유한 행을 실패로 닫고 원래 예외를 돌려준다. 기록하다 터지면 그 예외는 원래 예외에 덧붙인다.
     * 던진 예외를 공통 스케줄러 관측이 보고 마지막 성공 시각을 갱신하지 않는다.
     */
    private RuntimeException closeAsFailed(LocalDate businessDate, RuntimeException failure) {
        try {
            executions.fail(JOB_NAME, businessDate, FailureLogDetails.from(failure).toString());
        } catch (RuntimeException recordFailure) {
            failure.addSuppressed(recordFailure);
        }
        return failure;
    }

    @Override
    public String jobName() {
        return JOB_NAME;
    }

    @Override
    public void run(LocalDate businessDate, int attemptNo) {
        retention.purge();
    }

    /*
     * 이어받은 서버와 관리자 수동 재실행이 부른다. 지운 건수를 돌려주면 BatchJobRunner 가 그 건수로 행을 닫는다.
     * 여기서 행을 닫지 않는다.
     */
    @Override
    public Integer runCounting(LocalDate businessDate, int attemptNo) {
        return retention.purge();
    }
}
