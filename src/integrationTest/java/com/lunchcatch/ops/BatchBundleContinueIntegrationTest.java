package com.lunchcatch.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.lunchcatch.ops.job.DailyJobScheduler;
import com.lunchcatch.ops.scheduler.BatchJobRegistry;
import com.lunchcatch.ops.scheduler.DailyJob;
import com.lunchcatch.ops.scheduler.PartialStepFailureException;
import com.lunchcatch.ops.service.BatchExecutionMetrics;
import com.lunchcatch.ops.service.BatchExecutionService;
import com.lunchcatch.ops.service.BatchJobRunner;
import com.lunchcatch.ops.service.DailyBundleMetrics;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/*
 * 실패해도 이어가는 단계가 실패했을 때 묶음이 끝까지 돌고, 관리자가 다시 돌리면 그 단계만 도는지 본다(#1507).
 * 대상 일부만 실패한 단계면 다시 돌릴 때 그 뒤의 단계까지 다시 도는지 본다(#1544).
 * 00:00 작업부터 실제 MySQL 의 실행 이력까지 확인한다.
 */
class BatchBundleContinueIntegrationTest extends AbstractOpsIntegrationTest {

    private static final String BUNDLE = BatchJobRegistry.BUNDLE;
    private static final String CONTINUING = "OPS_TEST_CONTINUING";
    private static final String LAST = "OPS_TEST_LAST";
    private static final String PARTIAL = "OPS_TEST_PARTIAL";
    private static final String ONCE = "OPS_TEST_ONCE";

    @Autowired
    private BatchExecutionService executions;

    @Autowired
    private JdbcTemplate jdbc;

    private final List<String> ran = new ArrayList<>();
    private boolean broken = true;
    private LocalDate today;
    private DailyJobScheduler scheduler;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM batch_execution_log");
        today = executions.businessDate();
        scheduler = schedulerOf(List.of(step(CONTINUING, true), step(LAST, false)));
    }

    private DailyJobScheduler schedulerOf(List<DailyJob> jobs) {
        BatchJobRegistry registry = new BatchJobRegistry(jobs, List.of());
        return new DailyJobScheduler(new BatchJobRunner(jobs, registry, executions, attempt -> true),
                registry, executions, mock(DailyBundleMetrics.class), mock(BatchExecutionMetrics.class));
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM batch_execution_log");
    }

    @Test
    @DisplayName("이어가는 단계가 실패하면 뒤 단계까지 돌고 실패로 닫히며, 다시 돌리면 그 단계만 돌아 성공한다")
    void 끝까지_돌고_실패한_단계만_다시_돈다() {
        assertThatThrownBy(scheduler::runDailyBundle).isInstanceOf(IllegalStateException.class);

        assertThat(ran).containsExactly(CONTINUING, LAST);
        assertThat(statusOf(CONTINUING)).isEqualTo("FAILED");
        assertThat(statusOf(LAST)).isEqualTo("SUCCESS");
        assertThat(statusOf(BUNDLE)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("""
                SELECT failure_reason FROM batch_execution_log WHERE job_name = ? AND business_date = ?
                """, String.class, BUNDLE, today)).isEqualTo(CONTINUING + " 단계가 실패했다");

        broken = false;
        assertThat(executions.requestRetry(BUNDLE, today)).isTrue();
        scheduler.takeOverStale();

        assertThat(ran).containsExactly(CONTINUING, LAST, CONTINUING);
        assertThat(statusOf(CONTINUING)).isEqualTo("SUCCESS");
        assertThat(statusOf(BUNDLE)).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("일부만 실패한 단계면 끝까지 돌고 실패로 닫히며, 다시 돌리면 그 단계와 뒤 단계가 다시 돌아 성공한다")
    void 일부만_실패한_단계를_다시_돌리면_뒤_단계도_다시_돈다() {
        scheduler = schedulerOf(List.of(partialStep(), onceStep(), step(LAST, false)));
        assertThatThrownBy(scheduler::runDailyBundle).isInstanceOf(IllegalStateException.class);

        assertThat(ran).containsExactly(PARTIAL, ONCE, LAST);
        assertThat(statusOf(PARTIAL)).isEqualTo("FAILED");
        assertThat(statusOf(LAST)).isEqualTo("SUCCESS");
        assertThat(statusOf(BUNDLE)).isEqualTo("FAILED");

        broken = false;
        assertThat(executions.requestRetry(BUNDLE, today)).isTrue();
        scheduler.takeOverStale();

        assertThat(ran).containsExactly(PARTIAL, ONCE, LAST, PARTIAL, LAST);
        assertThat(statusOf(PARTIAL)).isEqualTo("SUCCESS");
        assertThat(statusOf(LAST)).isEqualTo("SUCCESS");
        assertThat(statusOf(BUNDLE)).isEqualTo("SUCCESS");
    }

    private DailyJob partialStep() {
        return new DailyJob() {
            @Override
            public String jobName() {
                return PARTIAL;
            }

            @Override
            public void run(LocalDate businessDate) {
                ran.add(PARTIAL);
                if (broken) {
                    throw new PartialStepFailureException("캠페인 1건이 실패했다", new IllegalStateException("데이터가 어긋났다"));
                }
            }
        };
    }

    // 앞 단계를 따라 다시 돌지 않는 단계다
    private DailyJob onceStep() {
        return new DailyJob() {
            @Override
            public String jobName() {
                return ONCE;
            }

            @Override
            public void run(LocalDate businessDate) {
                ran.add(ONCE);
            }

            @Override
            public boolean rerunAfterEarlierStep() {
                return false;
            }
        };
    }

    private String statusOf(String jobName) {
        return jdbc.queryForObject("SELECT status FROM batch_execution_log WHERE job_name = ? AND business_date = ?",
                String.class, jobName, today);
    }

    private DailyJob step(String name, boolean continuing) {
        return new DailyJob() {
            @Override
            public String jobName() {
                return name;
            }

            @Override
            public void run(LocalDate businessDate) {
                ran.add(name);
                if (continuing && broken) {
                    throw new IllegalStateException("대조하지 못했다");
                }
            }

            @Override
            public boolean continueOnFailure() {
                return continuing;
            }
        };
    }
}
