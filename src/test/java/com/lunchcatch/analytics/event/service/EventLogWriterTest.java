package com.lunchcatch.analytics.event.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.analytics.event.EventRecord;
import com.lunchcatch.analytics.event.EventType;
import com.lunchcatch.analytics.event.EventWriteResult;
import com.lunchcatch.analytics.event.entity.EventLogEntry;
import com.lunchcatch.analytics.event.repository.EventLogRepository;
import com.lunchcatch.analytics.exception.AnalyticsErrorCode;
import com.lunchcatch.analytics.exception.AnalyticsException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

@ExtendWith(MockitoExtension.class)
class EventLogWriterTest {

    private static final Instant RECEIVED_AT = Instant.parse("2026-10-01T02:00:00Z");
    private static final UUID EVENT_ID = UUID.fromString("0f8b0d6e-3a77-4ee5-9bd3-6af85b495830");

    @Mock
    private EventLogRepository repository;

    private EventLogWriter writer;

    @BeforeEach
    void setUp() {
        writer = new EventLogWriter(repository, Clock.fixed(RECEIVED_AT, ZoneOffset.UTC));
    }

    @Test
    void 미래_발생_시각을_수신_시각으로_보정하고_KST로_저장한다() {
        when(repository.insert(any())).thenReturn(true);
        EventRecord record = screenEvent(EventType.POSTER_OPEN, RECEIVED_AT.plusSeconds(1), 12L, 3L, null);

        EventWriteResult result = writer.write(List.of(record));

        assertThat(result).isEqualTo(new EventWriteResult(1, 0));
        ArgumentCaptor<EventLogEntry> entry = ArgumentCaptor.forClass(EventLogEntry.class);
        verify(repository).insert(entry.capture());
        assertThat(entry.getValue().occurredAt()).isEqualTo(LocalDateTime.of(2026, 10, 1, 11, 0));
        assertThat(entry.getValue().createdAt()).isEqualTo(LocalDateTime.of(2026, 10, 1, 11, 0));
        assertThat(entry.getValue().updatedAt()).isEqualTo(LocalDateTime.of(2026, 10, 1, 11, 0));
    }

    @Test
    void 같은_이벤트_식별자가_있으면_중복으로_센다() {
        when(repository.insert(any())).thenReturn(false);

        EventWriteResult result = writer.write(List.of(screenEvent(
                EventType.MAP_VIEW, RECEIVED_AT.minusSeconds(1), null, null, null)));

        assertThat(result).isEqualTo(new EventWriteResult(0, 1));
    }

    @Test
    void 목록의_모든_식별자_조합을_검증한_뒤에_저장한다() {
        EventRecord valid = screenEvent(EventType.MAP_VIEW, RECEIVED_AT, null, null, null);
        EventRecord invalid = screenEvent(EventType.POSTER_OPEN, RECEIVED_AT, 12L, null, null);

        assertInvalidRequest(() -> writer.write(List.of(valid, invalid)));
        verifyNoInteractions(repository);
    }

    @Test
    void 지도_조회에_대상_식별자가_있으면_거절한다() {
        EventRecord record = screenEvent(EventType.MAP_VIEW, RECEIVED_AT, 12L, 3L, null);

        assertInvalidRequest(() -> writer.write(List.of(record)));
        verifyNoInteractions(repository);
    }

    @Test
    void 찜_목록_조회에는_찜_식별자를_둘_수_있다() {
        when(repository.insert(any())).thenReturn(true);
        EventRecord record = screenEvent(EventType.WISHLIST_VIEW, RECEIVED_AT, null, null, 31L);

        EventWriteResult result = writer.write(List.of(record));

        assertThat(result).isEqualTo(new EventWriteResult(1, 0));
    }

    @Test
    void 쿠폰_발급_열기에는_회원과_대상_식별자가_없고_발급_회차가_필수다() {
        when(repository.insert(any())).thenReturn(true);
        EventRecord record = new EventRecord(
                EVENT_ID, EventType.ISSUE_OPEN, RECEIVED_AT, null, null, null,
                null, null, 41L, null);

        EventWriteResult result = writer.write(List.of(record));

        assertThat(result.accepted()).isEqualTo(1);
    }

    @Test
    void UNIQUE와_무관한_저장_실패는_전파한다() {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("db unavailable");
        when(repository.insert(any())).thenThrow(failure);

        assertThatThrownBy(() -> writer.write(List.of(
                screenEvent(EventType.MAP_VIEW, RECEIVED_AT, null, null, null))))
                .isSameAs(failure);
    }

    @Test
    void 묶음을_한_번에_넣고_넣지_못한_행을_중복으로_센다() {
        when(repository.insertIgnoringDuplicates(anyList())).thenReturn(2);
        List<EventRecord> batch = List.of(pass(), pass(), pass());

        EventLogWriter.BatchResult result = writer.writeBatch(batch);

        assertThat(result).isEqualTo(new EventLogWriter.BatchResult(2, 1, 0));
        verify(repository).insertIgnoringDuplicates(argThat(entries -> entries.size() == 3));
    }

    @Test
    void 묶음에_식별자_조합이_틀린_이벤트가_있으면_그것만_빼고_넣는다() {
        when(repository.insertIgnoringDuplicates(anyList())).thenReturn(2);
        EventRecord invalid = screenEvent(EventType.POSTER_OPEN, RECEIVED_AT, 12L, null, null);

        EventLogWriter.BatchResult result = writer.writeBatch(List.of(pass(), invalid, pass()));

        assertThat(result).isEqualTo(new EventLogWriter.BatchResult(2, 0, 1));
        verify(repository).insertIgnoringDuplicates(argThat(entries -> entries.size() == 2));
    }

    @Test
    void 묶음이_모두_틀리면_저장소를_부르지_않는다() {
        EventRecord invalid = screenEvent(EventType.POSTER_OPEN, RECEIVED_AT, 12L, null, null);

        EventLogWriter.BatchResult result = writer.writeBatch(List.of(invalid));

        assertThat(result).isEqualTo(new EventLogWriter.BatchResult(0, 0, 1));
        verifyNoInteractions(repository);
    }

    @Test
    void 묶음_저장이_실패하면_전파한다() {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("db unavailable");
        when(repository.insertIgnoringDuplicates(anyList())).thenThrow(failure);

        assertThatThrownBy(() -> writer.writeBatch(List.of(pass()))).isSameAs(failure);
    }

    @Test
    void 다시_쓸_때는_이미_있는_행을_빼고_넣고_이미_있던_행을_넣은_것으로_센다() {
        EventRecord written = pass();
        EventRecord missing = pass();
        when(repository.findExistingEventIds(anyList())).thenReturn(Set.of(written.eventId()));
        when(repository.insertIgnoringDuplicates(anyList())).thenReturn(1);

        EventLogWriter.BatchResult result = writer.rewriteBatch(List.of(written, missing));

        assertThat(result).isEqualTo(new EventLogWriter.BatchResult(2, 0, 0));
        verify(repository).insertIgnoringDuplicates(
                argThat(entries -> entries.size() == 1 && entries.get(0).eventId().equals(missing.eventId())));
    }

    @Test
    void 다시_쓸_때_모두_이미_있으면_넣지_않는다() {
        EventRecord written = pass();
        when(repository.findExistingEventIds(anyList())).thenReturn(Set.of(written.eventId()));

        EventLogWriter.BatchResult result = writer.rewriteBatch(List.of(written));

        assertThat(result).isEqualTo(new EventLogWriter.BatchResult(1, 0, 0));
        verify(repository, never()).insertIgnoringDuplicates(anyList());
    }

    @Test
    void 다시_쓸_묶음이_모두_틀리면_저장소를_부르지_않는다() {
        EventRecord invalid = screenEvent(EventType.POSTER_OPEN, RECEIVED_AT, 12L, null, null);

        EventLogWriter.BatchResult result = writer.rewriteBatch(List.of(invalid));

        assertThat(result).isEqualTo(new EventLogWriter.BatchResult(0, 0, 1));
        verifyNoInteractions(repository);
    }

    private EventRecord pass() {
        return new EventRecord(UUID.randomUUID(), EventType.PASS, RECEIVED_AT, 7L, 11L, 13L,
                UUID.randomUUID(), null, null, null);
    }

    private EventRecord screenEvent(
            EventType type,
            Instant occurredAt,
            Long campaignId,
            Long storeId,
            Long wishId
    ) {
        return new EventRecord(
                EVENT_ID, type, occurredAt, 7L, campaignId, storeId,
                null, wishId, null, null);
    }

    private void assertInvalidRequest(Runnable invocation) {
        assertThatThrownBy(invocation::run)
                .isInstanceOfSatisfying(AnalyticsException.class,
                        exception -> assertThat(exception.getErrorCode())
                                .isEqualTo(AnalyticsErrorCode.INVALID_EVENT_REQUEST));
    }
}
