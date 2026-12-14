package com.lunchcatch.adserving;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

class AdservingMigrationIntegrationTest extends AbstractAdservingIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    // 읽는 쿼리가 없는 보조 인덱스를 지워 서빙 로그와 노출의 쓰기 비용을 줄인다(V10 ~ V12, 표마다 파일 하나, #73)
    @Test
    void V10_뒤의_serve_log_인덱스는_PK와_보관_기간_삭제용_날짜뿐이다() {
        assertThat(indexesOf("serve_log")).containsExactlyInAnyOrder("PRIMARY", "idx_serve_date");
    }

    @Test
    void V11_뒤의_impression_log_인덱스는_PK와_그날_집계와_릴레이용이다() {
        assertThat(indexesOf("impression_log"))
                .containsExactlyInAnyOrder("PRIMARY", "idx_imp_date_reason", "idx_imp_dispatch");
    }

    // 피드는 그날 후보를 서버 메모리에서 위치로 거르므로 DB 의 위치 인덱스를 쓰지 않는다(#1042)
    @Test
    void V12_뒤의_ad_candidate_인덱스는_PK뿐이다() {
        assertThat(indexesOf("ad_candidate")).containsExactly("PRIMARY");
    }

    private List<String> indexesOf(String table) {
        return jdbc.queryForList("""
                SELECT DISTINCT index_name
                  FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = ?
                """, String.class, table);
    }
}
