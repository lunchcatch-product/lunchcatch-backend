package com.lunchcatch.adserving.impression.service;

import com.lunchcatch.adserving.impression.repository.DispatchLeaseRepository;
import com.lunchcatch.adserving.impression.repository.ImpressionDispatchRepository;
import com.lunchcatch.adserving.impression.repository.ImpressionDispatchRepository.PendingImpression;
import com.lunchcatch.adserving.impression.repository.ImpressionDispatchRepository.PendingSummary;
import com.lunchcatch.billing.contract.DeductionOutcome;
import com.lunchcatch.billing.contract.DeductionRequest;
import com.lunchcatch.billing.contract.PointDeductor;
import com.lunchcatch.global.config.BacklogMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/*
 * 커밋된 유효 노출을 모아 정산에 넘긴다(노출 수집 v2, #1010). 노출 요청은 정산을 부르지 않는다.
 *
 * 한 회차는 점유 → 넘길 노출 읽기 → 트랜잭션 밖에서 deductAll → 결과 적기 순서다. 정산은 트랜잭션 안에서 부르면 거절한다.
 * 판정이 커밋된 노출에는 넘긴 시각을 적고 실패한 노출은 시도 횟수만 올린다. 둘은 한 트랜잭션이다.
 * 결과를 적기 전에 멈추면 같은 노출을 다시 넘긴다. 정산이 serveId 로 멱등이라 과금은 한 번이고 처음 판정을 돌려준다.
 * 묶음이 가득 차면 점유를 연장하고 다음 묶음을 넘긴다. 밀렸다 풀릴 때 따라잡는다.
 */
@Slf4j
@Service
public class ImpressionDispatchService {

    static final String DISPATCHED_METRIC = "adserving_impression_dispatched_total";
    static final String FAILED_METRIC = "adserving_impression_dispatch_failed_total";
    static final String ERROR_METRIC = "adserving_impression_dispatch_error_total";
    static final String BACKLOG_METRIC = "adserving_impression_dispatch_backlog";
    static final String DEDUCT_DURATION_METRIC = "adserving_impression_dispatch_deduct_seconds";
    static final String DEDUCT_BATCH_METRIC = "adserving_impression_dispatch_deduct_batch";

    // 1초 주기라 약 10초 동안 다시 해 본다. 닿으면 읽지 않고 밀린 수로만 보인다
    static final int MAX_ATTEMPTS = 10;
    static final Duration LEASE_TTL = Duration.ofSeconds(30);
    // develop 의 노출 릴레이와 같은 이름이다. 공통 지표의 꼬리표이자 기준 설정의 키다(-obs2 #1443)
    static final String RELAY_NAME = "adserving.impression";
    // 밀려 한 번 도는 실행이 길어지면 그 사이에도 이 간격으로 센다(develop 의 #1281). Prometheus 의 수집 간격이다
    static final Duration BACKLOG_COUNT_INTERVAL = Duration.ofSeconds(15);

    private final DispatchLeaseRepository lease;
    private final ImpressionDispatchRepository impressions;
    private final PointDeductor pointDeductor;
    private final TransactionTemplate transactions;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final AtomicLong backlog = new AtomicLong();
    private final AtomicReference<LocalDateTime> oldestPending = new AtomicReference<>();
    private final AtomicLong abandoned = new AtomicLong();
    private final BacklogMetrics backlogMetrics;
    private Instant backlogCountedAt;

    public ImpressionDispatchService(DispatchLeaseRepository lease, ImpressionDispatchRepository impressions,
                                     PointDeductor pointDeductor, TransactionTemplate transactions,
                                     MeterRegistry meterRegistry, Clock clock, BacklogMetrics backlogMetrics) {
        this.lease = lease;
        this.impressions = impressions;
        this.pointDeductor = pointDeductor;
        this.transactions = transactions;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        this.backlogMetrics = backlogMetrics;
        meterRegistry.gauge(BACKLOG_METRIC, backlog);
        // 공통 이름의 릴레이 지표다(-obs2 #1443). 백그라운드 작업 대시보드가 버전과 상관없이 같은 쿼리로 그린다
        backlogMetrics.relay(RELAY_NAME, backlog::get, oldestPending::get);
        backlogMetrics.abandoned(RELAY_NAME, abandoned::get);
    }

    /*
     * 점유를 확인하지 못하면(Valkey 장애) 이 회차를 건너뛴다. 정산의 소진 카운터도 Valkey 라 어차피 차감이 되지 않는다.
     * 정산이 예외를 던지면 아무것도 적지 않고 회차를 끝낸다. 다음 주기에 같은 묶음을 다시 넘긴다.
     * 두 경우 모두 예외를 올리지 않는다. 스케줄러가 다음 주기를 그대로 돌게 한다(장애 처리 설계 "노출 릴레이").
     */
    public void dispatchPending() {
        if (!acquire()) {
            return;
        }
        LocalDateTime from = LocalDate.now(clock).minusDays(1).atStartOfDay();
        try {
            boolean more = dispatchBatch(from);
            while (more && lease.renew(LEASE_TTL)) {
                if (backlogCountDue()) {
                    countBacklog(from);
                }
                more = dispatchBatch(from);
            }
            countBacklog(from);
        } catch (RuntimeException e) {
            meterRegistry.counter(ERROR_METRIC).increment();
            log.warn("event=ADSERVING_IMPRESSION_DISPATCH_FAILED fallback=RETRY_NEXT_RUN", e);
            countBacklog(from);
        } finally {
            release();
        }
    }

    /*
     * 밀린 양은 실행이 끝날 때 세고, 밀려 한 번 도는 실행이 길어지면 그 사이에도 BACKLOG_COUNT_INTERVAL 마다 센다(develop 의 #1281).
     * 이 버전은 원래 실행이 끝날 때만 셌다. 밀려 실행이 끝나지 않으면 값이 굳어, develop 과 같은 간격으로 맞춘다(-obs2 #1443).
     * 세지 못하면(DB 장애) 지난 값을 그대로 둔다. 가장 이른 시각이 그대로라 대기 시간은 계속 는다.
     */
    private boolean backlogCountDue() {
        return backlogCountedAt == null || !clock.instant().isBefore(backlogCountedAt.plus(BACKLOG_COUNT_INTERVAL));
    }

    private void countBacklog(LocalDateTime from) {
        backlogCountedAt = clock.instant();
        try {
            PendingSummary pending = impressions.countPending(from, LocalDateTime.now(clock), MAX_ATTEMPTS);
            backlog.set(pending.count());
            oldestPending.set(pending.oldest());
            abandoned.set(pending.abandoned());
        } catch (RuntimeException e) {
            meterRegistry.counter(ERROR_METRIC).increment();
            log.warn("event=ADSERVING_IMPRESSION_BACKLOG_COUNT_FAILED fallback=KEEP_LAST", e);
        }
    }

    /*
     * 한 묶음을 넘기고 결과를 적는다. 묶음이 가득 찼고 실패가 없어 더 남았을 수 있으면 true 다.
     * 실패한 노출은 다시 넘길 시각을 미뤘으므로 같은 회차에 이어서 넘기지 않는다. 실패가 몰릴 때 정산을 거듭 부르지 않는다(REL-2-06).
     */
    private boolean dispatchBatch(LocalDateTime from) {
        List<PendingImpression> batch = impressions.findPending(from, LocalDateTime.now(clock), MAX_ATTEMPTS,
                PointDeductor.MAX_BATCH_SIZE);
        if (batch.isEmpty()) {
            return false;
        }
        /*
         * 정산 한 번에 걸린 시간과 넘긴 건수로 릴레이의 처리량을 가른다(#997).
         * 정산이 예외를 던져도 걸린 시간은 남긴다.
         */
        meterRegistry.summary(DEDUCT_BATCH_METRIC).record(batch.size());
        Timer.Sample sample = Timer.start(meterRegistry);
        List<DeductionOutcome> outcomes;
        try {
            outcomes = pointDeductor.deductAll(batch.stream()
                    .map(impression -> new DeductionRequest(impression.serveId(), impression.campaignId(), impression.businessDate()))
                    .toList());
        } finally {
            sample.stop(meterRegistry.timer(DEDUCT_DURATION_METRIC));
        }
        Map<UUID, PendingImpression> byServeId = batch.stream()
                .collect(Collectors.toMap(PendingImpression::serveId, Function.identity()));
        List<PendingImpression> dispatched = new ArrayList<>();
        List<PendingImpression> failed = new ArrayList<>();
        for (DeductionOutcome outcome : outcomes) {
            PendingImpression impression = byServeId.get(outcome.serveId());
            if (impression != null) {
                (outcome.failed() ? failed : dispatched).add(impression);
            }
        }
        LocalDateTime now = LocalDateTime.now(clock);
        transactions.executeWithoutResult(status -> {
            impressions.markDispatched(dispatched, now);
            impressions.markFailed(failed, now);
        });
        meterRegistry.counter(DISPATCHED_METRIC).increment(dispatched.size());
        // 발행 지연은 노출을 받은 시각부터 넘긴 시각까지다(develop 의 #1205, -obs2 #1443)
        dispatched.forEach(impression -> backlogMetrics.publishDelay(RELAY_NAME,
                Duration.between(impression.createdAt(), now)));
        meterRegistry.counter(FAILED_METRIC).increment(failed.size());
        return failed.isEmpty() && batch.size() == PointDeductor.MAX_BATCH_SIZE;
    }

    private boolean acquire() {
        try {
            return lease.acquire(LEASE_TTL);
        } catch (DataAccessException e) {
            meterRegistry.counter(ERROR_METRIC).increment();
            log.warn("event=ADSERVING_IMPRESSION_DISPATCH_LEASE_FAILED fallback=SKIP_RUN", e);
            return false;
        }
    }

    // 풀지 못해도 30초 뒤 만료된다. 다음 회차가 그만큼 늦을 뿐이다
    private void release() {
        try {
            lease.release();
        } catch (DataAccessException e) {
            log.warn("event=ADSERVING_IMPRESSION_DISPATCH_LEASE_RELEASE_FAILED fallback=WAIT_EXPIRY", e);
        }
    }
}
