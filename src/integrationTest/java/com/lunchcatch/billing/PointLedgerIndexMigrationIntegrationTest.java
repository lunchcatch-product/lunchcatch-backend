package com.lunchcatch.billing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

class PointLedgerIndexMigrationIntegrationTest extends AbstractBillingIntegrationTest {

    @Autowired JdbcTemplate jdbc;

    // 노출마다의 DEDUCT 를 원장에 쓰지 않아 노출 키가 막을 중복이 없다. 나머지 유니크 키는 결제, 환불, 예약, 조정의 중복을 막는다(V18, #87)
    @Test
    void V18_뒤의_원장_유니크_키에는_노출_키만_없다() {
        List<String> uniqueKeys = jdbc.queryForList("""
                SELECT DISTINCT index_name
                  FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = 'point_ledger' AND non_unique = 0
                """, String.class);

        assertThat(uniqueKeys).containsExactlyInAnyOrder(
                "PRIMARY",
                "uk_point_ledger_adjust_idem",
                "uk_point_ledger_day_reserve_dedup",
                "uk_point_ledger_payment_entry",
                "uk_point_ledger_recharge_reserve_dedup",
                "uk_point_ledger_refund_request_entry");
    }
}
