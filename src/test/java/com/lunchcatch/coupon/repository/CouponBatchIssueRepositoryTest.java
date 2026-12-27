package com.lunchcatch.coupon.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lunchcatch.coupon.repository.CouponBatchIssueRepository.NewCoupon;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.support.KeyHolder;

class CouponBatchIssueRepositoryTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 21, 12, 0);

    @Test
    void 서로_다른_배열에_같은_코드가_있으면_같은_쿠폰_값이다() {
        NewCoupon first = new NewCoupon(1, 2, new byte[]{1, 2, 3}, NOW, NOW.plusHours(2), NOW);
        NewCoupon second = new NewCoupon(1, 2, new byte[]{1, 2, 3}, NOW, NOW.plusHours(2), NOW);

        assertThat(first).isEqualTo(second);
        assertThat(first.hashCode()).isEqualTo(second.hashCode());
        assertThat(new HashSet<>(List.of(first, second))).hasSize(1);
    }

    @Test
    void 코드의_내용이_다르면_다른_쿠폰_값이다() {
        NewCoupon first = new NewCoupon(1, 2, new byte[]{1, 2, 3}, NOW, NOW.plusHours(2), NOW);
        NewCoupon second = new NewCoupon(1, 2, new byte[]{1, 2, 4}, NOW, NOW.plusHours(2), NOW);

        assertThat(first).isNotEqualTo(second);
        assertThat(new HashSet<>(List.of(first, second))).hasSize(2);
    }

    @Test
    void 쿠폰_값의_문자열에_코드의_내용을_표시한다() {
        NewCoupon coupon = new NewCoupon(1, 2, new byte[]{1, 2, 3}, NOW, NOW.plusHours(2), NOW);

        assertThat(coupon).hasToString("NewCoupon[eventId=1, memberId=2, couponCode=[1, 2, 3], usableStartAt="
                + NOW + ", usableEndAt=" + NOW.plusHours(2) + ", issuedAt=" + NOW + "]");
    }

    // 쿼리 자체는 CouponIntegrationTest 가 실제 MySQL 로 본다. 여기서는 컬럼과 값의 짝과 돌려주는 ID 만 본다.
    @Test
    void 쿠폰마다_컬럼_수만큼_값을_넣고_생성된_ID를_순서대로_돌려준다() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        AtomicReference<String> sql = new AtomicReference<>();
        AtomicReference<List<Object[]>> rows = new AtomicReference<>();
        when(jdbc.update(anyString(), any(SqlParameterSource.class), any(KeyHolder.class))).thenAnswer(call -> {
            sql.set(call.getArgument(0));
            rows.set((List<Object[]>) call.getArgument(1, SqlParameterSource.class).getValue("rows"));
            call.getArgument(2, KeyHolder.class).getKeyList()
                    .addAll(List.of(Map.of("GENERATED_KEY", 101L), Map.of("GENERATED_KEY", 102L)));
            return 2;
        });
        byte[] code = {1, 2, 3};

        List<Long> ids = new CouponBatchIssueRepository(jdbc).insertCoupons(List.of(
                new NewCoupon(1, 2, code, NOW, NOW.plusHours(2), NOW),
                new NewCoupon(1, 3, code, NOW, NOW.plusHours(2), NOW)));

        assertThat(ids).containsExactly(101L, 102L);
        int columnCount = sql.get().substring(sql.get().indexOf('('), sql.get().indexOf(')')).split(",").length;
        assertThat(rows.get()).hasSize(2).allSatisfy(row -> assertThat(row).hasSize(columnCount));
        assertThat(rows.get().getFirst()).startsWith(1L, 2L, code, "ISSUED");
    }
}
