package com.lunchcatch.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.analytics.event.repository.EventLogRepository;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/*
 * 활성 회원의 event_log 쪽 원천을 실제 MySQL 로 확인한다(#1498, #33). 노출과 스와이프 행을 빼고 영업일 경계대로
 * 회원을 중복 없이 읽는 직접 쓴 SQL 을 한 번은 실제로 돌려 봐야 해서 둔다. 다른 테스트가 남긴 행이 같은 DB 에
 * 있을 수 있어 이 테스트의 회원만 단정한다.
 */
class EventLogActiveMemberIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final long CAMPAIGN = 974_100L;
    private static final long STORE = 974_200L;
    private static final long IMPRESSION_ONLY = 974_300L;
    private static final long OPENER = 974_301L;
    private static final long VIEWER = 974_302L;
    private static final long YESTERDAY_ONLY = 974_303L;
    private static final long TOMORROW_ONLY = 974_304L;
    private static final long SWIPE_ONLY = 974_305L;
    private static final LocalDate DAY = LocalDate.of(2026, 10, 16);

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EventLogRepository eventLog;

    @BeforeEach
    void cleanUp() {
        jdbc.update("DELETE FROM event_log WHERE member_id BETWEEN ? AND ?", IMPRESSION_ONLY, SWIPE_ONLY);
    }

    @Test
    void 노출과_스와이프가_아닌_이벤트를_남긴_회원을_영업일_경계대로_중복_없이_읽는다() {
        event("impression", IMPRESSION_ONLY, DAY.atTime(12, 0));
        event("poster_open", OPENER, DAY.atStartOfDay());
        event("poster_open", OPENER, DAY.atTime(23, 59, 59, 999_999_000));
        event("impression", OPENER, DAY.atTime(9, 0));
        event("map_view", VIEWER, DAY.atTime(10, 0));
        event("poster_open", YESTERDAY_ONLY, DAY.atStartOfDay().minusNanos(1_000));
        event("poster_open", TOMORROW_ONLY, DAY.plusDays(1).atStartOfDay());
        event("wish", SWIPE_ONLY, DAY.atTime(12, 0));
        event("pass", SWIPE_ONLY, DAY.atTime(12, 1));

        assertThat(eventLog.findMemberIdsExceptImpressionAndSwipe(DAY))
                .filteredOn(id -> id >= IMPRESSION_ONLY && id <= SWIPE_ONLY)
                .containsExactlyInAnyOrder(OPENER, VIEWER);
    }

    private void event(String type, long memberId, LocalDateTime occurredAt) {
        Timestamp at = Timestamp.valueOf(occurredAt);
        Long wishId = type.equals("wish") ? 1L : null;
        // 화면 조회 이벤트는 대상 캠페인과 가게가 없어야 한다(chk_event_log_target_ids)
        boolean screenView = type.equals("map_view");
        jdbc.update("""
                INSERT INTO event_log (event_id, event_type, member_id, campaign_id, store_id, wish_id,
                                       occurred_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), type, memberId, screenView ? null : CAMPAIGN,
                screenView ? null : STORE, wishId, at, at, at);
    }
}
