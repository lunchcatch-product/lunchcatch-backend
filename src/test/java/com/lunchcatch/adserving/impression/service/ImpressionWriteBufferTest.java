package com.lunchcatch.adserving.impression.service;

import org.springframework.context.SmartLifecycle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.lunchcatch.adserving.config.AdservingTuningDefaults;
import com.lunchcatch.adserving.engine.SlotLabels;
import com.lunchcatch.adserving.feed.repository.ImpressionCountRepository;
import com.lunchcatch.adserving.impression.entity.ImpressionLog;
import com.lunchcatch.adserving.impression.entity.ImpressionLogId;
import com.lunchcatch.adserving.impression.entity.InvalidReason;
import com.lunchcatch.adserving.impression.repository.ImpressionLogInsert.Row;
import com.lunchcatch.adserving.impression.repository.ImpressionLogRepository;
import com.lunchcatch.global.logging.LogContext;
import com.lunchcatch.global.config.BacklogMetrics;
import com.lunchcatch.global.config.ClockConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

@DisplayName("노출 저장 큐")
class ImpressionWriteBufferTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 27);
    private static final LocalDateTime RECEIVED_AT = LocalDateTime.of(2026, 10, 27, 12, 0, 0);

    private final ImpressionLogRepository impressions = mock(ImpressionLogRepository.class);
    private final ImpressionCountRepository counts = mock(ImpressionCountRepository.class);
    private final RecordingTransactions transactions = new RecordingTransactions();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    // 받은 시각보다 3초 뒤다. 대기열에 남은 노출의 대기 시간을 센다
    private final Clock clock = Clock.fixed(RECEIVED_AT.plusSeconds(3).atZone(ClockConfig.ZONE).toInstant(), ClockConfig.ZONE);
    private final ImpressionWriteBuffer buffer = new ImpressionWriteBuffer(impressions, counts, transactions,
            meterRegistry, new BacklogMetrics(meterRegistry, clock), AdservingTuningDefaults.writeBuffer());

    @Test
    @DisplayName("대기열 길이와 가장 오래 기다린 노출의 대기 시간을 워커 공통 지표로 낸다")
    void 워커_공통_지표() {
        buffer.offer(valid(1, false));
        buffer.offer(valid(2, false));

        assertThat(meterRegistry.get("async.worker.queue.size").tag("worker", ImpressionWriteBuffer.BACKLOG_NAME)
                .gauge().value()).isEqualTo(2);
        assertThat(meterRegistry.get("async.worker.oldest.age").tag("worker", ImpressionWriteBuffer.BACKLOG_NAME)
                .gauge().value()).isEqualTo(3);
    }

    @Test
    @DisplayName("대기열 용량을 워커 공통 지표로 낸다")
    void 대기열_용량() {
        assertThat(meterRegistry.get("async.worker.queue.capacity").tag("worker", ImpressionWriteBuffer.BACKLOG_NAME)
                .gauge().value()).isEqualTo(AdservingTuningDefaults.writeBuffer().capacity());
    }

    @AfterEach
    void stop() {
        if (buffer.isRunning()) {
            buffer.stop();
        }
    }

    private static QueuedImpression valid(int n, boolean mismatch) {
        return new QueuedImpression(ImpressionLog.valid(new UUID(0, n), 3_000L + n, TODAY,
                new ImpressionLog.Placement(101L, 55L, SlotLabels.ALLOCATION, 1),
                new ImpressionLog.Sighting(RECEIVED_AT.minusSeconds(1), 37.5, 127.0, null), false), RECEIVED_AT, mismatch);
    }

    private static QueuedImpression soldOut(int n) {
        return new QueuedImpression(ImpressionLog.valid(new UUID(0, n), 3_000L + n, TODAY,
                new ImpressionLog.Placement(101L, 55L, SlotLabels.ALLOCATION, 1),
                new ImpressionLog.Sighting(RECEIVED_AT.minusSeconds(1), 37.5, 127.0, null), true), RECEIVED_AT, false);
    }

    private static QueuedImpression invalid(int n) {
        return new QueuedImpression(ImpressionLog.unknown(new UUID(0, n), 3_000L + n, TODAY, 101L,
                new ImpressionLog.Sighting(RECEIVED_AT.minusSeconds(1), 37.5, 127.0, null)), RECEIVED_AT, false);
    }

    private static QueuedImpression notOwner(int n) {
        return new QueuedImpression(ImpressionLog.notOwner(new UUID(0, n), 3_000L + n, TODAY,
                new ImpressionLog.Placement(101L, 55L, SlotLabels.ALLOCATION, 1),
                new ImpressionLog.Sighting(RECEIVED_AT.minusSeconds(1), 37.5, 127.0, null)), RECEIVED_AT, false);
    }

    // 넘긴 행을 모두 새로 넣은 것으로 돌려준다
    private void insertAll() {
        when(impressions.insertAllIgnore(anyList())).thenAnswer(invocation -> {
            List<Row> rows = invocation.getArgument(0);
            return rows.stream().map(row -> row.log().getId()).collect(Collectors.toSet());
        });
    }

    @Nested
    @DisplayName("로그 문맥")
    class LogContextScope {

        @Test
        void 묶음을_쓰는_동안_새_traceId와_워커_이름이_MDC에_있다() {
            String[] seen = new String[2];
            when(impressions.insertAllIgnore(anyList())).thenAnswer(invocation -> {
                seen[0] = MDC.get(LogContext.TRACE_ID);
                seen[1] = MDC.get(LogContext.JOB);
                return Set.of();
            });
            buffer.offer(valid(1, false));

            buffer.flush();

            assertThat(seen[0]).isNotBlank();
            assertThat(seen[1]).isEqualTo("impression-writer");
            assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
        }
    }

    @Nested
    @DisplayName("넣기")
    class Offer {

        @Test
        void 넣은_노출은_비울_때_한_트랜잭션으로_묶어_저장한다() {
            insertAll();
            QueuedImpression first = valid(1, false);
            QueuedImpression second = invalid(2);
            buffer.offer(first);
            buffer.offer(second);

            buffer.flush();

            verify(impressions).insertAllIgnore(List.of(new Row(first.log(), RECEIVED_AT), new Row(second.log(), RECEIVED_AT)));
            assertThat(transactions.executed).isEqualTo(1);
        }

        @Test
        void 큐가_차면_100ms_기다린_뒤_버리고_센다() {
            IntStream.range(0, AdservingTuningDefaults.writeBuffer().capacity()).forEach(i -> buffer.offer(invalid(i)));

            long started = System.nanoTime();
            buffer.offer(invalid(AdservingTuningDefaults.writeBuffer().capacity()));
            long waitedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();

            assertThat(waitedMs).isGreaterThanOrEqualTo(90);
            assertThat(meterRegistry.counter(ImpressionWriteBuffer.DROPPED_METRIC).count()).isEqualTo(1);
            assertThat(meterRegistry.get(ImpressionWriteBuffer.QUEUE_METRIC).gauge().value())
                    .isEqualTo(AdservingTuningDefaults.writeBuffer().capacity());
        }

        @Test
        void 비울_때_500건씩_나눠_저장한다() {
            insertAll();
            IntStream.range(0, AdservingTuningDefaults.writeBuffer().batchSize() + 1).forEach(i -> buffer.offer(invalid(i)));

            buffer.flush();

            verify(impressions, times(2)).insertAllIgnore(anyList());
        }
    }

    @Nested
    @DisplayName("저장 뒤")
    class AfterWrite {

        @Test
        void 새로_들어간_유효_노출만_트랜잭션이_끝난_뒤_카운터를_올린다() {
            QueuedImpression fresh = valid(1, false);
            QueuedImpression stored = valid(2, false);
            when(impressions.insertAllIgnore(anyList())).thenReturn(Set.of(fresh.log().getId(), invalid(3).log().getId()));
            List<Boolean> countedInTransaction = new ArrayList<>();
            doAnswer(invocation -> {
                countedInTransaction.add(transactions.inside);
                return null;
            }).when(counts).increment(any(), any());
            buffer.offer(fresh);
            buffer.offer(stored);
            buffer.offer(invalid(3));

            buffer.flush();

            verify(counts).increment(TODAY, 101L);
            assertThat(countedInTransaction).containsExactly(false);
        }

        // 저장되기 전에 다시 보낸 노출이 같은 묶음에 둘 들어오면 저장소는 처음 것만 넣는다
        @Test
        void 같은_묶음에_같은_노출이_둘이면_한_번만_센다() {
            QueuedImpression first = valid(1, true);
            QueuedImpression again = valid(1, true);
            when(impressions.insertAllIgnore(anyList())).thenReturn(Set.of(first.log().getId()));
            buffer.offer(first);
            buffer.offer(again);

            buffer.flush();

            verify(counts, times(1)).increment(TODAY, 101L);
            assertThat(meterRegistry.counter(ImpressionWriteBuffer.CAMPAIGN_MISMATCH_METRIC).count()).isEqualTo(1);
        }

        // 처음 저장된 노출이 커밋된 뒤에만 센다. 다시 온 요청은 세지 않는다(#783)
        @Test
        void 캠페인이_달랐던_노출은_새로_들어갔을_때만_센다() {
            QueuedImpression fresh = valid(1, true);
            QueuedImpression stored = valid(2, true);
            when(impressions.insertAllIgnore(anyList())).thenReturn(Set.of(fresh.log().getId()));
            buffer.offer(fresh);
            buffer.offer(stored);

            buffer.flush();

            assertThat(meterRegistry.counter(ImpressionWriteBuffer.CAMPAIGN_MISMATCH_METRIC).count()).isEqualTo(1);
        }

        // 정산에 넘기지 않아 릴레이가 판정을 받지 않는 노출이다. 새로 들어간 것만 판정별 수에 센다(#1273)
        @Test
        void 쿠폰_소진_뒤_노출은_새로_들어갔을_때만_NOT_BILLED_SOLD_OUT_으로_센다() {
            QueuedImpression fresh = soldOut(1);
            QueuedImpression stored = soldOut(2);
            QueuedImpression billable = valid(3, false);
            when(impressions.insertAllIgnore(anyList()))
                    .thenReturn(Set.of(fresh.log().getId(), billable.log().getId()));
            double before = soldOutCount();
            buffer.offer(fresh);
            buffer.offer(stored);
            buffer.offer(billable);

            buffer.flush();

            assertThat(before).isZero();
            assertThat(soldOutCount()).isEqualTo(1);
        }

        // 커밋 뒤 카운터(Valkey)가 실패해도 이미 저장된 소진 노출은 다시 세지 않으므로 그 전에 센다
        @Test
        void 커밋_뒤_카운터가_실패해도_소진_노출은_센다() {
            insertAll();
            doThrow(new IllegalStateException("Valkey 가 멈췄다")).when(counts).increment(any(), any());
            buffer.offer(soldOut(1));
            buffer.offer(soldOut(2));

            try {
                buffer.flush();
            } catch (RuntimeException ignored) {
                // 커밋 뒤 예외는 이 테스트가 보는 것이 아니다
            }

            assertThat(soldOutCount()).isEqualTo(2);
        }

        // 다시 온 무효 노출은 저장소가 넣지 않으므로 세지 않는다(#1512)
        @Test
        void 무효_노출은_새로_들어갔을_때만_사유별로_센다() {
            QueuedImpression unknown = invalid(1);
            QueuedImpression stored = invalid(2);
            QueuedImpression stolen = notOwner(3);
            QueuedImpression stolenToo = notOwner(4);
            when(impressions.insertAllIgnore(anyList())).thenReturn(
                    Set.of(unknown.log().getId(), stolen.log().getId(), stolenToo.log().getId(), valid(5, false).log().getId()));
            List.of(unknown, unknown, stored, stolen, stolenToo, valid(5, false)).forEach(buffer::offer);

            buffer.flush();

            assertThat(invalidCount(InvalidReason.EXPIRED_OR_UNKNOWN)).isEqualTo(1);
            assertThat(invalidCount(InvalidReason.NOT_OWNER)).isEqualTo(2);
        }

        // 커밋 뒤 카운터(Valkey)가 실패해도 이미 저장된 무효 노출은 다시 세지 않으므로 그 전에 센다
        @Test
        void 커밋_뒤_카운터가_실패해도_무효_노출은_센다() {
            insertAll();
            doThrow(new IllegalStateException("Valkey 가 멈췄다")).when(counts).increment(any(), any());
            buffer.offer(valid(1, false));
            buffer.offer(invalid(2));

            try {
                buffer.flush();
            } catch (RuntimeException ignored) {
                // 커밋 뒤 예외는 이 테스트가 보는 것이 아니다
            }

            assertThat(invalidCount(InvalidReason.EXPIRED_OR_UNKNOWN)).isEqualTo(1);
        }

        @Test
        void 저장이_실패한_무효_노출은_세지_않는다() {
            when(impressions.insertAllIgnore(anyList())).thenThrow(new QueryTimeoutException("DB 가 멈췄다"));
            buffer.offer(invalid(1));

            buffer.flush();

            assertThat(invalidCount(InvalidReason.EXPIRED_OR_UNKNOWN)).isZero();
        }

        private double invalidCount(InvalidReason reason) {
            return meterRegistry.get(ImpressionWriteBuffer.INVALID_METRIC).tag("reason", reason.name()).counter().count();
        }

        private double soldOutCount() {
            return meterRegistry.get(ImpressionDispatchService.BILLING_METRIC)
                    .tag("status", ImpressionDispatchService.SOLD_OUT_STATUS).counter().count();
        }

        @Test
        void 저장이_실패하면_카운터를_올리지_않고_서버가_내려가며_쓰지_못한_행으로_센다() {
            when(impressions.insertAllIgnore(anyList())).thenThrow(new QueryTimeoutException("DB 가 멈췄다"));
            buffer.offer(valid(1, false));
            buffer.offer(valid(2, false));

            buffer.flush();

            verifyNoInteractions(counts);
            assertThat(meterRegistry.counter(ImpressionWriteBuffer.WRITE_FAILED_METRIC).count()).isEqualTo(1);
            assertThat(meterRegistry.counter(ImpressionWriteBuffer.LOST_METRIC).count()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("작업자")
    class Worker {

        @Test
        void 실패한_묶음을_같은_묶음으로_다시_쓴다() throws InterruptedException {
            QueuedImpression impression = valid(1, false);
            Set<ImpressionLogId> ids = Set.of(impression.log().getId());
            when(impressions.insertAllIgnore(anyList()))
                    .thenThrow(new QueryTimeoutException("DB 가 멈췄다"))
                    .thenReturn(ids);
            buffer.start();
            buffer.offer(impression);

            waitUntil(() -> meterRegistry.counter(ImpressionWriteBuffer.WRITE_FAILED_METRIC).count() == 1
                    && mockingDetailsCalls() == 2);

            verify(impressions, times(2)).insertAllIgnore(List.of(new Row(impression.log(), RECEIVED_AT)));
            verify(counts).increment(TODAY, 101L);
        }

        // 늘 실패하는 묶음이 작업자를 붙잡아 다른 노출까지 막지 않게 한다(REL-2-07)
        @Test
        void 상한까지_실패한_묶음은_버리고_세고_다음_묶음을_쓴다() throws InterruptedException {
            buffer.pause = millis -> {
            };
            QueuedImpression poison = valid(1, false);
            QueuedImpression next = valid(2, false);
            when(impressions.insertAllIgnore(anyList())).thenAnswer(invocation -> {
                List<Row> rows = invocation.getArgument(0);
                if (rows.getFirst().log() == poison.log()) {
                    throw new IllegalStateException("늘 실패하는 행");
                }
                return Set.of(next.log().getId());
            });
            buffer.offer(poison);
            buffer.start();

            waitUntil(() -> meterRegistry.counter(ImpressionWriteBuffer.LOST_METRIC).count() == 1);
            buffer.offer(next);
            waitUntil(() -> mockingDetailsCalls() == AdservingTuningDefaults.writeBuffer().maxAttempts() + 2);

            assertThat(meterRegistry.counter(ImpressionWriteBuffer.WRITE_FAILED_METRIC).count())
                    .isEqualTo(AdservingTuningDefaults.writeBuffer().maxAttempts() + 1);
            verify(counts).increment(TODAY, 101L);
        }

        @Test
        void 커밋_뒤_예상_밖_예외가_나도_작업자가_살아_다음_묶음을_쓴다() throws InterruptedException {
            insertAll();
            doThrow(new IllegalStateException("직렬화 실패")).doNothing().when(counts).increment(any(), any());
            buffer.start();
            buffer.offer(valid(1, false));
            waitUntil(() -> mockingDetailsCalls() == 1);

            buffer.offer(valid(2, false));

            waitUntil(() -> mockingDetailsCalls() == 2);
        }

        @Test
        void 커밋_뒤_예상_밖_예외의_로그에도_묶음의_traceId와_워커_이름이_붙는다() throws InterruptedException {
            Logger logger = (Logger) LoggerFactory.getLogger(ImpressionWriteBuffer.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                insertAll();
                doThrow(new IllegalStateException("직렬화 실패")).when(counts).increment(any(), any());
                buffer.start();
                buffer.offer(valid(1, false));

                waitUntil(() -> appender.list.stream()
                        .anyMatch(e -> e.getFormattedMessage().startsWith("event=ADSERVING_IMPRESSION_WORKER_FAILED")));

                ILoggingEvent failed = appender.list.stream()
                        .filter(e -> e.getFormattedMessage().startsWith("event=ADSERVING_IMPRESSION_WORKER_FAILED"))
                        .findFirst().orElseThrow();
                assertThat(failed.getMDCPropertyMap().get(LogContext.TRACE_ID)).isNotBlank();
                assertThat(failed.getMDCPropertyMap().get(LogContext.JOB)).isEqualTo("impression-writer");
            } finally {
                logger.detachAppender(appender);
            }
        }

        @Test
        void 내려갈_때_남은_것을_모두_쓴다() {
            insertAll();
            buffer.start();
            IntStream.range(0, 1_200).forEach(i -> buffer.offer(invalid(i)));

            buffer.stop();

            assertThat(meterRegistry.get(ImpressionWriteBuffer.QUEUE_METRIC).gauge().value()).isZero();
            assertThat(meterRegistry.counter(ImpressionWriteBuffer.LOST_METRIC).count()).isZero();
        }

        private long mockingDetailsCalls() {
            return mockingDetails(impressions).getInvocations().stream()
                    .filter(invocation -> invocation.getMethod().getName().equals("insertAllIgnore"))
                    .count();
        }

        private void waitUntil(BooleanSupplier condition) throws InterruptedException {
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(condition.getAsBoolean()).isTrue();
        }
    }

    @Nested
    @DisplayName("다시 쓰기 전에 쉬는 시간")
    class Backoff {

        @Test
        void 상한이_200ms_에서_두_배씩_늘고_5초에서_멈춘다() {
            assertThat(buffer.backoff(1, 0.999)).isLessThan(Duration.ofMillis(200));
            assertThat(buffer.backoff(2, 0.999)).isBetween(Duration.ofMillis(390), Duration.ofMillis(400));
            assertThat(buffer.backoff(6, 0.999)).isBetween(Duration.ofMillis(4_990), Duration.ofSeconds(5));
            assertThat(buffer.backoff(30, 0.999)).isLessThanOrEqualTo(Duration.ofSeconds(5));
        }

        @Test
        void 무작위_값이_0_이면_쉬지_않는다() {
            assertThat(buffer.backoff(3, 0)).isZero();
        }
    }

    // 콜백을 그 자리에서 돌리고 안에 있는 동안을 표시한다. 커밋은 통합 테스트가 본다
    private static final class RecordingTransactions extends TransactionTemplate {
        private int executed;
        private boolean inside;

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            executed++;
            inside = true;
            try {
                return action.doInTransaction(new SimpleTransactionStatus());
            } finally {
                inside = false;
            }
        }
    }

    /*
     * 멈추는 순서가 유실을 가른다. 웹 서버가 요청을 다 받은 뒤에 큐를 비워야 한다.
     * 단계를 올리면 웹 서버와 같거나 먼저 멈춰서, 배포마다 큐에 남은 것이 사라진다.
     * 0 이라는 값이 아니라 웹 서버보다 늦게 멈춘다는 관계를 본다.
     */
    @Test
    void 웹_서버보다_늦게_멈추도록_낮은_단계에_둔다() {
        assertThat(buffer.getPhase())
                .isLessThan(SmartLifecycle.DEFAULT_PHASE - 1024);
    }
}
