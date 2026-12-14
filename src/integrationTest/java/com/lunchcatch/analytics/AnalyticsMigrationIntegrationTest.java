package com.lunchcatch.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class AnalyticsMigrationIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 10, 15);
    private static final LocalDateTime OCCURRED_AT = LocalDateTime.of(2026, 10, 15, 12, 0);

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void analytics_V1부터_V11까지_적용되고_새_테이블과_컬럼이_생긴다() {
        List<String> versions = jdbc.queryForList(
                "SELECT version FROM flyway_history_analytics WHERE success = 1 ORDER BY installed_rank",
                String.class);

        // V4 는 비어 있다. 퍼널이 V5 보다 늦게 병합되어 V6 으로 옮겼다
        assertThat(versions).endsWith("1", "2", "3", "5", "6", "7", "8", "9", "10", "11");
        assertThat(columnsOf("event_log"))
                .contains("issue_id", "coupon_event_id", "member_coupon_id");
        assertThat(columnsOf("daily_settlement_analytics")).contains("positive_adjust_amount");
        assertThat(columnsOf("campaign_daily_report")).contains("owner_id", "store_id", "pass_count");
        assertThat(existingTables()).contains(
                "daily_campaign_fraud_analytics",
                "daily_member_usage",
                "daily_funnel_analytics",
                "aggregation_pending_date");
    }

    // 일별 집계가 그날 리포트를 영업일만으로 읽고 지운다. 영업일이 앞인 인덱스가 없으면 쌓인 기간 전체를 읽는다(V11, #85)
    @Test
    void 캠페인_리포트는_영업일이_앞인_인덱스를_갖는다() {
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = 'campaign_daily_report'
                   AND index_name = 'idx_campaign_daily_report_business_date'
                 ORDER BY seq_in_index
                """, String.class);

        assertThat(columns).containsExactly("business_date");
    }

    // 서빙이 하루 종일이라 시간대는 0~23시다(V5, #497)
    @Test
    void 시간대_리포트는_0시부터_23시까지만_받는다() {
        long reportId = dailyReport();

        assertThatCode(() -> insertHourly(reportId, 0)).doesNotThrowAnyException();
        assertThatCode(() -> insertHourly(reportId, 23)).doesNotThrowAnyException();
        assertRejected(() -> insertHourly(reportId, 24));
    }

    // 정산이 그날 계획이 없는 노출을 NOT_BILLED_NO_PLAN 으로 남긴다(billing V8, analytics V5, #497)
    @Test
    void 미과금_사유는_계획_없음을_받는다() {
        long campaignId = Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);

        assertThatCode(() -> jdbc.update("""
                INSERT INTO daily_campaign_not_billed_analytics
                    (business_date, campaign_id, not_billed_reason, not_billed_count, created_at, updated_at)
                VALUES (?, ?, 'NOT_BILLED_NO_PLAN', 1, ?, ?)
                """, BUSINESS_DATE, campaignId, OCCURRED_AT, OCCURRED_AT)).doesNotThrowAnyException();
        long reportId = dailyReport();
        assertThatCode(() -> jdbc.update("""
                INSERT INTO campaign_daily_impression_reason_report
                    (campaign_daily_report_id, impression_type, reason_code, impression_count, created_at, updated_at)
                VALUES (?, 'UNBILLED', 'NOT_BILLED_NO_PLAN', 1, ?, ?)
                """, reportId, OCCURRED_AT, OCCURRED_AT)).doesNotThrowAnyException();
    }

    // 정산이 영업일 마감 뒤에 처리한 노출을 NOT_BILLED_CLOSED 로 남긴다(billing V10, analytics V8, #1014)
    @Test
    void 미과금_사유는_영업일_마감을_받는다() {
        long campaignId = Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);

        assertThatCode(() -> jdbc.update("""
                INSERT INTO daily_campaign_not_billed_analytics
                    (business_date, campaign_id, not_billed_reason, not_billed_count, created_at, updated_at)
                VALUES (?, ?, 'NOT_BILLED_CLOSED', 1, ?, ?)
                """, BUSINESS_DATE, campaignId, OCCURRED_AT, OCCURRED_AT)).doesNotThrowAnyException();
        long reportId = dailyReport();
        assertThatCode(() -> jdbc.update("""
                INSERT INTO campaign_daily_impression_reason_report
                    (campaign_daily_report_id, impression_type, reason_code, impression_count, created_at, updated_at)
                VALUES (?, 'UNBILLED', 'NOT_BILLED_CLOSED', 1, ?, ?)
                """, reportId, OCCURRED_AT, OCCURRED_AT)).doesNotThrowAnyException();
    }

    @Test
    void 기존_V1_이벤트와_캠페인_리포트를_보존하며_V2로_올라간다() throws SQLException {
        String database = "analytics_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                Statement statement = root.createStatement()) {
            statement.execute("CREATE DATABASE " + database
                    + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        String url = MYSQL.getJdbcUrl().replace("/" + MYSQL.getDatabaseName(), "/" + database);
        DataSource legacyDataSource = new DriverManagerDataSource(url, "root", MYSQL.getPassword());
        JdbcTemplate legacyJdbc = new JdbcTemplate(legacyDataSource);

        analyticsFlyway(legacyDataSource)
                .target(MigrationVersion.fromVersion("1"))
                .load()
                .migrate();
        legacyJdbc.update("""
                INSERT INTO event_log
                    (event_id, event_type, member_id, campaign_id, store_id, issue_id,
                     occurred_at, created_at, updated_at)
                VALUES
                    ('legacy-issue-open', 'issue_open', 1, 10, 20, 30, ?, ?, ?),
                    ('legacy-issue', 'issue', 1, 10, 20, 40, ?, ?, ?)
                """, OCCURRED_AT, OCCURRED_AT, OCCURRED_AT,
                OCCURRED_AT, OCCURRED_AT, OCCURRED_AT);
        legacyJdbc.update("""
                INSERT INTO campaign_daily_report
                    (campaign_id, business_date, created_at, updated_at)
                VALUES (10, ?, ?, ?)
                """, BUSINESS_DATE, OCCURRED_AT, OCCURRED_AT);

        analyticsFlyway(legacyDataSource).load().migrate();

        assertThat(columnsOf(legacyJdbc, "event_log"))
                .contains("issue_id", "coupon_event_id", "member_coupon_id");
        assertThat(legacyJdbc.queryForObject(
                "SELECT COUNT(*) FROM event_log WHERE issue_id IN (30, 40)", Long.class)).isEqualTo(2);
        assertThat(legacyJdbc.queryForObject(
                "SELECT member_id FROM event_log WHERE event_id = 'legacy-issue-open'", Long.class)).isEqualTo(1);
        assertThat(legacyJdbc.queryForObject(
                "SELECT owner_id FROM campaign_daily_report WHERE campaign_id = 10", Long.class)).isNull();
        assertThat(legacyJdbc.queryForObject(
                "SELECT store_id FROM campaign_daily_report WHERE campaign_id = 10", Long.class)).isNull();
    }

    // 점주 캠페인 퍼널이 리포트에서 패스를 읽어 지난 행을 event_log 의 pass 로 채운다(V9, #1499)
    @Test
    void V9_는_지난_리포트_행의_패스_수를_그날_event_log_의_pass_로_채운다() throws SQLException {
        DataSource legacyDataSource = newDatabase();
        JdbcTemplate legacyJdbc = new JdbcTemplate(legacyDataSource);
        analyticsFlyway(legacyDataSource)
                .target(MigrationVersion.fromVersion("8"))
                .load()
                .migrate();
        legacyJdbc.update("""
                INSERT INTO campaign_daily_report (campaign_id, business_date, created_at, updated_at)
                VALUES (10, ?, ?, ?), (11, ?, ?, ?)
                """, BUSINESS_DATE, OCCURRED_AT, OCCURRED_AT, BUSINESS_DATE, OCCURRED_AT, OCCURRED_AT);
        for (LocalDateTime occurredAt : List.of(BUSINESS_DATE.atStartOfDay(), OCCURRED_AT,
                BUSINESS_DATE.plusDays(1).atStartOfDay().minusNanos(1_000))) {
            insertSwipe(legacyJdbc, "pass", 10L, occurredAt);
        }
        insertSwipe(legacyJdbc, "pass", 10L, BUSINESS_DATE.plusDays(1).atStartOfDay());
        insertSwipe(legacyJdbc, "wish", 10L, OCCURRED_AT);

        analyticsFlyway(legacyDataSource).load().migrate();

        assertThat(legacyJdbc.queryForObject(
                "SELECT pass_count FROM campaign_daily_report WHERE campaign_id = 10", Long.class)).isEqualTo(3);
        assertThat(legacyJdbc.queryForObject(
                "SELECT pass_count FROM campaign_daily_report WHERE campaign_id = 11", Long.class)).isZero();
    }

    // 읽기가 쓰지 않는 인덱스를 지워 퍼널 이벤트 쓰기 비용을 줄인다(V10, #1501)
    @Test
    void V10_뒤의_event_log_인덱스는_PK와_멱등키와_발생_시각뿐이다() {
        List<String> indexes = jdbc.queryForList("""
                SELECT DISTINCT index_name
                  FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = 'event_log'
                """, String.class);

        assertThat(indexes).containsExactlyInAnyOrder("PRIMARY", "uk_event_log_event_id", "idx_event_log_occurred");
    }

    @Test
    void 이벤트_유형별_식별자_조합을_허용한다() {
        assertThatCode(() -> insertEvent("map_view", 1L, null, null, null, null, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> insertEvent("issue_open", null, 10L, 20L, null, 30L, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> insertEvent("issue_open", null, null, null, null, 30L, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> insertEvent("issue", 1L, 10L, 20L, null, 30L, 40L))
                .doesNotThrowAnyException();
        assertThatCode(() -> insertEvent("redeem", 1L, 10L, 20L, null, null, 40L))
                .doesNotThrowAnyException();
        assertThatCode(() -> insertEvent("expire", 1L, 10L, 20L, null, 30L, 40L))
                .doesNotThrowAnyException();
    }

    @Test
    void 이벤트_유형별_잘못된_식별자_조합을_거부한다() {
        assertRejected(() -> insertEvent("map_view", 1L, 10L, 20L, null, null, null));
        assertRejected(() -> insertEvent("poster_open", 1L, null, null, null, null, null));
        assertRejected(() -> insertEvent("issue_open", 1L, 10L, 20L, null, 30L, null));
        assertRejected(() -> insertEvent("issue", 1L, 10L, 20L, null, 30L, null));
        assertRejected(() -> insertEvent("redeem", 1L, 10L, 20L, null, null, null));
    }

    @Test
    void 점주와_세그먼트의_소진액은_음수를_허용한다() {
        assertThatCode(() -> jdbc.update("""
                INSERT INTO daily_owner_spend
                    (business_date, owner_id, spent_amount, created_at, updated_at)
                VALUES (?, 1, -100, ?, ?)
                """, BUSINESS_DATE, OCCURRED_AT, OCCURRED_AT)).doesNotThrowAnyException();
        assertThatCode(() -> jdbc.update("""
                INSERT INTO daily_segment_analytics
                    (business_date, category_code, region, spent_amount, created_at, updated_at)
                VALUES (?, 'KOREAN', '서울 강남구', -100, ?, ?)
                """, BUSINESS_DATE, OCCURRED_AT, OCCURRED_AT)).doesNotThrowAnyException();
    }

    @Test
    void 양수_조정액은_음수를_거부한다() {
        assertRejected(() -> jdbc.update("""
                INSERT INTO daily_settlement_analytics
                    (business_date, positive_adjust_amount, created_at, updated_at)
                VALUES (?, -1, ?, ?)
                """, BUSINESS_DATE, OCCURRED_AT, OCCURRED_AT));
    }

    private DataSource newDatabase() throws SQLException {
        String database = "analytics_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                Statement statement = root.createStatement()) {
            statement.execute("CREATE DATABASE " + database
                    + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        String url = MYSQL.getJdbcUrl().replace("/" + MYSQL.getDatabaseName(), "/" + database);
        return new DriverManagerDataSource(url, "root", MYSQL.getPassword());
    }

    private void insertSwipe(JdbcTemplate target, String eventType, long campaignId, LocalDateTime occurredAt) {
        target.update("""
                INSERT INTO event_log
                    (event_id, event_type, member_id, campaign_id, store_id, wish_id, occurred_at, created_at, updated_at)
                VALUES (?, ?, 1, ?, 20, ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), eventType, campaignId, "wish".equals(eventType) ? 1L : null,
                occurredAt, occurredAt, occurredAt);
    }

    private List<String> columnsOf(String table) {
        return columnsOf(jdbc, table);
    }

    private List<String> columnsOf(JdbcTemplate source, String table) {
        return source.queryForList("""
                SELECT column_name
                  FROM information_schema.columns
                 WHERE table_schema = DATABASE() AND table_name = ?
                """, String.class, table);
    }

    private FluentConfiguration analyticsFlyway(DataSource dataSource) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration/analytics")
                .table("flyway_history_analytics");
    }

    private List<String> existingTables() {
        return jdbc.queryForList("""
                SELECT table_name
                  FROM information_schema.tables
                 WHERE table_schema = DATABASE()
                """, String.class);
    }

    private void insertEvent(
            String eventType,
            Long memberId,
            Long campaignId,
            Long storeId,
            Long wishId,
            Long couponEventId,
            Long memberCouponId) {
        jdbc.update("""
                INSERT INTO event_log
                    (event_id, event_type, member_id, campaign_id, store_id, wish_id,
                     coupon_event_id, member_coupon_id, occurred_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), eventType, memberId, campaignId, storeId, wishId,
                couponEventId, memberCouponId, OCCURRED_AT, OCCURRED_AT, OCCURRED_AT);
    }

    // 다른 테스트와 겹치지 않게 캠페인 ID 를 무작위로 잡은 캠페인 일별 리포트 행이다
    private long dailyReport() {
        long campaignId = Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
        jdbc.update("""
                INSERT INTO campaign_daily_report (campaign_id, business_date, created_at, updated_at)
                VALUES (?, ?, ?, ?)
                """, campaignId, BUSINESS_DATE, OCCURRED_AT, OCCURRED_AT);
        return jdbc.queryForObject(
                "SELECT campaign_daily_report_id FROM campaign_daily_report WHERE campaign_id = ? AND business_date = ?",
                Long.class, campaignId, BUSINESS_DATE);
    }

    private void insertHourly(long reportId, int hour) {
        jdbc.update("""
                INSERT INTO campaign_hourly_report
                    (campaign_daily_report_id, report_hour, impression_count, created_at, updated_at)
                VALUES (?, ?, 1, ?, ?)
                """, reportId, hour, OCCURRED_AT, OCCURRED_AT);
    }

    private void assertRejected(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOf(DataAccessException.class);
    }
}
