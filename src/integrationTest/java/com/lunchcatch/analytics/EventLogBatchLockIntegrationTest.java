package com.lunchcatch.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lunchcatch.analytics.event.EventRecord;
import com.lunchcatch.analytics.event.EventType;
import com.lunchcatch.analytics.event.entity.EventLogEntry;
import com.lunchcatch.analytics.event.repository.EventLogRepository;
import com.lunchcatch.analytics.event.service.EventLogWriter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;

/*
 * 퍼널 묶음 쓰기가 다른 트랜잭션의 락에 막혔을 때 어떻게 끝나는지 실제 MySQL 로 본다(#1467).
 * 부하 시험에서 묶음이 락 대기 시간 초과(1205)로 버려졌는데, JdbcTemplate 의 쿼리 시간 제한은 5초라 50초를 기다릴 수 없다.
 */
class EventLogBatchLockIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final long MEMBER = 946_701L;
    private static final LocalDateTime OCCURRED_AT = LocalDateTime.of(2026, 10, 1, 12, 0);

    @Autowired
    private EventLogRepository repository;
    @Autowired
    private EventLogWriter writer;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM event_log WHERE member_id = ?", MEMBER);
    }

    @Test
    void 커밋되지_않은_같은_event_id_에_막힌_묶음은_쿼리_시간_제한에서_끊기고_한_행도_남지_않는다() throws Exception {
        EventLogEntry held = entry(UUID.randomUUID());
        EventLogEntry other = entry(UUID.randomUUID());

        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            insert(holder, held);

            long start = System.nanoTime();
            assertThatThrownBy(() -> repository.insertIgnoringDuplicates(List.of(other, held)))
                    .isInstanceOf(QueryTimeoutException.class);
            Duration waited = Duration.ofNanos(System.nanoTime() - start);

            assertThat(waited).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(8));
            holder.rollback();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_log WHERE member_id = ?", Long.class, MEMBER))
                .isZero();
    }

    @Test
    void 다시_쓸_때는_이미_들어간_행을_빼고_넣어_중복을_만들지_않는다() {
        EventRecord written = record(UUID.randomUUID());
        EventRecord missing = record(UUID.randomUUID());
        writer.writeBatch(List.of(written));

        EventLogWriter.BatchResult result = writer.rewriteBatch(List.of(written, missing));

        assertThat(result).isEqualTo(new EventLogWriter.BatchResult(2, 0, 0));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_log WHERE member_id = ?", Long.class, MEMBER))
                .isEqualTo(2);
    }

    private EventRecord record(UUID id) {
        return new EventRecord(id, EventType.PASS, Instant.parse("2026-10-01T03:00:00Z"), MEMBER, 11L, 13L,
                id, null, null, null);
    }

    private EventLogEntry entry(UUID id) {
        LocalDateTime now = LocalDateTime.of(2026, 10, 1, 12, 0, 1);
        return new EventLogEntry(id, EventType.PASS, MEMBER, 11L, 13L, id, null, null, null,
                OCCURRED_AT, now, now);
    }

    private void insert(Connection connection, EventLogEntry entry) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO event_log (event_id, event_type, member_id, campaign_id, store_id, serve_id,
                                       occurred_at, created_at, updated_at)
                VALUES (?, 'pass', ?, 11, 13, UUID_TO_BIN(?), ?, ?, ?)
                """)) {
            statement.setString(1, entry.eventId().toString());
            statement.setLong(2, MEMBER);
            statement.setString(3, entry.serveId().toString());
            statement.setObject(4, entry.occurredAt());
            statement.setObject(5, entry.createdAt());
            statement.setObject(6, entry.updatedAt());
            statement.executeUpdate();
        }
    }
}
