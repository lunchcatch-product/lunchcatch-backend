package com.lunchcatch.adserving.impression.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.adserving.config.AdservingTuningDefaults;
import com.lunchcatch.adserving.impression.repository.DispatchLeaseRepository;
import com.lunchcatch.adserving.impression.repository.ImpressionDispatchRepository;
import com.lunchcatch.adserving.impression.repository.ImpressionDispatchRepository.PendingImpression;
import com.lunchcatch.adserving.impression.repository.ImpressionDispatchRepository.PendingSummary;
import com.lunchcatch.global.config.BacklogMetrics;
import com.lunchcatch.billing.contract.DeductionOutcome;
import com.lunchcatch.billing.contract.DeductionRequest;
import com.lunchcatch.billing.contract.DeductionStatus;
import com.lunchcatch.billing.contract.PointDeductor;
import com.lunchcatch.global.config.ClockConfig;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class ImpressionDispatchServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 27, 12, 0, 0);
    private static final LocalDate TODAY = NOW.toLocalDate();

    private final DispatchLeaseRepository lease = mock(DispatchLeaseRepository.class);
    private final ImpressionDispatchRepository impressions = mock(ImpressionDispatchRepository.class);
    private final PointDeductor pointDeductor = mock(PointDeductor.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final Clock clock = Clock.fixed(NOW.atZone(ClockConfig.ZONE).toInstant(), ClockConfig.ZONE);
    private final ImpressionDispatchService service = new ImpressionDispatchService(
            lease, impressions, pointDeductor, new ImmediateTransactions(), meterRegistry, clock,
            new BacklogMetrics(meterRegistry, clock), AdservingTuningDefaults.dispatch());

    // 밀린 양은 넘기기의 결과와 상관없이 회차마다 센다. 따로 보지 않는 시험은 밀린 것이 없는 것으로 둔다
    @BeforeEach
    void 밀린_것이_없다() {
        when(impressions.countPending(any(), any())).thenReturn(new PendingSummary(0, null, 0, 0));
        // 따로 보지 않는 시험은 발행한 노출을 모두 표시한 것으로 둔다
        when(impressions.markDispatched(anyList(), any())).thenAnswer(invocation -> ((List<?>) invocation.getArgument(0)).size());
    }

    @Test
    void 다른_서버가_점유_중이면_넘기지_않는다() {
        when(lease.acquire(any())).thenReturn(false);

        service.dispatchPending();

        verifyNoInteractions(impressions, pointDeductor);
        verify(lease, never()).release();
    }

    @Test
    void 점유를_확인하지_못하면_넘기지_않고_예외를_올리지_않는다() {
        when(lease.acquire(any())).thenThrow(new RedisConnectionFailureException("Valkey 가 멈췄다"));

        assertThatCode(service::dispatchPending).doesNotThrowAnyException();

        verifyNoInteractions(impressions, pointDeductor);
    }

    @Test
    void 어제_00시_이후의_다시_넘길_시각이_지난_시도_횟수_상한_아래인_노출을_1000건까지_읽는다() {
        when(lease.acquire(Duration.ofSeconds(30))).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of());

        service.dispatchPending();

        verify(impressions).findPending(TODAY.minusDays(1).atStartOfDay(), NOW, PointDeductor.MAX_BATCH_SIZE);
        verifyNoInteractions(pointDeductor);
        verify(lease).release();
    }

    @Test
    void 판정이_커밋된_노출은_넘긴_시각을_적고_실패한_노출은_시도_횟수를_올린다() {
        PendingImpression billed = pending(1);
        PendingImpression failed = pending(2);
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of(billed, failed));
        when(pointDeductor.deductAll(anyList())).thenReturn(List.of(
                DeductionOutcome.judged(billed.serveId(), DeductionStatus.BILLED),
                DeductionOutcome.failed(failed.serveId())));

        service.dispatchPending();

        verify(pointDeductor).deductAll(List.of(request(billed), request(failed)));
        verify(impressions).markDispatched(List.of(billed), NOW);
        verify(impressions).markFailed(List.of(failed), NOW, 10);
        assertThat(meterRegistry.counter(ImpressionDispatchService.DISPATCHED_METRIC).count()).isEqualTo(1);
        assertThat(meterRegistry.counter(ImpressionDispatchService.FAILED_METRIC).count()).isEqualTo(1);
        verify(lease).release();
    }

    // 정산 한 번에 걸린 시간과 넘긴 건수로 릴레이의 처리량을 가른다(#997 부하 시험에서 릴레이가 초당 약 20건에 머물렀다)
    @Test
    void 정산에_한_번_넘길_때마다_걸린_시간과_넘긴_건수를_지표로_낸다() {
        PendingImpression first = pending(1);
        PendingImpression second = pending(2);
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of(first, second));
        when(pointDeductor.deductAll(anyList())).thenAnswer(invocation -> judgedAll(invocation.getArgument(0)));

        service.dispatchPending();

        assertThat(meterRegistry.get(ImpressionDispatchService.DEDUCT_DURATION_METRIC).timer().count()).isEqualTo(1);
        assertThat(meterRegistry.get(ImpressionDispatchService.DEDUCT_BATCH_METRIC).summary().totalAmount()).isEqualTo(2);
    }

    @Test
    void 정산이_예외를_던지면_아무것도_적지_않고_다음_주기에_같은_묶음을_다시_넘긴다() {
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of(pending(1)));
        when(pointDeductor.deductAll(anyList())).thenThrow(new QueryTimeoutException("정산의 Valkey 가 늦다"));

        assertThatCode(service::dispatchPending).doesNotThrowAnyException();

        verify(impressions, never()).markDispatched(anyList(), any());
        verify(impressions, never()).markFailed(anyList(), any(), anyInt());
        assertThat(meterRegistry.counter(ImpressionDispatchService.ERROR_METRIC).count()).isEqualTo(1);
        verify(lease).release();
    }

    @Test
    void 한_묶음이_가득_차면_점유를_연장하고_다음_묶음을_넘긴다() {
        List<PendingImpression> full = IntStream.rangeClosed(1, PointDeductor.MAX_BATCH_SIZE).mapToObj(this::pending).toList();
        List<PendingImpression> rest = List.of(pending(5_000));
        when(lease.acquire(any())).thenReturn(true);
        when(lease.renew(Duration.ofSeconds(30))).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(full, rest);
        when(pointDeductor.deductAll(anyList())).thenAnswer(invocation -> judgedAll(invocation.getArgument(0)));

        service.dispatchPending();

        verify(pointDeductor, times(2)).deductAll(anyList());
        verify(lease).renew(Duration.ofSeconds(30));
        assertThat(meterRegistry.counter(ImpressionDispatchService.DISPATCHED_METRIC).count())
                .isEqualTo(PointDeductor.MAX_BATCH_SIZE + 1);
    }

    // 실패한 노출은 다시 넘길 시각이 미뤄지므로 같은 회차에 바로 다시 넘기지 않는다(REL-2-06)
    @Test
    void 가득_찬_묶음에_실패가_있으면_같은_회차에_이어서_넘기지_않는다() {
        List<PendingImpression> full = IntStream.rangeClosed(1, PointDeductor.MAX_BATCH_SIZE).mapToObj(this::pending).toList();
        when(lease.acquire(any())).thenReturn(true);
        when(lease.renew(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(full);
        when(pointDeductor.deductAll(anyList())).thenAnswer(invocation -> {
            List<DeductionRequest> requests = invocation.getArgument(0);
            return requests.stream().map(request -> DeductionOutcome.failed(request.serveId())).toList();
        });

        service.dispatchPending();

        verify(pointDeductor, times(1)).deductAll(anyList());
        verify(lease, never()).renew(any());
    }

    @Test
    void 점유를_연장하지_못하면_그_회차를_끝낸다() {
        List<PendingImpression> full = IntStream.rangeClosed(1, PointDeductor.MAX_BATCH_SIZE).mapToObj(this::pending).toList();
        when(lease.acquire(any())).thenReturn(true);
        when(lease.renew(any())).thenReturn(false);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(full);
        when(pointDeductor.deductAll(anyList())).thenAnswer(invocation -> judgedAll(invocation.getArgument(0)));

        service.dispatchPending();

        verify(pointDeductor, times(1)).deductAll(anyList());
    }

    // 넘긴 순간에 잰다. 저장한 지 3초 뒤에 넘긴 노출이다
    @Test
    void 넘긴_노출의_발행_지연을_남기고_실패한_노출은_남기지_않는다() {
        PendingImpression billed = pending(1);
        PendingImpression failed = pending(2);
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of(billed, failed));
        when(pointDeductor.deductAll(anyList())).thenReturn(List.of(
                DeductionOutcome.judged(billed.serveId(), DeductionStatus.BILLED), DeductionOutcome.failed(failed.serveId())));

        service.dispatchPending();

        Timer delay = meterRegistry.get("outbox.relay.publish.delay").tag("relay", ImpressionDispatchService.RELAY_NAME).timer();
        assertThat(delay.count()).isEqualTo(1);
        assertThat(delay.totalTime(TimeUnit.SECONDS)).isEqualTo(3);
    }

    // 다른 서버가 먼저 표시한 노출은 조건부 표시에서 빠진다. 발행 수는 실제로 표시한 행 수로 세고, 그 청크의 발행 지연과 판정별 수는 남기지 않는다(#1213, #1273)
    @Test
    void 일부만_표시하면_표시한_행_수로_세고_발행_지연과_판정별_수는_남기지_않는다() {
        PendingImpression first = pending(1);
        PendingImpression second = pending(2);
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of(first, second));
        when(pointDeductor.deductAll(anyList())).thenAnswer(invocation -> judgedAll(invocation.getArgument(0)));
        when(impressions.markDispatched(anyList(), any())).thenReturn(1);

        service.dispatchPending();

        assertThat(meterRegistry.counter(ImpressionDispatchService.DISPATCHED_METRIC).count()).isEqualTo(1);
        assertThat(meterRegistry.get("outbox.relay.publish.delay").timer().count()).isZero();
        assertThat(billing("BILLED")).isZero();
    }

    @Test
    void 표시한_노출을_정산이_돌려준_판정별로_센다() {
        PendingImpression billed = pending(1);
        PendingImpression budget = pending(2);
        PendingImpression closed = pending(3);
        PendingImpression failed = pending(4);
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of(billed, budget, closed, failed));
        when(pointDeductor.deductAll(anyList())).thenReturn(List.of(
                DeductionOutcome.judged(billed.serveId(), DeductionStatus.BILLED),
                DeductionOutcome.judged(budget.serveId(), DeductionStatus.NOT_BILLED_BUDGET),
                DeductionOutcome.judged(closed.serveId(), DeductionStatus.NOT_BILLED_CLOSED),
                DeductionOutcome.failed(failed.serveId())));

        service.dispatchPending();

        assertThat(billing("BILLED")).isEqualTo(1);
        assertThat(billing("NOT_BILLED_BUDGET")).isEqualTo(1);
        assertThat(billing("NOT_BILLED_CLOSED")).isEqualTo(1);
        // 실패한 노출은 판정이 없어 세지 않는다. 다음 주기에 판정을 받으면 그때 센다
        assertThat(meterRegistry.find(ImpressionDispatchService.BILLING_METRIC).counters().stream()
                .mapToDouble(Counter::count).sum()).isEqualTo(3);
    }

    // 첫 노출도 increase() 에 잡히게 판정마다 기동 때 0 으로 둔다
    @Test
    void 판정별_수는_기동_때_정산의_판정마다_0으로_있다() {
        for (DeductionStatus status : DeductionStatus.values()) {
            assertThat(billing(status.name())).isZero();
        }
    }

    private double billing(String status) {
        return meterRegistry.get(ImpressionDispatchService.BILLING_METRIC).tag("status", status).counter().count();
    }

    // 밀려 한 번 도는 실행이 길어져도 밀린 양이 그 사이에 새로 보인다. 두 번째 묶음을 읽을 때 첫 묶음 뒤의 값이 이미 게이지에 있어야 한다
    @Test
    void 밀려_오래_도는_실행은_첫_묶음_뒤와_끝날_때_밀린_양을_센다() {
        List<PendingImpression> full = IntStream.rangeClosed(1, PointDeductor.MAX_BATCH_SIZE).mapToObj(this::pending).toList();
        List<Double> seenAtSecondBatch = new ArrayList<>();
        when(lease.acquire(any())).thenReturn(true);
        when(lease.renew(any())).thenReturn(true);
        when(impressions.countPending(any(), any()))
                .thenReturn(new PendingSummary(500, NOW, 0, 0), new PendingSummary(1, NOW, 0, 0));
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(full).thenAnswer(invocation -> {
            seenAtSecondBatch.add(relayGauge("outbox.relay.backlog"));
            return List.of(pending(5_000));
        });
        when(pointDeductor.deductAll(anyList())).thenAnswer(invocation -> judgedAll(invocation.getArgument(0)));

        service.dispatchPending();

        assertThat(seenAtSecondBatch).containsExactly(500.0);
        assertThat(relayGauge("outbox.relay.backlog")).isEqualTo(1);
    }

    // 세는 쿼리는 밀린 노출이 많을수록 느려 묶음마다 세지 않는다. 실행 중에는 15초가 지나야 다시 세고 끝날 때 한 번 더 센다(#1280)
    @Test
    void 실행_중에는_15초가_지나야_밀린_양을_다시_센다() {
        // 정산 한 번에 10초가 걸린다고 둔다. 묶음 뒤의 시각은 10, 20, 30, 40초다
        List<LocalDateTime> countedAt = countedAtWhileDeducting(10, 10, 10, 10);

        // 10초(처음), 30초(15초 지남), 끝날 때(40초)다. 20초는 처음 센 뒤 10초라 건너뛴다
        assertThat(countedAt).containsExactly(NOW.plusSeconds(10), NOW.plusSeconds(30), NOW.plusSeconds(40));
    }

    @Test
    void 처음_센_뒤_14초에는_건너뛰고_15초에는_센다() {
        // 묶음 뒤의 시각은 1, 15, 16, 17초다. 처음 센 1초 뒤로 14초와 15초가 지난 때다
        List<LocalDateTime> countedAt = countedAtWhileDeducting(1, 14, 1, 1);

        assertThat(countedAt).containsExactly(NOW.plusSeconds(1), NOW.plusSeconds(16), NOW.plusSeconds(17));
    }

    // 가득 찬 묶음 셋과 덜 찬 묶음 하나를 넘기며 정산마다 시계를 주어진 초만큼 옮기고, 밀린 양을 센 시각을 돌려준다
    private List<LocalDateTime> countedAtWhileDeducting(long... secondsPerDeduct) {
        AtomicReference<Instant> now = new AtomicReference<>(NOW.atZone(ClockConfig.ZONE).toInstant());
        Clock moving = new Clock() {
            @Override
            public ZoneId getZone() {
                return ClockConfig.ZONE;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        ImpressionDispatchService relay = new ImpressionDispatchService(
                lease, impressions, pointDeductor, new ImmediateTransactions(), new SimpleMeterRegistry(), moving,
                new BacklogMetrics(new SimpleMeterRegistry(), moving), AdservingTuningDefaults.dispatch());
        List<PendingImpression> full = IntStream.rangeClosed(1, PointDeductor.MAX_BATCH_SIZE).mapToObj(this::pending).toList();
        when(lease.acquire(any())).thenReturn(true);
        when(lease.renew(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(full, full, full, List.of(pending(5_000)));
        AtomicInteger deducts = new AtomicInteger();
        when(pointDeductor.deductAll(anyList())).thenAnswer(invocation -> {
            now.set(now.get().plusSeconds(secondsPerDeduct[deducts.getAndIncrement()]));
            return judgedAll(invocation.getArgument(0));
        });
        List<LocalDateTime> countedAt = new ArrayList<>();
        when(impressions.countPending(any(), any())).thenAnswer(invocation -> {
            countedAt.add(invocation.getArgument(1));
            return new PendingSummary(0, null, 0, 0);
        });

        relay.dispatchPending();

        return countedAt;
    }

    @Test
    void 포기한_노출과_읽는_범위_밖의_미발행을_따로_낸다() {
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of());
        when(impressions.countPending(TODAY.minusDays(1).atStartOfDay(), NOW))
                .thenReturn(new PendingSummary(5, NOW.minusSeconds(4), 2, 3));

        service.dispatchPending();

        assertThat(relayGauge("outbox.relay.abandoned")).isEqualTo(2);
        assertThat(meterRegistry.get(ImpressionDispatchService.EXPIRED_METRIC).gauge().value()).isEqualTo(3);
    }

    @Test
    void 밀린_노출_수를_지표로_낸다() {
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of());
        when(impressions.countPending(TODAY.minusDays(1).atStartOfDay(), NOW))
                .thenReturn(new PendingSummary(7, NOW.minusSeconds(4), 0, 0));

        service.dispatchPending();

        assertThat(meterRegistry.get(ImpressionDispatchService.BACKLOG_METRIC).gauge().value()).isEqualTo(7);
        assertThat(meterRegistry.get("outbox.relay.backlog").tag("relay", ImpressionDispatchService.RELAY_NAME)
                .gauge().value()).isEqualTo(7);
        assertThat(meterRegistry.get("outbox.relay.oldest.age").tag("relay", ImpressionDispatchService.RELAY_NAME)
                .gauge().value()).isEqualTo(4);
    }

    @Test
    void 정산이_실패해도_밀린_양은_센다() {
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of(pending(1)));
        when(pointDeductor.deductAll(anyList())).thenThrow(new QueryTimeoutException("정산의 Valkey 가 늦다"));
        when(impressions.countPending(TODAY.minusDays(1).atStartOfDay(), NOW))
                .thenReturn(new PendingSummary(3, NOW.minusSeconds(8), 0, 0));

        service.dispatchPending();

        assertThat(relayGauge("outbox.relay.backlog")).isEqualTo(3);
        assertThat(relayGauge("outbox.relay.oldest.age")).isEqualTo(8);
    }

    @Test
    void 밀린_양을_세지_못하면_지난_값을_두고_오류로_센다() {
        밀린_노출을_한_번_센다();
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.countPending(any(), any())).thenThrow(new QueryTimeoutException("DB 가 늦다"));

        assertThatCode(service::dispatchPending).doesNotThrowAnyException();

        assertThat(relayGauge("outbox.relay.backlog")).isEqualTo(7);
        assertThat(meterRegistry.counter(ImpressionDispatchService.ERROR_METRIC).count()).isEqualTo(1);
        verify(lease).release();
    }

    @Test
    void 다른_서버가_점유하면_이_서버의_밀린_양은_비운다() {
        밀린_노출을_한_번_센다();
        when(lease.acquire(any())).thenReturn(false);

        service.dispatchPending();

        assertThat(relayGauge("outbox.relay.backlog")).isZero();
        assertThat(relayGauge("outbox.relay.oldest.age")).isZero();
        assertThat(relayGauge("outbox.relay.abandoned")).isZero();
        assertThat(meterRegistry.get(ImpressionDispatchService.EXPIRED_METRIC).gauge().value()).isZero();
    }

    @Test
    void 점유를_확인하지_못하면_밀린_양을_그대로_두어_대기_시간이_계속_는다() {
        밀린_노출을_한_번_센다();
        when(lease.acquire(any())).thenThrow(new RedisConnectionFailureException("Valkey 가 멈췄다"));

        service.dispatchPending();

        assertThat(relayGauge("outbox.relay.backlog")).isEqualTo(7);
        assertThat(relayGauge("outbox.relay.oldest.age")).isEqualTo(4);
    }

    private void 밀린_노출을_한_번_센다() {
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of());
        when(impressions.countPending(TODAY.minusDays(1).atStartOfDay(), NOW))
                .thenReturn(new PendingSummary(7, NOW.minusSeconds(4), 2, 3));
        service.dispatchPending();
        reset(lease);
    }

    private double relayGauge(String name) {
        return meterRegistry.get(name).tag("relay", ImpressionDispatchService.RELAY_NAME).gauge().value();
    }

    @Test
    void 밀린_노출이_없으면_대기_시간은_0_이다() {
        when(lease.acquire(any())).thenReturn(true);
        when(impressions.findPending(any(), any(), anyInt())).thenReturn(List.of());
        when(impressions.countPending(TODAY.minusDays(1).atStartOfDay(), NOW)).thenReturn(new PendingSummary(0, null, 0, 0));

        service.dispatchPending();

        assertThat(meterRegistry.get("outbox.relay.oldest.age").tag("relay", ImpressionDispatchService.RELAY_NAME)
                .gauge().value()).isZero();
    }

    private PendingImpression pending(int n) {
        return new PendingImpression(500L + n, new UUID(0, n), 1_000L + n, 101L, TODAY, NOW.minusSeconds(3));
    }

    private static DeductionRequest request(PendingImpression impression) {
        return new DeductionRequest(impression.serveId(), impression.campaignId(), impression.businessDate());
    }

    private static List<DeductionOutcome> judgedAll(List<DeductionRequest> requests) {
        List<DeductionOutcome> outcomes = new ArrayList<>();
        requests.forEach(request -> outcomes.add(DeductionOutcome.judged(request.serveId(), DeductionStatus.BILLED)));
        return outcomes;
    }

    // 콜백을 그 자리에서 돌린다. 마무리 쓰기가 한 트랜잭션으로 묶이는지는 통합 테스트가 본다.
    private static final class ImmediateTransactions extends TransactionTemplate {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(new SimpleTransactionStatus());
        }
    }
}
