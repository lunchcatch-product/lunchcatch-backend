package com.lunchcatch.billing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

class PaymentIndexMigrationIntegrationTest extends AbstractBillingIntegrationTest {

    @Autowired JdbcTemplate jdbc;

    // 필터 없는 관리자 결제 목록과 PG 대사가 결제 전체를 읽지 않게 한다(V19, #86)
    @Test
    void 결제에는_생성_시각이_앞인_인덱스가_있다() {
        List<String> columns = jdbc.queryForList("""
                SELECT column_name
                  FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = 'payment' AND index_name = 'idx_payment_created_at'
                 ORDER BY seq_in_index
                """, String.class);

        assertThat(columns).containsExactly("created_at");
    }
}
