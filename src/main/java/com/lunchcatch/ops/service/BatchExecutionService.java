package com.lunchcatch.ops.service;

import com.lunchcatch.ops.entity.BatchExecutionLog;
import com.lunchcatch.ops.entity.BatchStatus;
import com.lunchcatch.ops.repository.BatchExecutionLogRepository;
import com.lunchcatch.ops.scheduler.BatchAlert;
import com.lunchcatch.ops.scheduler.BatchJobRegistry;
import com.lunchcatch.ops.scheduler.BatchServerId;
import com.lunchcatch.ops.scheduler.StepOutcome;
import com.lunchcatch.ops.scheduler.TransientFailures;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/*
 * 배치 실행의 점유와 생존, 이어받기를 맡는다 (배치 운영 문서 2장).
 *
 * 배치 서버 두 대가 모두 스케줄러를 켜고 같은 시각에 같은 작업을 시도한다. 한쪽만 켜 두면
 * 00:00 에 그 서버가 죽었을 때 사람이 전환해야 한다. 그래서 "둘 다 시도하고 하나만 이긴다" 를
 * 이 클래스가 만든다.
 *
 * 판정은 전부 조건부 쓰기로 한다. 읽고 나서 판단하면 두 서버가 같은 상태를 읽고 둘 다 자기
 * 것이라고 믿는 구간이 생긴다.
 */
@Slf4j
@Service
public class BatchExecutionService {

    /*
     * 이 시간만큼 생존 신호가 멈추면 다른 서버가 이어받는다.
     * 갱신 주기(30초)의 네 배다. 한두 번 놓친 것으로는 빼앗기지 않고, 정말 죽었으면 2분 안에
     * 넘어간다.
     */
    private static final Duration STALE_AFTER = Duration.ofMinutes(2);

    /*
     * 자동 재실행 상한이다. chk_batch_retry 가 DB 에서 같은 값으로 묶는다.
     * 두 곳에 적히지만 한쪽만 바꾸면 저장이 거부되어 바로 드러난다. 코드에서만 세면
     * 두 서버가 겹쳐 돌 때 상한을 넘길 수 있어 DB 쪽이 마지막 방어다.
     */
    private static final int MAX_AUTO_RETRIES = 2;

    // 행을 만들 때의 세대다. 이어받기와 수동 재실행이 하나씩 올린다
    private static final int FIRST_ATTEMPT = 1;

    /*
     * 관리자가 재실행을 요청했고 아직 아무 배치 서버도 집지 않은 행의 소유자다(#1231).
     * 서버 식별자(호스트명)와 겹치지 않는 값이다. 이어받기가 이 값의 행을 멈출 때까지 기다리지 않고 집는다.
     */
    public static final String RETRY_REQUESTED_OWNER = "RETRY_REQUESTED";

    /*
     * 서버가 돌다 말고 내놓았고 아직 아무 배치 서버도 집지 않은 행의 소유자다(#1510).
     * 내놓은 서버도 이 값의 행은 자기 것이 아니라서, 배치 서버가 한 대여도 다시 집는다.
     */
    public static final String ABANDONED_OWNER = "ABANDONED";

    // 시작했어야 하는 시각에 어느 서버도 점유하지 못해 뒤늦게 만든 행의 소유자다(#1516).
    public static final String NOT_STARTED_OWNER = "NOT_STARTED";

    private static final List<String> MARKER_OWNERS =
            List.of(RETRY_REQUESTED_OWNER, ABANDONED_OWNER, NOT_STARTED_OWNER);

    private final BatchExecutionLogRepository logs;
    private final BatchAlert alert;
    private final Clock clock;

    /** 이 배치 서버의 식별자다. 이어받으면 행의 소유자가 이 값으로 바뀐다. */
    private final String ownerId;

    /*
     * 이 서버가 돌다 말았지만 DB 에 그렇게 적지 못한 행이다(#1510). 생존 신호가 DB 가 돌아온 뒤 내놓는다.
     * 메모리에만 둔다. 서버가 죽으면 생존 신호도 멈춰 2분 뒤 다른 서버가 이어받는다.
     * 읽고 쓸 때 이 집합을 잠근다.
     */
    private final Set<ExecutionKey> abandoned = new HashSet<>();

    public BatchExecutionService(BatchExecutionLogRepository logs,
                                 BatchAlert alert,
                                 Clock clock,
                                 BatchServerId serverId) {
        this.logs = logs;
        this.alert = alert;
        this.clock = clock;
        this.ownerId = serverId.value();
    }

    /** 영업일은 Asia/Seoul 기준이다. 관계형 DB 의 날짜 함수를 쓰지 않는다. */
    public LocalDate businessDate() {
        return LocalDate.now(clock);
    }

    /*
     * 그 작업을 이 서버 것으로 점유한다. 이미 다른 서버 것이면 false 다.
     *
     * INSERT ... ON DUPLICATE KEY UPDATE 로 중복을 흡수한다(#526). 유일 제약 위반 예외로
     * 점유를 가르지 않으므로 중복이 평범한 결과가 되고, 길이 초과나 CHECK 위반은 그대로
     * 예외로 올라온다(MNT-4-04). 예외 모양으로 승패를 읽으면 그 모양이 바뀔 때마다
     * (#515, PR #520) 같은 문제가 반복된다.
     *
     * 영향받은 행 수로도 가르지 않는다. 드라이버 기본값(useAffectedRows=false)에서는
     * 무변경 갱신도 1 로 보고될 수 있다. 그래서 upsert 뒤 그 행을 다시 읽어 RUNNING 이고
     * owner_id 가 나인지로 점유를 가른다. owner_id 는 행을 만들 때 정해지고 이어받기 전에는
     * 바뀌지 않으므로, 연결이 끊겨 커밋 여부를 모른 채 다시 불러도 내 것으로 정확히 읽힌다.
     *
     * 상태도 함께 본다. 이미 SUCCESS나 FAILED로 끝난 행도 owner_id는 그대로 나로 남아 있어,
     * owner_id만 보면 끝난 단계를 다시 점유한 것으로 잘못 읽는다. begin()이 그 구분을
     * 상태로 가르게 하려면 claim()이 RUNNING 이 아닌 내 행은 점유로 보지 않아야 한다.
     *
     * 첫 세대인지도 본다. 세대가 오른 내 행은 이 서버가 이어받아 이미 돌고 있는 것이다. 그것을 점유로 보면
     * 늦게 온 점유가 같은 서버에서 같은 작업을 겹쳐 돌린다(#1516).
     *
     * 두 서버가 같은 순간에 upsert 를 시도하면 상대의 커밋을 기다리는 구간이 있어 락 대기
     * 시간 초과나 교착(TransientFailures.isTransient 가 가리는 쪽)을 낼 수 있다(#515). 그
     * 경합은 상대의 트랜잭션이 끝나는 순간 풀리므로, 한 번 더 시도하면 깨끗하게 갈린다.
     */
    public boolean claim(String jobName, LocalDate businessDate) {
        forgetAbandoned(List.of(new ExecutionKey(jobName, businessDate)));
        try {
            return claimWithRetry(jobName, businessDate);
        } catch (RuntimeException failure) {
            // 점유는 커밋됐는데 다시 읽지 못했을 수 있다. 부르는 쪽은 돌지 않으므로 내놓을 행으로 적어 둔다(#1510)
            abandon(List.of(jobName), businessDate);
            throw failure;
        }
    }

    private boolean claimWithRetry(String jobName, LocalDate businessDate) {
        try {
            return attemptClaim(jobName, businessDate);
        } catch (RuntimeException failure) {
            if (!TransientFailures.isTransient(failure)) {
                throw failure;
            }
            return attemptClaim(jobName, businessDate);
        }
    }

    private boolean attemptClaim(String jobName, LocalDate businessDate) {
        logs.upsertClaim(jobName, businessDate, ownerId, now());
        BatchExecutionLog row = reload(jobName, businessDate);
        return row.getStatus() == BatchStatus.RUNNING && isMine(row) && row.getAttemptNo() == FIRST_ATTEMPT;
    }

    /*
     * 한 단계를 시작한다.
     *
     * 행이 없으면 점유한다. 이미 있으면 상태를 본다. 성공한 단계는 건너뛰고, 실패한 단계는
     * 막는다. 실패를 자동으로 되돌리지 않는 것이 규칙이다. 관리자가 수동 재실행을 눌러야 한다.
     *
     * 실행 중 행이 이미 내 것이면 바로 시작한다. 이어받기가 묶음 행과 단계 행을 함께 가져오고
     * updated_at 을 지금으로 바꾸기 때문이다. 그 상태에서 다시 이어받으려 하면 "2분보다
     * 오래된" 조건에 걸리지 않아 0건이고, 묶음이 "단계를 시작할 수 없다" 로 떨어진다.
     * 그러면 이어받기 자체가 쓸모없어진다. 내 것이 아닌 실행 중 행만 이어받는다.
     */
    public StepOutcome begin(String jobName, LocalDate businessDate) {
        if (claim(jobName, businessDate)) {
            return StepOutcome.STARTED;
        }
        Optional<BatchExecutionLog> existing = logs.findByJobNameAndBusinessDate(jobName, businessDate);
        if (existing.isEmpty()) {
            return StepOutcome.BLOCKED;
        }
        return switch (existing.get().getStatus()) {
            case SUCCESS -> StepOutcome.ALREADY_DONE;
            case FAILED -> StepOutcome.BLOCKED;
            case RUNNING -> isMine(existing.get()) || takeOver(jobName, businessDate)
                    ? StepOutcome.STARTED : StepOutcome.BLOCKED;
        };
    }

    /*
     * 생존 신호를 보낸다. 내 소유가 아니면 false 다.
     *
     * false 는 이미 다른 서버가 이어받았다는 뜻이다. 그때는 다음 단계로 가지 않고 멈춘다.
     * 두 서버가 같은 단계를 동시에 돌면 멱등이라도 집계가 두 번 더해질 수 있다.
     */
    @Transactional
    public boolean renew(String jobName, LocalDate businessDate) {
        return logs.renew(jobName, businessDate, ownerId, null, now()) == 1;
    }

    /*
     * 세대까지 맞을 때만 갱신한다(#591). 이어받기와 수동 재실행으로 도는 묶음 밖 작업이 쓴다.
     * 같은 서버가 새 세대를 잡으면 소유자는 그대로라 renew 는 통과하고, 낡은 시도가 계속 돈다.
     */
    @Transactional
    public boolean renewAttempt(String jobName, LocalDate businessDate, int attemptNo) {
        return logs.renew(jobName, businessDate, ownerId, attemptNo, now()) == 1;
    }

    // 그 작업이 그 영업일에 지금 FAILED 인지 본다. 행이 없으면 아직 돌지 않은 것이라 false 다
    public boolean isFailed(String jobName, LocalDate businessDate) {
        return logs.findByJobNameAndBusinessDate(jobName, businessDate)
                .filter(row -> row.getStatus() == BatchStatus.FAILED)
                .isPresent();
    }

    /*
     * 시작했어야 하는데 행이 없는 작업의 행을 표식 소유자로 만든다. 이어받기가 그 행을 집어 돈다(#1516).
     *
     * 이 서버가 점유해 바로 돌지 않는다. 표식으로 두면 두 서버가 함께 만들어도 이어받기의 조건부 UPDATE 가
     * 한 서버에만 걸린다.
     *
     * 이전 영업일의 기록이 없으면 만들지 않는다. 새로 만든 환경이라 시작했어야 하는 시각에 돌 서버가 없었다.
     */
    public void requestNotStarted(String jobName, LocalDate businessDate) {
        if (logs.findByJobNameAndBusinessDate(jobName, businessDate).isEmpty()
                && logs.existsByJobNameAndBusinessDateBefore(jobName, businessDate)) {
            logs.upsertClaim(jobName, businessDate, NOT_STARTED_OWNER, now());
        }
    }

    /*
     * 그 작업이 그 영업일에 아직 성공하지 못했는지 본다. 시작했어야 하는 시각이 지난 뒤에 부른다.
     *
     * 행이 없으면 점유조차 못 한 것이라 끝나지 않은 것으로 본다. 다만 이전 영업일의 기록도 없으면 새로 만든
     * 환경이라 아니라고 본다. 낮에 빈 DB 로 띄운 부하 시험 환경은 오늘 00:00 에 돌 서버가 없었다.
     */
    public boolean isUnfinished(String jobName, LocalDate businessDate) {
        return logs.findByJobNameAndBusinessDate(jobName, businessDate)
                .map(row -> row.getStatus() != BatchStatus.SUCCESS)
                .orElseGet(() -> logs.existsByJobNameAndBusinessDateBefore(jobName, businessDate));
    }

    // 가장 최근 영업일의 실행이 지금 FAILED 인 작업의 이름이다. 행이 없는 작업은 아직 돌지 않은 것이라 들지 않는다
    public Set<String> findLatestFailed(Collection<String> jobNames) {
        return logs.findLatestFailedJobNames(jobNames);
    }

    /** 내가 들고 있는 실행 중 행을 모두 갱신한다. 30초마다 도는 생존 신호가 부른다. */
    @Transactional
    public int renewOwned() {
        return logs.renewOwned(ownerId, now());
    }

    /*
     * 돌다 만 행이라고 적어 둔다(#1510). DB 가 끊겨 실패도 재실행도 기록하지 못한 쪽이 부른다.
     * 여기서는 DB 에 쓰지 않는다. 방금 쓰지 못한 DB 라 같은 이유로 실패한다.
     *
     * 함께 받은 행은 잠근 채 한 번에 적는다. 적는 도중에 생존 신호가 읽으면 묶음 행만 내놓고 단계 행은 남긴다.
     */
    public void abandon(Collection<String> jobNames, LocalDate businessDate) {
        synchronized (abandoned) {
            jobNames.forEach(jobName -> abandoned.add(new ExecutionKey(jobName, businessDate)));
        }
    }

    /*
     * 돌다 만 행을 내놓는다. 30초마다 도는 생존 신호가 부르고, 이어받기가 다음 스캔에 집는다(#1510).
     * 내놓지 않으면 renewOwned 가 계속 갱신해 돌고 있지 않은 행이 살아 있는 것으로 보인다.
     * 쓰지 못하면 적어 둔 것을 지우지 않아 다음 신호가 다시 한다. 이미 닫혔거나 남의 것이면 0건이다.
     *
     * DB 에 쓰는 동안에도 잠근다. 풀어 두면 그 사이 이 서버가 다시 집어 돌기 시작한 행을 내놓아 두 서버가 겹쳐 돈다.
     * 적어 둔 것이 없으면 DB 를 부르지 않으므로 평소에는 기다릴 일이 없다.
     */
    public void releaseAbandoned() {
        synchronized (abandoned) {
            List.copyOf(abandoned).stream().collect(Collectors.groupingBy(ExecutionKey::businessDate)).forEach((date, keys) -> {
                List<String> jobNames = keys.stream().map(ExecutionKey::jobName).toList();
                int released = logs.release(jobNames, date, ownerId, ABANDONED_OWNER, now());
                keys.forEach(abandoned::remove);
                if (released > 0) {
                    log.warn("event=BATCH_EXECUTION_RELEASED reason=ABANDONED businessDate={} owner={} rowCount={}",
                            date, ownerId, released);
                }
            });
        }
    }

    /*
     * 이 서버가 집으려는 행을 적어 둔 것에서 지운다. 집기 전에 부른다(#1510).
     * 내놓은 것은 커밋됐는데 응답만 잃으면 적어 둔 것이 남는다. 지우지 않고 집으면 지금부터 도는 행을 다시 내놓는다.
     */
    private void forgetAbandoned(Collection<ExecutionKey> keys) {
        synchronized (abandoned) {
            keys.forEach(abandoned::remove);
        }
    }

    @Transactional
    public void succeed(String jobName, LocalDate businessDate) {
        close(jobName, businessDate, BatchStatus.SUCCESS, null, null, null);
    }

    /*
     * 원천 행을 보지 못해 집계 결과로 쓴 행 수를 처리 건수로 넘기는 호출자를 위한
     * 오버로드다(#359, 분석). 건수의 뜻은 작업마다 그 호출자가 정한다.
     */
    @Transactional
    public void succeed(String jobName, LocalDate businessDate, int processedCount) {
        close(jobName, businessDate, BatchStatus.SUCCESS, null, processedCount, null);
    }

    /*
     * 실패로 닫고 관리자에게 알린다.
     * 사유는 500자 컬럼이라 잘라 넣는다. 넘치면 저장이 실패해서 실패 기록 자체가 사라진다.
     */
    public void fail(String jobName, LocalDate businessDate, String reason) {
        closeAsFailed(jobName, businessDate, reason, null);
    }

    /*
     * 세대까지 맞을 때만 성공으로 닫는다(#591). 건수가 null 이면 건수 없이 닫는다.
     * 같은 서버가 새 세대를 잡았으면 소유자 조건은 통과해서, 세대를 보지 않으면 낡은 시도가 새 시도의 행을 닫는다.
     */
    @Transactional
    public void succeedAttempt(String jobName, LocalDate businessDate, int attemptNo, Integer processedCount) {
        close(jobName, businessDate, BatchStatus.SUCCESS, null, processedCount, attemptNo);
    }

    // 세대까지 맞을 때만 실패로 닫고, 닫았을 때만 알린다(#591).
    public void failAttempt(String jobName, LocalDate businessDate, int attemptNo, String reason) {
        closeAsFailed(jobName, businessDate, reason, attemptNo);
    }

    /*
     * 실패로 닫는 쪽은 그 작업을 더 돌지 않는다. 그래서 닫지 못하면 돌다 만 행으로 적어 둔다(#1510).
     * 트랜잭션은 저장소의 close 가 연다. 여기에 걸면 커넥션을 얻지 못한 예외가 이 메서드 밖에서 나 잡지 못한다.
     */
    private void closeAsFailed(String jobName, LocalDate businessDate, String reason, Integer attemptNo) {
        boolean closed;
        try {
            closed = close(jobName, businessDate, BatchStatus.FAILED, shorten(reason), null, attemptNo);
        } catch (RuntimeException failure) {
            abandon(List.of(jobName), businessDate);
            throw failure;
        }
        if (closed) {
            alert.failed(jobName, businessDate, reason);
        }
    }

    /*
     * 멈춘 행과 소유자가 표식인 행을 찾아 이어받는다. 이어받은 행을 돌려준다.
     *
     * 내 소유는 찾지 않는다. 내가 들고 있는데 갱신이 멈췄다면 내 생존 신호가 막힌 것이고,
     * 그것을 내가 다시 가져오면 돌고 있는 작업을 한 번 더 돌릴 수 있다. 내가 돌다 만 행은
     * releaseAbandoned 가 표식으로 바꿔 내놓으므로 여기서 다시 집는다(#1510).
     *
     * 재실행을 요청받은 행은 멈춘 서버를 이어받은 것이 아니라 관리자의 요청을 시작한 것이라
     * 이어받기 경보를 보내지 않고 시작만 남긴다(#1231).
     */
    @Transactional
    public List<BatchExecutionLog> takeOverStale() {
        LocalDateTime staleBefore = now().minus(STALE_AFTER);
        List<BatchExecutionLog> taken = new ArrayList<>();
        List<BatchExecutionLog> targets = logs.findTakeOverTargets(ownerId, staleBefore, MARKER_OWNERS);
        // 행을 하나라도 잠근 뒤에 지우면, 그 행을 기다리며 집합을 잠근 releaseAbandoned 와 서로 기다린다
        forgetAbandoned(targets.stream()
                .map(target -> new ExecutionKey(target.getJobName(), target.getBusinessDate())).toList());
        for (BatchExecutionLog stale : targets) {
            if (logs.takeOver(stale.getJobName(), stale.getBusinessDate(), ownerId, now(), staleBefore,
                    MARKER_OWNERS) == 1) {
                if (RETRY_REQUESTED_OWNER.equals(stale.getOwnerId())) {
                    log.info("event=BATCH_MANUAL_RETRY_STARTED job={} businessDate={} owner={}",
                            stale.getJobName(), stale.getBusinessDate(), ownerId);
                } else {
                    alert.takenOver(stale.getJobName(), stale.getBusinessDate(), stale.getOwnerId(), ownerId);
                }
                /*
                 * takeOver 는 벌크 UPDATE라 stale 의 attemptNo 는 그대로다. 묶음 밖 작업을
                 * 다시 돌리려면 오른 세대가 필요해 다시 읽는다(#360).
                 */
                taken.add(reload(stale.getJobName(), stale.getBusinessDate()));
            }
        }
        return taken;
    }

    /*
     * 자동 재실행 한 번을 기록한다. 상한에 닿았으면 false 다.
     *
     * 횟수를 코드가 들고 있지 않고 행이 들고 있다. 이어받은 서버도 같은 행을 보므로 서버가
     * 바뀌어도 상한이 이어진다.
     *
     * 내 소유가 아니면 false 다. 임대를 잃은 서버가 새 소유자의 재실행 예산을 깎는 것을 막는다.
     * 그래서 false 는 "상한에 닿았다" 와 "내 것이 아니다" 를 함께 뜻하고, 둘 다 더 돌리지
     * 않는다는 결론이 같다.
     */
    @Transactional
    public boolean recordRetry(String jobName, LocalDate businessDate, String reason) {
        return logs.recordRetry(
                jobName, businessDate, shorten(reason), ownerId, null, MAX_AUTO_RETRIES, now()) == 1;
    }

    // 세대까지 맞을 때만 자동 재실행을 기록한다(#591). 낡은 시도가 새 시도의 재실행 예산을 깎지 못한다.
    @Transactional
    public boolean recordRetryAttempt(String jobName, LocalDate businessDate, int attemptNo, String reason) {
        return logs.recordRetry(
                jobName, businessDate, shorten(reason), ownerId, attemptNo, MAX_AUTO_RETRIES, now()) == 1;
    }

    /*
     * 실패한 행만 실행 중으로 되돌리고 이 서버가 소유한다. 되돌린 뒤 이 서버가 직접 돈다.
     * 분석의 일별 집계가 실패한 날짜를 다시 잡을 때 쓴다(DailyAggregationRunner).
     * 상태를 조건에 넣었으므로 두 번 불러도 한 번만 걸린다. 시작 시각과 처리 건수도 이
     * 시도의 것으로 새로 한다(#359).
     */
    @Transactional
    public boolean retry(String jobName, LocalDate businessDate) {
        forgetAbandoned(List.of(new ExecutionKey(jobName, businessDate)));
        return logs.restartFailed(jobName, businessDate, ownerId, now()) == 1;
    }

    /*
     * 이미 성공한 묶음 단계를 다시 돌게 FAILED 로 되돌린다(#1544). 앞 단계를 다시 돌리기 전에 실행기가 부른다.
     * 실행 중으로 바꾸지 않는다. 앞 단계가 다시 실패해 묶음이 멈추면 아무도 돌지 않는 행이 생존 신호로 살아 있게 된다.
     * 성공하지 않은 단계와 아직 돌지 않은 단계는 건드리지 않는다.
     *
     * 묶음이 내 것이 아니면 아무것도 바꾸지 않고 false 다. 점유 확인과 되돌리기를 한 트랜잭션에 두어,
     * 확인한 뒤 멈췄다 깨어난 서버가 이어받은 서버가 이미 끝낸 단계를 실패로 되돌리지 않게 한다.
     */
    @Transactional
    public boolean requireRerun(List<String> jobNames, LocalDate businessDate) {
        if (!renew(BatchJobRegistry.BUNDLE, businessDate)) {
            return false;
        }
        int reopened = logs.reopenSucceeded(jobNames, businessDate, "앞 단계를 다시 돌려 이 단계도 다시 돌린다", now());
        if (reopened > 0) {
            log.info("event=BATCH_STEPS_REOPENED businessDate={} rowCount={}", businessDate, reopened);
        }
        return true;
    }

    /*
     * 관리자의 수동 재실행이다. retry 와 같이 실패한 행만 되돌리되, 소유자를 이 서버가 아니라
     * 요청 표식으로 둔다. 요청을 받은 API 서버는 묶음을 돌리지 않고, 배치 서버의 이어받기가
     * 다음 스캔에 집어 배치 설정의 시간 제한으로 돈다(#1231).
     */
    @Transactional
    public boolean requestRetry(String jobName, LocalDate businessDate) {
        return logs.restartFailed(jobName, businessDate, RETRY_REQUESTED_OWNER, now()) == 1;
    }

    /*
     * 분석이 쓰는 재실행이다. 실패한 행과 이미 끝난(성공) 행을 모두 실행 중으로 되돌린다.
     * RUNNING인 행은 조건에 걸리지 않아 아무것도 바뀌지 않는다. retry와 같이 시작 시각과
     * 처리 건수를 새로 한다(#359).
     */
    @Transactional
    public boolean rerun(String jobName, LocalDate businessDate) {
        forgetAbandoned(List.of(new ExecutionKey(jobName, businessDate)));
        return logs.restartFinished(jobName, businessDate, ownerId, now()) == 1;
    }

    /*
     * 분석의 수동 재계산이 끝난 행(FAILED, SUCCESS)을 배치 서버에 넘길 때 쓴다(#1238).
     * rerun 과 같이 되돌리되 소유자를 요청 표식으로 두어, 배치 서버의 이어받기가 다음 스캔에 집는다.
     */
    @Transactional
    public boolean requestRerun(String jobName, LocalDate businessDate) {
        return logs.restartFinished(jobName, businessDate, RETRY_REQUESTED_OWNER, now()) == 1;
    }

    /*
     * 분석의 수동 재계산이 실행 행이 아직 없는 날짜를 배치 서버에 넘길 때 쓴다(#1238).
     * claim 과 같이 행을 만들고 다시 읽어 판정하되 소유자를 요청 표식으로 둔다.
     * 배치 서버가 집기 전에 같은 날짜의 요청이 또 오면 소유자로 둘을 가르지 못해 둘 다 true 다.
     * 그래도 이어받기의 조건부 UPDATE 가 한 서버에만 걸려 집계는 한 번만 돈다.
     */
    @Transactional
    public boolean requestClaim(String jobName, LocalDate businessDate) {
        logs.upsertClaim(jobName, businessDate, RETRY_REQUESTED_OWNER, now());
        BatchExecutionLog row = reload(jobName, businessDate);
        return row.getStatus() == BatchStatus.RUNNING && RETRY_REQUESTED_OWNER.equals(row.getOwnerId());
    }

    /*
     * 실행 행의 소유자와 세대가 지금도 맞는지 본다(#360).
     *
     * 호출자 트랜잭션에 참여해 행을 잠근다. succeed/fail의 소유자 조건만으로는 임대를 잃은
     * 서버를 막지 못한다. 그 조건은 결과가 이미 커밋된 뒤에야 걸린다. 여기서는 결과를 공개하기
     * 전에, 같은 트랜잭션 안에서 확인하고 맞지 않으면 그 트랜잭션 전체를 롤백시킨다.
     */
    @Transactional
    public void assertCurrentAttempt(String jobName, LocalDate businessDate, int attemptNo) {
        BatchExecutionLog row = logs.findByJobNameAndBusinessDateForUpdate(jobName, businessDate)
                .orElseThrow(() -> new IllegalStateException(
                        "batch_execution_log missing row: " + jobName + " " + businessDate));
        if (!isMine(row) || row.getAttemptNo() != attemptNo) {
            throw new IllegalStateException(
                    "attempt no longer current: " + jobName + " " + businessDate
                            + " expected=" + attemptNo + " actual=" + row.getAttemptNo()
                            + " owner=" + row.getOwnerId());
        }
    }

    /*
     * 실행 중 행을 닫는다. 내 소유일 때만 닫히고, 아니면 0건이다.
     *
     * 소유자 조건이 없으면 생존 신호가 끊겼다가 늦게 깨어난 서버가 남의 실행을 닫는다.
     * 임대 시간이 지났다는 것은 상대가 멈췄다는 뜻이 아니라 그렇게 보였다는 뜻뿐이다.
     *
     * 닫지 못한 것은 알리지 않는다. 그 행은 이미 다른 서버가 들고 있어서 그쪽이 판정한다.
     * 양쪽이 알리면 한 번의 장애가 두 번 울린다.
     *
     * attemptNo 가 null 이면 세대를 보지 않는다. null 은 소유자만 보는 공개 메서드만 넘긴다(#591).
     */
    private boolean close(String jobName, LocalDate businessDate, BatchStatus status, String reason,
                          Integer processedCount, Integer attemptNo) {
        if (logs.close(jobName, businessDate, status, reason, processedCount, ownerId, attemptNo, now()) == 1) {
            return true;
        }
        log.warn("event=BATCH_EXECUTION_CLOSE_SKIPPED reason=NOT_OWNER_OR_STALE_ATTEMPT job={} businessDate={} status={} attemptNo={}",
                jobName, businessDate, status, attemptNo);
        return false;
    }

    private boolean isMine(BatchExecutionLog row) {
        return ownerId.equals(row.getOwnerId());
    }

    private BatchExecutionLog reload(String jobName, LocalDate businessDate) {
        return logs.findByJobNameAndBusinessDate(jobName, businessDate).orElseThrow();
    }

    /** 멈춘 실행 중 행 하나를 이어받는다. 조건에 걸린 서버만 1건을 받는다. */
    private boolean takeOver(String jobName, LocalDate businessDate) {
        LocalDateTime at = now();
        return logs.takeOver(jobName, businessDate, ownerId, at, at.minus(STALE_AFTER), MARKER_OWNERS) == 1;
    }

    private String shorten(String reason) {
        return reason == null || reason.length() <= 500 ? reason : reason.substring(0, 500);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private record ExecutionKey(String jobName, LocalDate businessDate) {
    }
}
