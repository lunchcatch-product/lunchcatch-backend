package com.lunchcatch.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.coupon.contract.CouponIssuedEvent;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

/*
 * 퍼널 이벤트를 묶어 쓰는 길을 실제 MySQL 로 확인한다(#1429).
 * 여러 행 INSERT IGNORE 의 반환값이 넣은 행 수인지는 드라이버와 DB 설정에 달려 있어 단위 테스트로 볼 수 없다.
 */
class FunnelEventBatchIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final long MEMBER = 942_901L;
    private static final LocalDateTime OCCURRED_AT = LocalDateTime.of(2026, 10, 1, 12, 0);

    @Autowired
    private ApplicationEventPublisher publisher;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeterRegistry registry;

    // 기록은 별도 스레드에서 커밋되어 테스트 트랜잭션으로 되돌릴 수 없다
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM event_log WHERE member_id = ?", MEMBER);
    }

    @Test
    void 같은_이벤트가_두_번_와도_한_행만_남기고_중복으로_센다() throws Exception {
        double recordedBefore = count("recorded");
        double duplicateBefore = count("duplicate");
        long first = 942_911L;
        long second = 942_912L;

        publisher.publishEvent(issued(first));
        publisher.publishEvent(issued(first));
        publisher.publishEvent(issued(second));

        waitUntil(() -> count("recorded") - recordedBefore >= 2 && count("duplicate") - duplicateBefore >= 1);
        assertThat(count("recorded") - recordedBefore).isEqualTo(2);
        assertThat(count("duplicate") - duplicateBefore).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_log WHERE member_id = ?", Long.class, MEMBER))
                .isEqualTo(2);
    }

    private CouponIssuedEvent issued(long memberCouponId) {
        return new CouponIssuedEvent("coupon-issued:" + memberCouponId, OCCURRED_AT, MEMBER, 11L, 13L, 5L,
                memberCouponId);
    }

    private double count(String result) {
        return registry.counter("analytics_funnel_event_total", "result", result).count();
    }

    // 묶음 주기(기본 1초)가 지나야 쓰므로 상한 10초까지 기다린다
    private void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
    }
}
