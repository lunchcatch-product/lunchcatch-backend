package com.lunchcatch.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.ops.entity.BatchExecutionLog;
import com.lunchcatch.ops.entity.BatchStatus;
import com.lunchcatch.ops.repository.BatchExecutionLogRepository;
import com.lunchcatch.ops.scheduler.BatchAlert;
import com.lunchcatch.ops.scheduler.BatchJobRegistry;
import com.lunchcatch.ops.scheduler.BatchServerId;
import com.lunchcatch.ops.scheduler.StepOutcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

/*
 * 두 배치 서버가 같은 작업을 시도했을 때 하나만 이기는지, 그리고 멈춘 실행이 넘어가는지 본다.
 *
 * 판정은 전부 저장소가 돌려주는 "바뀐 행 수" 위에 있다. 그래서 1 과 0 을 주었을 때 서비스가
 * 서로 다르게 움직이는지가 이 테스트의 전부다.
 */
@ExtendWith(MockitoExtension.class)
class BatchExecutionServiceTest {

    private static final String ME = "batch-1";
    private static final String OTHER = "batch-2";
    private static final String JOB = "LOAD_DAILY_CANDIDATE";
    private static final LocalDate DATE = LocalDate.of(2026, 10, 6);

    /** 2026-10-05T15:00Z 는 Asia/Seoul 로 2026-10-06 00:00 이다. */
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-10-05T15:00:00Z"), ClockConfig.ZONE);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 6, 0, 0);
    private static final LocalDateTime STALE_BEFORE = NOW.minusMinutes(2);
    private static final String REQUESTED = BatchExecutionService.RETRY_REQUESTED_OWNER;
    private static final String ABANDONED = BatchExecutionService.ABANDONED_OWNER;
    private static final String NOT_STARTED = BatchExecutionService.NOT_STARTED_OWNER;
    private static final List<String> MARKERS = List.of(REQUESTED, ABANDONED, NOT_STARTED);

    @Mock
    private BatchExecutionLogRepository logs;

    @Mock
    private BatchAlert alert;

    private BatchExecutionService service;

    @BeforeEach
    void setUp() {
        service = new BatchExecutionService(logs, alert, CLOCK, new BatchServerId(ME));
    }

    private static DataIntegrityViolationException constraintViolation(
            ConstraintViolationException.ConstraintKind kind) {
        return new DataIntegrityViolationException("could not execute statement",
                new ConstraintViolationException("could not execute statement",
                        new SQLException("violation", "23000", 1062), kind,
                        "uk_batch_execution_log_job_name_business_date"));
    }

    private static BatchExecutionLog row(BatchStatus status, String owner) {
        BatchExecutionLog row = BatchExecutionLog.running(JOB, DATE, owner);
        ReflectionTestUtils.setField(row, "status", status);
        return row;
    }

    @Test
    @DisplayName("영업일은 Asia/Seoul 기준이다")
    void 영업일() {
        assertThat(service.businessDate()).isEqualTo(DATE);
    }

    @ParameterizedTest
    @EnumSource(BatchStatus.class)
    @DisplayName("행이 FAILED 일 때만 실패다")
    void 실패_여부(BatchStatus status) {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE)).thenReturn(Optional.of(row(status, OTHER)));

        assertThat(service.isFailed(JOB, DATE)).isEqualTo(status == BatchStatus.FAILED);
    }

    @Test
    @DisplayName("행이 없으면 아직 돌지 않은 것이라 실패가 아니다")
    void 행이_없으면_실패가_아니다() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE)).thenReturn(Optional.empty());

        assertThat(service.isFailed(JOB, DATE)).isFalse();
    }

    @Test
    @DisplayName("가장 최근 실행이 실패한 작업의 이름을 돌려준다")
    void 최근_실행이_실패한_작업() {
        List<String> jobNames = List.of(JOB, "COUPON_PREPARE");
        when(logs.findLatestFailedJobNames(jobNames)).thenReturn(Set.of(JOB));

        assertThat(service.findLatestFailed(jobNames)).containsExactly(JOB);
    }

    @ParameterizedTest
    @EnumSource(BatchStatus.class)
    @DisplayName("성공하지 않은 작업만 끝나지 않았다고 본다")
    void 성공하지_않은_작업은_끝나지_않은_것이다(BatchStatus status) {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE)).thenReturn(Optional.of(row(status, OTHER)));

        assertThat(service.isUnfinished(JOB, DATE)).isEqualTo(status != BatchStatus.SUCCESS);
    }

    // 기록이 하나도 없는 DB 는 낮에 새로 만든 환경이다. 돌 차례가 아직 오지 않은 것이라 끝나지 않았다고 보지 않는다.
    @ParameterizedTest(name = "이전 영업일의 기록 있음 = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("행이 없으면 이전 영업일의 기록이 있을 때만 끝나지 않았다고 본다")
    void 행이_없으면_이전_기록으로_가른다(boolean ranBefore) {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE)).thenReturn(Optional.empty());
        when(logs.existsByJobNameAndBusinessDateBefore(JOB, DATE)).thenReturn(ranBefore);

        assertThat(service.isUnfinished(JOB, DATE)).isEqualTo(ranBefore);
    }

    @Test
    @DisplayName("시작하지 못한 작업은 이어받기가 집도록 표식 소유자로 행을 만든다")
    void 시작하지_못한_작업을_내놓는다() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE)).thenReturn(Optional.empty());
        when(logs.existsByJobNameAndBusinessDateBefore(JOB, DATE)).thenReturn(true);

        service.requestNotStarted(JOB, DATE);

        verify(logs).upsertClaim(JOB, DATE, NOT_STARTED, NOW);
    }

    @ParameterizedTest
    @EnumSource(BatchStatus.class)
    @DisplayName("행이 있으면 어떤 상태든 시작한 것이라 만들지 않는다")
    void 시작한_작업은_내놓지_않는다(BatchStatus status) {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE)).thenReturn(Optional.of(row(status, OTHER)));

        service.requestNotStarted(JOB, DATE);

        verify(logs, never()).upsertClaim(any(), any(), any(), any());
    }

    @Test
    @DisplayName("이전 영업일의 기록이 없으면 새로 만든 환경이라 만들지 않는다")
    void 새로_만든_환경에서는_내놓지_않는다() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE)).thenReturn(Optional.empty());
        when(logs.existsByJobNameAndBusinessDateBefore(JOB, DATE)).thenReturn(false);

        service.requestNotStarted(JOB, DATE);

        verify(logs, never()).upsertClaim(any(), any(), any(), any());
    }

    // 이어받기가 이미 돌고 있는 행이다. 점유로 보면 같은 서버가 같은 작업을 겹쳐 돈다(#1516).
    @Test
    @DisplayName("내 소유여도 이어받아 세대가 오른 행은 점유하지 못한다")
    void 이어받은_내_행은_점유하지_못한다() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME, 2)));

        assertThat(service.claim(JOB, DATE)).isFalse();
    }

    @Test
    @DisplayName("upsert 뒤 그 행의 owner_id 가 나면 점유한 것이다")
    void 점유_성공() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));

        assertThat(service.claim(JOB, DATE)).isTrue();
        verify(logs).upsertClaim(JOB, DATE, ME, NOW);
    }

    /*
     * 중복은 INSERT ... ON DUPLICATE KEY UPDATE 가 흡수해 예외 없이 끝난다(#526).
     * 점유 여부는 그 뒤 다시 읽은 행의 owner_id 로만 가른다.
     */
    @Test
    @DisplayName("upsert 뒤 그 행의 owner_id 가 다른 서버면 점유하지 못한 것이다")
    void 점유_실패() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, OTHER)));

        assertThat(service.claim(JOB, DATE)).isFalse();
    }

    /*
     * 길이 초과나 CHECK 위반은 중복이 아니라 진짜 오류다 (MNT-4-04).
     * 삼켜서 "이미 점유됐다" 로 읽으면 두 서버가 모두 점유에 실패하고도 조용하다.
     */
    @Test
    @DisplayName("길이 초과나 CHECK 위반은 그대로 던진다")
    void 다른_제약_위반은_던진다() {
        doThrow(constraintViolation(ConstraintViolationException.ConstraintKind.CHECK))
                .when(logs).upsertClaim(JOB, DATE, ME, NOW);

        assertThatThrownBy(() -> service.claim(JOB, DATE))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    /*
     * 두 서버가 같은 순간에 upsert 를 시도하면 락 대기 시간 초과나 교착을 낼 수 있다(#515).
     * 그 시점에는 상대의 트랜잭션이 곧 끝나므로, 한 번 더 시도하면 깨끗하게 갈린다.
     */
    @Test
    @DisplayName("일시적 실패는 한 번 더 시도해 점유한다")
    void 일시적_실패는_재시도한다() {
        doThrow(new CannotAcquireLockException("lock wait timeout"))
                .doNothing()
                .when(logs).upsertClaim(JOB, DATE, ME, NOW);
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));

        assertThat(service.claim(JOB, DATE)).isTrue();
        verify(logs, times(2)).upsertClaim(JOB, DATE, ME, NOW);
    }

    @Test
    @DisplayName("일시적 실패 뒤 재시도해도 다른 서버 것이면 점유하지 못한 것이다")
    void 일시적_실패_후_다른_소유면_점유_실패() {
        doThrow(new CannotAcquireLockException("lock wait timeout"))
                .doNothing()
                .when(logs).upsertClaim(JOB, DATE, ME, NOW);
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, OTHER)));

        assertThat(service.claim(JOB, DATE)).isFalse();
    }

    /** 한 번만 다시 시도한다. 재시도에서도 일시적 실패면 그대로 던진다. */
    @Test
    @DisplayName("일시적 실패가 재시도에서도 나면 더는 시도하지 않고 던진다")
    void 일시적_실패가_반복되면_던진다() {
        CannotAcquireLockException failure = new CannotAcquireLockException("lock wait timeout");
        doThrow(failure).when(logs).upsertClaim(JOB, DATE, ME, NOW);

        assertThatThrownBy(() -> service.claim(JOB, DATE)).isSameAs(failure);
        verify(logs, times(2)).upsertClaim(JOB, DATE, ME, NOW);
    }

    @Test
    @DisplayName("행이 없던 단계는 점유해서 시작한다")
    void 단계_시작() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));

        assertThat(service.begin(JOB, DATE)).isEqualTo(StepOutcome.STARTED);
    }

    @Test
    @DisplayName("이미 성공한 단계는 건너뛴다")
    void 단계_이미_완료() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.SUCCESS, OTHER)));

        assertThat(service.begin(JOB, DATE)).isEqualTo(StepOutcome.ALREADY_DONE);
    }

    /*
     * 실패한 단계를 자동으로 되돌리지 않는다.
     * 되돌리면 같은 원인으로 계속 실패하면서 관리자가 볼 기록만 덮어쓴다.
     */
    @Test
    @DisplayName("실패로 닫힌 단계는 막는다")
    void 단계_실패로_막힘() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.FAILED, OTHER)));

        assertThat(service.begin(JOB, DATE)).isEqualTo(StepOutcome.BLOCKED);
        verify(logs, never()).restartFailed(any(), any(), any(), any());
    }

    /*
     * 이어받기가 묶음 행과 단계 행을 함께 가져오고 updated_at 을 지금으로 바꾼다.
     * 그 뒤 다시 이어받으려 하면 "2분보다 오래된" 조건에 걸리지 않아 0건이라, 내 것인지 먼저
     * 보지 않으면 이어받은 묶음이 항상 실패로 닫힌다.
     */
    @Test
    @DisplayName("이미 내 것인 실행 중 단계는 이어받지 않고 바로 시작한다")
    void 내_것인_단계는_바로_시작() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));

        assertThat(service.begin(JOB, DATE)).isEqualTo(StepOutcome.STARTED);
        verify(logs, never()).takeOver(JOB, DATE, ME, NOW, STALE_BEFORE, MARKERS);
    }

    @Test
    @DisplayName("멈춘 실행 중 단계는 이어받아 시작한다")
    void 단계_이어받기() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, OTHER)));
        when(logs.takeOver(JOB, DATE, ME, NOW, STALE_BEFORE, MARKERS)).thenReturn(1);

        assertThat(service.begin(JOB, DATE)).isEqualTo(StepOutcome.STARTED);
    }

    /*
     * 아직 살아 있는 서버가 들고 있으면 0건이다.
     * 그때 시작하면 같은 단계를 두 서버가 겹쳐 돈다.
     */
    @Test
    @DisplayName("살아 있는 실행 중 단계는 가져오지 못한다")
    void 단계_이어받기_실패() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, OTHER)));
        when(logs.takeOver(JOB, DATE, ME, NOW, STALE_BEFORE, MARKERS)).thenReturn(0);

        assertThat(service.begin(JOB, DATE)).isEqualTo(StepOutcome.BLOCKED);
    }

    @Test
    @DisplayName("내 소유이면 생존 신호가 걸린다")
    void 생존_신호() {
        when(logs.renew(JOB, DATE, ME, null, NOW)).thenReturn(1);

        assertThat(service.renew(JOB, DATE)).isTrue();
    }

    /*
     * 0건은 이미 다른 서버가 이어받았다는 뜻이다.
     * 이 신호가 없으면 빼앗긴 서버가 남은 단계를 계속 돌아 집계가 두 번 더해진다.
     */
    @Test
    @DisplayName("내 소유가 아니면 생존 신호가 걸리지 않는다")
    void 생존_신호_상실() {
        when(logs.renew(JOB, DATE, ME, null, NOW)).thenReturn(0);

        assertThat(service.renew(JOB, DATE)).isFalse();
    }

    @Test
    @DisplayName("내가 들고 있는 행을 한 번에 갱신한다")
    void 소유한_행_갱신() {
        when(logs.renewOwned(ME, NOW)).thenReturn(2);

        assertThat(service.renewOwned()).isEqualTo(2);
    }

    @Test
    @DisplayName("돌다 만 행이 없으면 생존 신호가 아무것도 내놓지 않는다")
    void 돌다_만_행이_없다() {
        service.releaseAbandoned();

        verifyNoInteractions(logs);
    }

    @Test
    @DisplayName("돌다 만 행을 한 번만 내놓는다")
    void 돌다_만_행을_내놓는다() {
        service.abandon(List.of(JOB), DATE);

        service.releaseAbandoned();
        service.releaseAbandoned();

        verify(logs, times(1)).release(List.of(JOB), DATE, ME, ABANDONED, NOW);
    }

    @Test
    @DisplayName("DB 가 아직 끊겨 내놓지 못하면 다음 생존 신호가 다시 내놓는다")
    void 내놓지_못하면_다시_한다() {
        service.abandon(List.of(JOB), DATE);
        when(logs.release(List.of(JOB), DATE, ME, ABANDONED, NOW))
                .thenThrow(new DataAccessResourceFailureException("연결이 끊겼다"))
                .thenReturn(1);

        assertThatThrownBy(service::releaseAbandoned).isInstanceOf(DataAccessResourceFailureException.class);
        service.releaseAbandoned();

        verify(logs, times(2)).release(List.of(JOB), DATE, ME, ABANDONED, NOW);
    }

    @Test
    @DisplayName("실패로 닫지 못한 행은 돌다 만 행으로 내놓는다")
    void 실패를_기록하지_못하면_내놓는다() {
        when(logs.close(JOB, DATE, BatchStatus.FAILED, "원본을 읽지 못했다", null, ME, null, NOW))
                .thenThrow(new DataAccessResourceFailureException("연결이 끊겼다"));
        assertThatThrownBy(() -> service.fail(JOB, DATE, "원본을 읽지 못했다"))
                .isInstanceOf(DataAccessResourceFailureException.class);

        service.releaseAbandoned();

        verify(logs).release(List.of(JOB), DATE, ME, ABANDONED, NOW);
        verifyNoInteractions(alert);
    }

    @Test
    @DisplayName("점유한 뒤 다시 읽지 못한 행은 돌다 만 행으로 내놓는다")
    void 점유_결과를_모르면_내놓는다() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenThrow(new DataAccessResourceFailureException("연결이 끊겼다"));
        assertThatThrownBy(() -> service.claim(JOB, DATE)).isInstanceOf(DataAccessResourceFailureException.class);

        service.releaseAbandoned();

        verify(logs).release(List.of(JOB), DATE, ME, ABANDONED, NOW);
    }

    @Test
    @DisplayName("다시 집은 행은 지금 돌고 있으므로 내놓지 않는다")
    void 다시_집은_행은_내놓지_않는다() {
        service.abandon(List.of(JOB), DATE);
        when(logs.findTakeOverTargets(ME, STALE_BEFORE, MARKERS))
                .thenReturn(List.of(row(BatchStatus.RUNNING, ABANDONED)));
        when(logs.takeOver(JOB, DATE, ME, NOW, STALE_BEFORE, MARKERS)).thenReturn(1);
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));
        service.takeOverStale();

        service.releaseAbandoned();

        verify(logs, never()).release(any(), any(), any(), any(), any());
        verify(alert).takenOver(JOB, DATE, ABANDONED, ME);
    }

    @Test
    @DisplayName("이 서버가 다시 돌리려고 되돌린 행은 지금 돌고 있으므로 내놓지 않는다")
    void 되돌려_다시_도는_행은_내놓지_않는다() {
        LocalDate otherDate = DATE.minusDays(1);
        service.abandon(List.of(JOB), DATE);
        service.abandon(List.of(JOB), otherDate);

        service.retry(JOB, DATE);
        service.rerun(JOB, otherDate);
        service.releaseAbandoned();

        verify(logs, never()).release(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("내놓는 중에는 같은 서버가 그 행을 집지 못해 새로 도는 행을 내놓지 않는다")
    void 내놓는_중에는_집지_못한다() throws InterruptedException {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));
        service.abandon(List.of(JOB), DATE);
        Thread claiming = new Thread(() -> service.claim(JOB, DATE));
        when(logs.release(List.of(JOB), DATE, ME, ABANDONED, NOW)).thenAnswer(call -> {
            claiming.start();
            await().atMost(Duration.ofSeconds(5)).until(() -> claiming.getState() == Thread.State.BLOCKED);
            verify(logs, never()).upsertClaim(any(), any(), any(), any());
            return 1;
        });

        service.releaseAbandoned();
        claiming.join(5_000);

        verify(logs).upsertClaim(JOB, DATE, ME, NOW);
    }

    @Test
    @DisplayName("성공은 사유와 건수 없이 닫는다")
    void 성공으로_닫는다() {
        service.succeed(JOB, DATE);

        verify(logs).close(JOB, DATE, BatchStatus.SUCCESS, null, null, ME, null, NOW);
        verifyNoInteractions(alert);
    }

    @Test
    @DisplayName("건수를 주면 성공을 그 건수로 닫는다")
    void 성공으로_닫는다_건수포함() {
        service.succeed(JOB, DATE, 120);

        verify(logs).close(JOB, DATE, BatchStatus.SUCCESS, null, 120, ME, null, NOW);
    }

    @Test
    @DisplayName("실패는 사유와 함께 닫고 관리자에게 알린다")
    void 실패로_닫는다() {
        when(logs.close(JOB, DATE, BatchStatus.FAILED, "원본을 읽지 못했다", null, ME, null, NOW)).thenReturn(1);

        service.fail(JOB, DATE, "원본을 읽지 못했다");

        verify(alert).failed(JOB, DATE, "원본을 읽지 못했다");
    }

    /*
     * 닫지 못했으면 알리지 않는다.
     * 그 행은 이미 다른 서버가 들고 있어서 그쪽이 판정한다. 양쪽이 알리면 한 번의 장애가
     * 두 번 울린다.
     */
    @Test
    @DisplayName("내 소유가 아닌 행은 닫지 않고 알리지도 않는다")
    void 남의_행은_닫지_않는다() {
        when(logs.close(JOB, DATE, BatchStatus.FAILED, "원본을 읽지 못했다", null, ME, null, NOW)).thenReturn(0);

        service.fail(JOB, DATE, "원본을 읽지 못했다");

        verifyNoInteractions(alert);
    }

    /*
     * failure_reason 이 500자 컬럼이다.
     * 스택트레이스가 섞인 사유는 쉽게 넘치고, 넘치면 저장이 실패해서 실패 기록 자체가 사라진다.
     */
    @Test
    @DisplayName("긴 사유는 컬럼 길이에 맞춰 자른다")
    void 긴_사유를_자른다() {
        String reason = "가".repeat(600);

        service.fail(JOB, DATE, reason);

        verify(logs).close(JOB, DATE, BatchStatus.FAILED, reason.substring(0, 500), null, ME, null, NOW);
    }

    @Test
    @DisplayName("멈춘 행을 이어받고 관리자에게 알린다")
    void 멈춘_행을_이어받는다() {
        when(logs.findTakeOverTargets(ME, STALE_BEFORE, MARKERS))
                .thenReturn(List.of(row(BatchStatus.RUNNING, OTHER)));
        when(logs.takeOver(JOB, DATE, ME, NOW, STALE_BEFORE, MARKERS)).thenReturn(1);
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));

        assertThat(service.takeOverStale()).hasSize(1);
        verify(alert).takenOver(JOB, DATE, OTHER, ME);
    }

    /*
     * 찾은 뒤 조건부 UPDATE 로 한 번 더 판정한다.
     * 그 사이 원래 서버가 살아나 갱신했으면 0건이고, 이어받지 않는다.
     */
    @Test
    @DisplayName("그 사이 되살아난 행은 이어받지 않는다")
    void 되살아난_행은_건드리지_않는다() {
        when(logs.findTakeOverTargets(ME, STALE_BEFORE, MARKERS))
                .thenReturn(List.of(row(BatchStatus.RUNNING, OTHER)));
        when(logs.takeOver(JOB, DATE, ME, NOW, STALE_BEFORE, MARKERS)).thenReturn(0);

        assertThat(service.takeOverStale()).isEmpty();
        verifyNoInteractions(alert);
    }

    /*
     * 관리자 수동 재실행은 배치 서버가 이어받아 돈다(#1231). 멈춘 서버를 이어받은 것이 아니라
     * 요청받은 실행을 시작한 것이라 이어받기 경보를 보내지 않는다.
     */
    @Test
    @DisplayName("재실행을 요청받은 행은 이어받되 이어받기 경보를 보내지 않는다")
    void 재실행_요청_행은_경보_없이_이어받는다() {
        when(logs.findTakeOverTargets(ME, STALE_BEFORE, MARKERS))
                .thenReturn(List.of(row(BatchStatus.RUNNING, REQUESTED)));
        when(logs.takeOver(JOB, DATE, ME, NOW, STALE_BEFORE, MARKERS)).thenReturn(1);
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME)));

        assertThat(service.takeOverStale()).hasSize(1);
        verifyNoInteractions(alert);
    }

    /*
     * 상한은 행이 들고 있다. 상한에 닿으면 저장소가 0건을 돌려주고 그것이 "더 돌리지 않는다" 다.
     * 상한 값을 저장소에 넘기는 것은 WHERE 에서 판정하기 때문이다.
     */
    @Test
    @DisplayName("자동 재실행을 기록한다")
    void 자동_재실행_기록() {
        when(logs.recordRetry(JOB, DATE, "교착", ME, null, 2, NOW)).thenReturn(1);

        assertThat(service.recordRetry(JOB, DATE, "교착")).isTrue();
    }

    @Test
    @DisplayName("상한에 닿으면 자동 재실행을 기록하지 않는다")
    void 자동_재실행_상한() {
        when(logs.recordRetry(JOB, DATE, "교착", ME, null, 2, NOW)).thenReturn(0);

        assertThat(service.recordRetry(JOB, DATE, "교착")).isFalse();
    }

    /** retry_reason 도 500자 컬럼이다. 실패 사유와 같은 이유로 잘라 넣는다. */
    @Test
    @DisplayName("긴 재실행 사유도 컬럼 길이에 맞춘다")
    void 긴_재실행_사유를_자른다() {
        String reason = "나".repeat(600);
        when(logs.recordRetry(JOB, DATE, reason.substring(0, 500), ME, null, 2, NOW)).thenReturn(1);

        assertThat(service.recordRetry(JOB, DATE, reason)).isTrue();
    }

    /*
     * 세대를 받는 메서드는 그 세대를 쿼리 조건으로 넘긴다(#591).
     * 같은 서버가 새 세대를 잡았을 때 소유자 조건만으로는 낡은 시도가 새 시도의 행을 고친다.
     */
    @Test
    @DisplayName("세대를 받은 생존 확인은 그 세대를 조건으로 넘긴다")
    void 세대를_받은_생존_확인() {
        when(logs.renew(JOB, DATE, ME, 3, NOW)).thenReturn(0);

        assertThat(service.renewAttempt(JOB, DATE, 3)).isFalse();
    }

    @Test
    @DisplayName("세대를 받은 성공은 그 세대와 건수로 닫는다")
    void 세대를_받은_성공() {
        service.succeedAttempt(JOB, DATE, 3, 120);

        verify(logs).close(JOB, DATE, BatchStatus.SUCCESS, null, 120, ME, 3, NOW);
    }

    @Test
    @DisplayName("세대를 받은 성공은 건수가 없으면 null로 닫는다")
    void 세대를_받은_성공_건수없음() {
        service.succeedAttempt(JOB, DATE, 3, null);

        verify(logs).close(JOB, DATE, BatchStatus.SUCCESS, null, null, ME, 3, NOW);
    }

    @Test
    @DisplayName("세대를 받은 실패는 닫았을 때만 관리자에게 알린다")
    void 세대를_받은_실패() {
        when(logs.close(JOB, DATE, BatchStatus.FAILED, "원본을 읽지 못했다", null, ME, 3, NOW)).thenReturn(0);

        service.failAttempt(JOB, DATE, 3, "원본을 읽지 못했다");

        verifyNoInteractions(alert);
    }

    @Test
    @DisplayName("세대를 받은 자동 재실행 기록은 그 세대를 조건으로 넘긴다")
    void 세대를_받은_자동_재실행_기록() {
        when(logs.recordRetry(JOB, DATE, "교착", ME, 3, 2, NOW)).thenReturn(1);

        assertThat(service.recordRetryAttempt(JOB, DATE, 3, "교착")).isTrue();
    }

    // 분석의 일별 집계처럼 되돌린 뒤 이 서버가 직접 도는 재실행은 이 서버가 소유한다
    @Test
    @DisplayName("실패한 행만 되돌리고 이 서버가 소유한다")
    void 수동_재실행() {
        when(logs.restartFailed(JOB, DATE, ME, NOW)).thenReturn(1);

        assertThat(service.retry(JOB, DATE)).isTrue();
    }

    /** 두 번 눌러도 두 번 돌지 않는다. 상태를 조건에 넣었기 때문이다. */
    @Test
    @DisplayName("실패 상태가 아니면 수동 재실행이 걸리지 않는다")
    void 수동_재실행_무효() {
        when(logs.restartFailed(JOB, DATE, ME, NOW)).thenReturn(0);

        assertThat(service.retry(JOB, DATE)).isFalse();
    }

    // 관리자 수동 재실행은 이 서버가 돌리지 않고 배치 서버의 이어받기가 집도록 요청 표식을 소유자로 둔다(#1231)
    @Test
    @DisplayName("관리자 재실행 요청은 실패한 행을 되돌리고 소유자를 요청 표식으로 둔다")
    void 관리자_재실행_요청() {
        when(logs.restartFailed(JOB, DATE, REQUESTED, NOW)).thenReturn(1);

        assertThat(service.requestRetry(JOB, DATE)).isTrue();
    }

    @Test
    @DisplayName("실패 상태가 아니면 관리자 재실행 요청이 걸리지 않는다")
    void 관리자_재실행_요청_무효() {
        when(logs.restartFailed(JOB, DATE, REQUESTED, NOW)).thenReturn(0);

        assertThat(service.requestRetry(JOB, DATE)).isFalse();
    }

    @Test
    @DisplayName("묶음이 내 것이면 성공한 뒤 단계를 이유와 함께 되돌린다")
    void 뒤_단계_재실행_표시() {
        List<String> steps = List.of(JOB, "NEXT_STEP");
        when(logs.renew(BatchJobRegistry.BUNDLE, DATE, ME, null, NOW)).thenReturn(1);
        when(logs.reopenSucceeded(steps, DATE, "앞 단계를 다시 돌려 이 단계도 다시 돌린다", NOW)).thenReturn(2);

        assertThat(service.requireRerun(steps, DATE)).isTrue();

        verify(logs).reopenSucceeded(steps, DATE, "앞 단계를 다시 돌려 이 단계도 다시 돌린다", NOW);
    }

    // 멈췄다 깨어난 서버가, 이어받은 서버가 이미 끝낸 단계를 실패로 되돌리지 않게 한다
    @Test
    @DisplayName("묶음이 내 것이 아니면 뒤 단계를 되돌리지 않는다")
    void 묶음을_잃으면_뒤_단계를_되돌리지_않는다() {
        when(logs.renew(BatchJobRegistry.BUNDLE, DATE, ME, null, NOW)).thenReturn(0);

        assertThat(service.requireRerun(List.of(JOB), DATE)).isFalse();

        verify(logs, never()).reopenSucceeded(any(), any(), any(), any());
    }

    @Test
    @DisplayName("재실행은 끝난 행을 되돌린다")
    void 재실행() {
        when(logs.restartFinished(JOB, DATE, ME, NOW)).thenReturn(1);

        assertThat(service.rerun(JOB, DATE)).isTrue();
    }

    /** 끝난(FAILED, SUCCESS) 상태가 아니면, 즉 RUNNING이면 조건에 걸리지 않는다. */
    @Test
    @DisplayName("실행 중이면 재실행이 걸리지 않는다")
    void 재실행_무효() {
        when(logs.restartFinished(JOB, DATE, ME, NOW)).thenReturn(0);

        assertThat(service.rerun(JOB, DATE)).isFalse();
    }

    // 분석의 수동 재계산도 이 서버가 돌리지 않고 배치 서버의 이어받기가 집도록 요청 표식을 소유자로 둔다(#1238)
    @Test
    @DisplayName("재실행 요청은 끝난 행을 되돌리고 소유자를 요청 표식으로 둔다")
    void 재실행_요청() {
        when(logs.restartFinished(JOB, DATE, REQUESTED, NOW)).thenReturn(1);

        assertThat(service.requestRerun(JOB, DATE)).isTrue();
    }

    @Test
    @DisplayName("실행 중이면 재실행 요청이 걸리지 않는다")
    void 재실행_요청_무효() {
        when(logs.restartFinished(JOB, DATE, REQUESTED, NOW)).thenReturn(0);

        assertThat(service.requestRerun(JOB, DATE)).isFalse();
    }

    @Test
    @DisplayName("점유 요청은 행을 만들고 그 행이 요청 표식 소유의 실행 중 행이면 걸린 것이다")
    void 점유_요청() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, REQUESTED)));

        assertThat(service.requestClaim(JOB, DATE)).isTrue();
        verify(logs).upsertClaim(JOB, DATE, REQUESTED, NOW);
    }

    @Test
    @DisplayName("다른 서버가 먼저 잡았으면 점유 요청이 걸리지 않는다")
    void 점유_요청_실패() {
        when(logs.findByJobNameAndBusinessDate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, OTHER)));

        assertThat(service.requestClaim(JOB, DATE)).isFalse();
    }

    private static BatchExecutionLog row(BatchStatus status, String owner, int attemptNo) {
        BatchExecutionLog row = row(status, owner);
        ReflectionTestUtils.setField(row, "attemptNo", attemptNo);
        return row;
    }

    /*
     * 소유자와 세대가 둘 다 맞아야 통과한다. succeed/fail의 소유자 조건만으로는 결과가 이미
     * 커밋된 뒤에야 걸려서 늦다. 여기서는 공개 전에 막는다(#360).
     */
    @Test
    @DisplayName("내 소유이고 세대가 같으면 통과한다")
    void 세대가_맞으면_통과() {
        when(logs.findByJobNameAndBusinessDateForUpdate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME, 2)));

        service.assertCurrentAttempt(JOB, DATE, 2);
    }

    @Test
    @DisplayName("임대를 잃어 소유자가 바뀐 뒤에는 예외를 던진다")
    void 소유자가_다르면_예외() {
        when(logs.findByJobNameAndBusinessDateForUpdate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, OTHER, 2)));

        assertThatThrownBy(() -> service.assertCurrentAttempt(JOB, DATE, 2))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("이어받기나 수동 재실행으로 세대가 오른 뒤에는 예외를 던진다")
    void 세대가_다르면_예외() {
        when(logs.findByJobNameAndBusinessDateForUpdate(JOB, DATE))
                .thenReturn(Optional.of(row(BatchStatus.RUNNING, ME, 3)));

        assertThatThrownBy(() -> service.assertCurrentAttempt(JOB, DATE, 2))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("행이 없으면 예외를 던진다")
    void 행이_없으면_예외() {
        when(logs.findByJobNameAndBusinessDateForUpdate(JOB, DATE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.assertCurrentAttempt(JOB, DATE, 1))
                .isInstanceOf(IllegalStateException.class);
    }
}
