package com.lunchcatch.analytics.event.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.analytics.config.FunnelEventBatchProperties;
import com.lunchcatch.analytics.event.EventRecord;
import com.lunchcatch.analytics.event.EventType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

@ExtendWith(MockitoExtension.class)
class FunnelEventRecorderTest {

    private static final Duration SHORT_FLUSH = Duration.ofMillis(20);

    @Mock
    private EventLogWriter writer;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong();
    private final List<Duration> slept = new ArrayList<>();

    private static EventRecord record() {
        return new EventRecord(UUID.randomUUID(), EventType.PASS, Instant.parse("2026-10-17T00:30:15Z"),
                7L, 11L, 13L, UUID.randomUUID(), null, null, null);
    }

    private double count(String result) {
        return registry.counter("analytics_funnel_event_total", "result", result).count();
    }

    // 스레드를 띄우지 않고 테스트가 processNext 로 한 묶음씩 돌린다. 쉬는 시간은 가짜 시계를 그만큼 민다
    private FunnelEventRecorder manual(int batchSize) {
        return new FunnelEventRecorder(writer, registry, batchSize, SHORT_FLUSH, FunnelEventRecorder.Timing.DEFAULT,
                duration -> {
                    slept.add(duration);
                    nanos.addAndGet(duration.toNanos());
                }, nanos::get, false);
    }

    @Test
    void 기록_전에도_결과_라벨마다_카운터가_0으로_있다() {
        manual(200);

        for (String result : List.of("recorded", "duplicate", "rejected", "failed")) {
            assertThat(registry.get("analytics_funnel_event_total").tag("result", result).counter().count())
                    .isZero();
        }
    }

    @Test
    void 모인_이벤트를_묶음_하나로_쓴다() throws Exception {
        when(writer.writeBatch(anyList())).thenReturn(new EventLogWriter.BatchResult(3, 0, 0));
        FunnelEventRecorder recorder = manual(200);
        List<EventRecord> records = List.of(record(), record(), record());
        records.forEach(recorder::record);

        recorder.processNext();

        verify(writer).writeBatch(records);
        assertThat(count("recorded")).isEqualTo(3);
    }

    @Test
    void 묶음_크기를_넘는_이벤트는_다음_묶음으로_넘긴다() throws Exception {
        when(writer.writeBatch(anyList())).thenReturn(new EventLogWriter.BatchResult(2, 0, 0),
                new EventLogWriter.BatchResult(1, 0, 0));
        FunnelEventRecorder recorder = manual(2);
        for (int i = 0; i < 3; i++) {
            recorder.record(record());
        }

        recorder.processNext();
        recorder.processNext();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EventRecord>> batches = ArgumentCaptor.forClass(List.class);
        verify(writer, times(2)).writeBatch(batches.capture());
        assertThat(batches.getAllValues()).extracting(List::size).containsExactly(2, 1);
    }

    @Test
    void 넣은_행과_중복과_틀린_이벤트를_결과대로_센다() throws Exception {
        when(writer.writeBatch(anyList())).thenReturn(new EventLogWriter.BatchResult(2, 1, 1));
        FunnelEventRecorder recorder = manual(200);
        for (int i = 0; i < 4; i++) {
            recorder.record(record());
        }

        recorder.processNext();

        assertThat(count("recorded")).isEqualTo(2);
        assertThat(count("duplicate")).isEqualTo(1);
        assertThat(count("failed")).isEqualTo(1);
    }

    @Test
    void 쓰기가_실패하면_1초와_2초를_쉬고_앞_시도에_들어간_행을_빼는_쓰기로_다시_쓴다() throws Exception {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("db down");
        when(writer.writeBatch(anyList())).thenThrow(failure);
        when(writer.rewriteBatch(anyList())).thenThrow(failure)
                .thenReturn(new EventLogWriter.BatchResult(1, 0, 0));
        FunnelEventRecorder recorder = manual(200);
        recorder.record(record());

        recorder.processNext();

        verify(writer, times(1)).writeBatch(anyList());
        verify(writer, times(2)).rewriteBatch(anyList());
        assertThat(slept).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
        assertThat(count("recorded")).isEqualTo(1);
        assertThat(count("failed")).isZero();
    }

    @Test
    void 세_번_모두_실패하면_예외를_던지지_않고_묶음의_건수만큼_failed로_센다() {
        when(writer.writeBatch(anyList())).thenThrow(new DataAccessResourceFailureException("db down"));
        when(writer.rewriteBatch(anyList())).thenThrow(new DataAccessResourceFailureException("db down"));
        FunnelEventRecorder recorder = manual(200);
        recorder.record(record());
        recorder.record(record());

        assertThatCode(recorder::processNext).doesNotThrowAnyException();

        verify(writer, times(1)).writeBatch(anyList());
        verify(writer, times(2)).rewriteBatch(anyList());
        assertThat(count("failed")).isEqualTo(2);
    }

    @Test
    void 첫_시도부터_10초가_지나면_다시_쓰지_않는다() throws Exception {
        when(writer.writeBatch(anyList())).thenAnswer(call -> {
            nanos.addAndGet(Duration.ofMillis(9_500).toNanos());
            throw new DataAccessResourceFailureException("query timeout");
        });
        FunnelEventRecorder recorder = manual(200);
        recorder.record(record());

        recorder.processNext();

        verify(writer, times(1)).writeBatch(anyList());
        assertThat(slept).isEmpty();
        assertThat(count("failed")).isEqualTo(1);
    }

    @Test
    void 대기열이_차면_넘치는_이벤트를_버리고_rejected로_센다() {
        FunnelEventRecorder recorder = manual(200);

        for (int i = 0; i < FunnelEventRecorder.QUEUE_CAPACITY + 1; i++) {
            recorder.record(record());
        }

        assertThat(count("rejected")).isEqualTo(1);
        verify(writer, never()).writeBatch(anyList());
    }

    @Test
    void 종료하면_모아_둔_이벤트를_모두_쓰고_그_뒤의_이벤트는_받지_않는다() {
        List<EventRecord> written = new CopyOnWriteArrayList<>();
        when(writer.writeBatch(anyList())).thenAnswer(call -> {
            List<EventRecord> batch = call.getArgument(0);
            written.addAll(batch);
            return new EventLogWriter.BatchResult(batch.size(), 0, 0);
        });
        FunnelEventRecorder recorder = new FunnelEventRecorder(writer, registry, 200, Duration.ofSeconds(1),
                FunnelEventRecorder.Timing.DEFAULT, duration -> { }, System::nanoTime, true);
        for (int i = 0; i < 5; i++) {
            recorder.record(record());
        }

        recorder.shutdown();
        recorder.record(record());

        assertThat(written).hasSize(5);
        assertThat(count("recorded")).isEqualTo(5);
        assertThat(count("rejected")).isEqualTo(1);
    }

    @Test
    void 설정의_묶음_크기대로_스레드가_묶어_쓴다() throws Exception {
        // 작업 스레드가 둘이라 어느 스레드가 몇 건을 꺼내는지는 그때그때 다르다([2, 2] 도 [2, 1, 1] 도 된다).
        // 그래서 순서와 상관없이 늘 참인 것만 본다. 모두 쓰고, 묶음마다 설정한 크기를 넘지 않는다(#1453).
        // 묶음을 정확히 어떻게 나누는지는 스레드 없이 돌리는 묶음_크기를_넘는_이벤트는_다음_묶음으로_넘긴다 가 본다
        CountDownLatch done = new CountDownLatch(4);
        List<Integer> sizes = new CopyOnWriteArrayList<>();
        when(writer.writeBatch(anyList())).thenAnswer(call -> {
            List<EventRecord> batch = call.getArgument(0);
            sizes.add(batch.size());
            batch.forEach(r -> done.countDown());
            return new EventLogWriter.BatchResult(batch.size(), 0, 0);
        });
        FunnelEventRecorder recorder = new FunnelEventRecorder(writer, registry,
                new FunnelEventBatchProperties(2, Duration.ofSeconds(1)));
        for (int i = 0; i < 4; i++) {
            recorder.record(record());
        }

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        recorder.shutdown();

        assertThat(sizes).allSatisfy(size -> assertThat(size).isBetween(1, 2));
        assertThat(sizes.stream().mapToInt(Integer::intValue).sum()).isEqualTo(4);
        assertThat(count("recorded")).isEqualTo(4);
    }

    @Test
    void 모으는_중에_멈추면_꺼내_둔_묶음을_failed로_센다() throws Exception {
        FunnelEventRecorder recorder = new FunnelEventRecorder(writer, registry, 200, Duration.ofSeconds(10),
                FunnelEventRecorder.Timing.DEFAULT, duration -> { }, System::nanoTime, false);
        recorder.record(record());
        CountDownLatch interrupted = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                recorder.processNext();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        });
        worker.start();
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < limit) {
            Thread.onSpinWait();
        }

        worker.interrupt();

        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(count("failed")).isEqualTo(1);
        verify(writer, never()).writeBatch(anyList());
    }

    @Test
    void 종료할_때_상한_안에_쓰지_못한_이벤트는_failed로_센다() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(writer.writeBatch(anyList())).thenAnswer(call -> {
            writing.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new EventLogWriter.BatchResult(1, 0, 0);
        });
        FunnelEventRecorder.Timing shortDrain = new FunnelEventRecorder.Timing(
                FunnelEventRecorder.Timing.DEFAULT.retryDelays(), FunnelEventRecorder.Timing.DEFAULT.retryDeadline(),
                Duration.ofMillis(100));
        FunnelEventRecorder recorder = new FunnelEventRecorder(writer, registry, 1, SHORT_FLUSH, shortDrain,
                duration -> { }, System::nanoTime, true);
        recorder.record(record());
        recorder.record(record());
        recorder.record(record());
        assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();

        recorder.shutdown();
        release.countDown();

        assertThat(count("failed")).isGreaterThanOrEqualTo(1);
    }

    /*
     * 퍼널 기록 스레드는 데몬이어야 한다. 아니면 이 스레드가 JVM 종료를 붙잡아, 배포 때 프로세스가
     * 내려가지 않는다. 이름을 붙이는 것은 스레드 덤프에서 이 스레드를 가려내려는 것이다.
     */
    @Test
    void 기록_스레드는_데몬이고_번호가_붙는다() {
        var factory = FunnelEventRecorder.daemonThreads();

        Thread first = factory.newThread(() -> { });
        Thread second = factory.newThread(() -> { });

        assertThat(first.isDaemon()).isTrue();
        assertThat(first.getName()).isEqualTo("funnel-event-1");
        assertThat(second.getName()).isEqualTo("funnel-event-2");
    }
}
