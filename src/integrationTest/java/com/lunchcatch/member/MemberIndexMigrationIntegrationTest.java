package com.lunchcatch.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

class MemberIndexMigrationIntegrationTest extends AbstractMemberIntegrationTest {

    @Autowired JdbcTemplate jdbc;

    // 필터 없는 관리자 회원 목록이 회원 전체를 읽지 않게 한다(V6, #86)
    @Test
    void 회원에는_가입_시각이_앞인_인덱스가_있다() {
        List<String> columns = jdbc.queryForList("""
                SELECT column_name
                  FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = 'member' AND index_name = 'idx_member_created_at'
                 ORDER BY seq_in_index
                """, String.class);

        assertThat(columns).containsExactly("created_at");
    }
}
