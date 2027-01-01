package com.lunchcatch.adserving.feed.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.lunchcatch.adserving.engine.SlotLabels;
import com.lunchcatch.adserving.feed.repository.FeedVisitRepository;
import com.lunchcatch.adserving.feed.repository.FeedVisitRepository.Visit;
import com.lunchcatch.adserving.feed.repository.ServeLogRepository;
import com.lunchcatch.adserving.feed.repository.ServeLogRepository.Row;
import com.lunchcatch.adserving.feed.repository.ServeRecord;
import com.lunchcatch.global.config.ClockConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

@DisplayName("서빙 로그 대기열")
class ServeLogBufferTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 1);
    private static final Instant NOW = Instant.parse("2026-10-01T01:15:30Z");

    private final ServeLogRepository serveLogRepository = mock(ServeLogRepository.class);
    private final FeedVisitRepository feedVisitRepository = mock(FeedVisitRepository.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final ServeLogBuffer buffer = new ServeLogBuffer(serveLogRepository, feedVisitRepository, meterRegistry,
            new com.lunchcatch.global.config.BacklogMetrics(meterRegistry, java.time.Clock.systemUTC()));
    private static final LocalDateTime REQUESTED_AT = NOW.atZone(ClockConfig.ZONE).toLocalDateTime();

    private static ServedFeed feedWithCards(long memberId, int cards) {
        List<ServeRecord> records = IntStream.rangeClosed(1, cards)
                .mapToObj(i -> new ServeRecord(UUID.randomUUID(), memberId, 100L + i, 55L, SlotLabels.RELEVANCE, i, NOW))
                .toList();
        List<ServedCard> served = records.stream().map(r -> new ServedCard(r, 0.5, 0.7)).toList();
        return new ServedFeed(TODAY, memberId, cards == 0 ? null : UUID.randomUUID(), 37.5, 127.0, served, "2", REQUESTED_AT);
    }

    @SuppressWarnings("unchecked")
    private List<Row> writtenRows() {
        ArgumentCaptor<List<Row>> captor = ArgumentCaptor.forClass(List.class);
        verify(serveLogRepository).insertAll(captor.capture());
        return captor.getValue();
    }

    @Test
    void 넣은_피드의_카드를_serve_log_로_피드마다_접속_위치를_feed_visit_daily_로_쓴다() {
        ServedFeed feed = feedWithCards(3001L, 2);
        buffer.offer(feed);

        assertThat(buffer.flushOnce()).isTrue();

        assertThat(writtenRows()).extracting(Row::record)
                .containsExactlyElementsOf(feed.cards().stream().map(ServedCard::record).toList());
        assertThat(writtenRows()).allSatisfy(r -> {
            assertThat(r.feedId()).isEqualTo(feed.feedId());
            assertThat(r.businessDate()).isEqualTo(TODAY);
            assertThat(r.progressRate()).isEqualTo(0.5);
            assertThat(r.relevanceScore()).isEqualTo(0.7);
            assertThat(r.engineVersion()).isEqualTo("2");
        });
        verify(feedVisitRepository).insertAll(List.of(new Visit(TODAY, 3001L, 37.5, 127.0, REQUESTED_AT)));
    }

    @Test
    void 카드가_없는_피드뿐이면_serve_log_는_쓰지_않고_접속_위치만_쓴다() {
        buffer.offer(feedWithCards(3001L, 0));

        buffer.flushOnce();

        verify(serveLogRepository, never()).insertAll(anyList());
        verify(feedVisitRepository).insertAll(anyList());
    }

    @Test
    void 비어_있으면_쓰지_않는다() {
        assertThat(buffer.flushOnce()).isFalse();

        verify(feedVisitRepository, never()).insertAll(anyList());
    }

    @Test
    void 한_번에_50건까지만_꺼내_쓴다() {
        IntStream.range(0, ServeLogBuffer.FEEDS_PER_BATCH + 1).forEach(i -> buffer.offer(feedWithCards(i, 1)));

        buffer.flushOnce();

        assertThat(writtenRows()).hasSize(ServeLogBuffer.FEEDS_PER_BATCH);
        assertThat(buffer.flushOnce()).isTrue();
        assertThat(buffer.flushOnce()).isFalse();
    }

    @Test
    void 대기열이_차면_버리고_그_피드의_카드_수만큼_센다() {
        IntStream.range(0, ServeLogBuffer.CAPACITY).forEach(i -> buffer.offer(feedWithCards(i, 0)));

        buffer.offer(feedWithCards(9999L, 10));
        buffer.offer(feedWithCards(9998L, 0));

        // 카드가 없는 피드도 접속 위치 1건을 잃어 1로 센다
        assertThat(meterRegistry.counter(ServeLogBuffer.DROPPED_METRIC).count()).isEqualTo(11);
    }

    @Test
    void 쓰기가_실패하면_그_묶음을_버리고_세며_다음_묶음은_쓴다() {
        doThrow(new DataAccessResourceFailureException("DB 멈춤")).doNothing()
                .when(serveLogRepository).insertAll(anyList());
        IntStream.range(0, ServeLogBuffer.FEEDS_PER_BATCH).forEach(i -> buffer.offer(feedWithCards(i, 2)));
        buffer.offer(feedWithCards(7777L, 3));

        buffer.flushOnce();
        buffer.flushOnce();

        assertThat(meterRegistry.counter(ServeLogBuffer.FAILED_METRIC).count()).isEqualTo(100);
        verify(serveLogRepository, times(2)).insertAll(anyList());
    }

    @Test
    void 멈출_때_남은_것을_모두_쓴다() {
        buffer.offer(feedWithCards(1L, 1));
        buffer.offer(feedWithCards(2L, 1));

        buffer.stop();

        assertThat(writtenRows()).hasSize(2);
        assertThat(buffer.isRunning()).isFalse();
    }

    @Test
    void 접속_위치_쓰기만_실패하면_서빙_로그는_실패로_세지_않고_접속_위치만_센다() {
        doThrow(new DataAccessResourceFailureException("DB 멈춤")).when(feedVisitRepository).insertAll(anyList());
        buffer.offer(feedWithCards(1L, 3));
        buffer.offer(feedWithCards(2L, 0));

        buffer.flushOnce();

        assertThat(meterRegistry.counter(ServeLogBuffer.FAILED_METRIC).count()).isZero();
        assertThat(meterRegistry.counter(ServeLogBuffer.VISIT_FAILED_METRIC).count()).isEqualTo(2);
    }

    @Test
    void 서빙_로그_쓰기가_실패해도_접속_위치는_쓴다() {
        doThrow(new DataAccessResourceFailureException("DB 멈춤")).when(serveLogRepository).insertAll(anyList());
        buffer.offer(feedWithCards(1L, 3));

        buffer.flushOnce();

        verify(feedVisitRepository).insertAll(anyList());
        assertThat(meterRegistry.counter(ServeLogBuffer.FAILED_METRIC).count()).isEqualTo(3);
    }

    /*
     * 쓰는 중인 묶음을 끊지 않는다. 커넥션을 기다리던 묶음이 interrupt 로 실패하면 대기열에서 이미 빠져 마지막 비우기에도 없다.
     * 그러면 종료 때 남은 것을 모두 쓴다는 약속이 깨진다(#783).
     */
    @Test
    void 멈출_때_쓰는_중인_묶음을_끊지_않는다() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        doAnswer(invocation -> {
            writing.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
            return null;
        }).when(serveLogRepository).insertAll(anyList());
        buffer.start();
        buffer.offer(feedWithCards(3001L, 1));
        assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<?> stopping = pool.submit(() -> buffer.stop());
            Thread.sleep(100);
            release.countDown();
            stopping.get(10, TimeUnit.SECONDS);
        }

        assertThat(interrupted).isFalse();
        assertThat(meterRegistry.counter(ServeLogBuffer.FAILED_METRIC).count()).isZero();
    }

    // 웹 서버가 요청을 다 받은 뒤에 대기열을 비우도록 웹 서버보다 늦게 멈춘다
    @Test
    void 웹_서버보다_늦게_멈추도록_낮은_단계에_둔다() {
        assertThat(buffer.getPhase()).isLessThan(org.springframework.context.SmartLifecycle.DEFAULT_PHASE - 1024);
    }

    @Test
    void 적체_지표는_대기열이_비면_0_초이고_넣은_뒤에는_맨_앞_피드가_기다린_시간이다() {
        io.micrometer.core.instrument.Gauge age = meterRegistry.find("async.worker.oldest.age")
                .tag("worker", ServeLogBuffer.BACKLOG_NAME).gauge();
        assertThat(age.value()).isZero();

        buffer.offer(feedWithCards(1L, 1));

        assertThat(age.value()).isPositive();
    }
}
