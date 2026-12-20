package com.lunchcatch.adserving;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

class AdservingMigrationIntegrationTest extends AbstractAdservingIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    /*
     * PK 는 BIGINT AUTO_INCREMENT 대리 키이고 한 행의 기준은 UNIQUE 가 갖는다(V14 ~ V20, #156).
     * 업무 규칙이 바뀌면 UNIQUE 만 바꾸고 PK 와 엔티티의 식별자는 그대로 둔다.
     */
    @ParameterizedTest
    @CsvSource({
            "ad_candidate, ad_candidate_id",
            "feed_filter, feed_filter_id",
            "feed_filter_category, feed_filter_category_id",
            "feed_visit_daily, feed_visit_daily_id",
            "impression_log, impression_log_id",
            "serve_log, serve_log_id",
            "swipe_log, swipe_log_id"
    })
    void PK_는_BIGINT_AUTO_INCREMENT_대리_키_하나다(String table, String column) {
        assertThat(indexesOf(table)).containsEntry("PRIMARY", "unique " + column);
        assertThat(jdbc.queryForObject("""
                SELECT CONCAT(data_type, ' ', extra)
                  FROM information_schema.columns
                 WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column)).isEqualTo("bigint auto_increment");
    }

    // 읽는 쿼리가 없는 보조 인덱스를 지워 서빙 로그와 노출의 쓰기 비용을 줄였다(V10 ~ V12, #73)
    @Test
    void serve_log_인덱스는_PK와_카드_UNIQUE와_보관_기간_삭제용_날짜뿐이다() {
        assertThat(indexesOf("serve_log")).containsOnly(
                entry("PRIMARY", "unique serve_log_id"),
                entry("uk_serve_log_serve", "unique serve_id"),
                entry("idx_serve_date", "business_date"));
    }

    // 보조 인덱스가 PK 의 member_id 를 담지 않게 되어 유효 회원 조회가 인덱스만 읽도록 member_id 를 열로 더했다(V18)
    @Test
    void impression_log_인덱스는_PK와_노출_UNIQUE와_그날_집계와_릴레이용이다() {
        assertThat(indexesOf("impression_log")).containsOnly(
                entry("PRIMARY", "unique impression_log_id"),
                entry("uk_impression_log_serve_member", "unique serve_id,member_id"),
                entry("idx_imp_date_reason", "business_date,invalid_reason,member_id"),
                entry("idx_imp_dispatch", "dispatched_at,created_at"));
    }

    // 스와이프 회원 조회도 같은 까닭으로 idx_swipe_date 에 member_id 를 더했다(V20)
    @Test
    void swipe_log_인덱스는_PK와_스와이프_UNIQUE와_날짜_회원과_회원_날짜다() {
        assertThat(indexesOf("swipe_log")).containsOnly(
                entry("PRIMARY", "unique swipe_log_id"),
                entry("uk_swipe_log_serve_member", "unique serve_id,member_id"),
                entry("idx_swipe_date", "business_date,member_id"),
                entry("idx_swipe_member_date", "member_id,business_date"));
    }

    // 피드는 그날 후보를 서버 메모리에서 위치로 거르므로 DB 의 위치 인덱스를 쓰지 않는다(#1042)
    @Test
    void ad_candidate_인덱스는_PK와_영업일_캠페인_UNIQUE뿐이다() {
        assertThat(indexesOf("ad_candidate")).containsOnly(
                entry("PRIMARY", "unique ad_candidate_id"),
                entry("uk_ad_candidate_date_campaign", "unique business_date,campaign_id"));
    }

    // feed_filter_category 의 FK 는 PK 가 아니라 회원 UNIQUE 를 가리킨다(V15)
    @Test
    void 필터와_업종과_접속_위치의_한_행_기준은_UNIQUE_다() {
        assertThat(indexesOf("feed_filter")).containsEntry("uk_feed_filter_member", "unique member_id");
        assertThat(indexesOf("feed_filter_category"))
                .containsEntry("uk_feed_filter_category_member_category", "unique member_id,category_code");
        assertThat(indexesOf("feed_visit_daily"))
                .containsEntry("uk_feed_visit_daily_date_member", "unique business_date,member_id");
    }

    /*
     * 인덱스 이름과 그 열을 순서대로 쉼표로 이은 값이다.
     * 유일 인덱스는 앞에 unique 를 붙인다. 이름과 열이 같은 일반 인덱스로 바뀌어 한 행의 기준이 사라지면 잡는다.
     */
    private Map<String, String> indexesOf(String table) {
        Map<String, String> indexes = new LinkedHashMap<>();
        jdbc.query("""
                SELECT index_name, MAX(non_unique) AS non_unique,
                       GROUP_CONCAT(column_name ORDER BY seq_in_index) AS columns
                  FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = ?
                 GROUP BY index_name
                """, rs -> {
            String prefix = rs.getInt("non_unique") == 0 ? "unique " : "";
            indexes.put(rs.getString("index_name"), prefix + rs.getString("columns"));
        }, table);
        return indexes;
    }
}
