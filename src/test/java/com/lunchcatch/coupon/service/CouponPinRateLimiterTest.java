package com.lunchcatch.coupon.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.lunchcatch.coupon.exception.CouponErrorCode;
import com.lunchcatch.coupon.exception.CouponPinRateLimitedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

@ExtendWith(MockitoExtension.class)
class CouponPinRateLimiterTest {

    private static final Long MEMBER_ID = 17L;
    private static final Long COUPON_ID = 1001L;
    private static final String KEY = CouponPinRateLimiter.KEY_PREFIX + MEMBER_ID;

    @Mock StringRedisTemplate redisTemplate;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private CouponPinRateLimiter rateLimiter;

    @BeforeEach
    void setUp() {
        rateLimiter = new CouponPinRateLimiter(redisTemplate, meterRegistry);
    }

    @Test
    void 다섯번째까지는_통과한다() {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(KEY)), eq("300000"))).thenReturn(5L);

        assertThatCode(() -> rateLimiter.checkLimit(MEMBER_ID, COUPON_ID)).doesNotThrowAnyException();
        assertThat(bypassedCount()).isZero();
    }

    @Test
    void 여섯번째부터는_남은_시간을_초로_올림해_싣고_거절한다() {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(KEY)), eq("300000"))).thenReturn(6L);
        when(redisTemplate.getExpire(KEY, TimeUnit.MILLISECONDS)).thenReturn(119_001L);

        assertThatThrownBy(() -> rateLimiter.checkLimit(MEMBER_ID, COUPON_ID))
                .isInstanceOfSatisfying(CouponPinRateLimitedException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(CouponErrorCode.PIN_RATE_LIMITED);
                    assertThat(e.getRetryAfterSeconds()).isEqualTo(120L);
                });
    }

    @Test
    void 남은_시간이_없어도_최소_1초로_답한다() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(6L);
        when(redisTemplate.getExpire(KEY, TimeUnit.MILLISECONDS)).thenReturn(0L);

        assertThatThrownBy(() -> rateLimiter.checkLimit(MEMBER_ID, COUPON_ID))
                .isInstanceOfSatisfying(CouponPinRateLimitedException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(1L));
    }

    @Test
    void 남은_시간을_읽지_못하면_5분으로_답한다() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(6L);
        when(redisTemplate.getExpire(KEY, TimeUnit.MILLISECONDS)).thenThrow(new RedisConnectionFailureException("down"));

        assertThatThrownBy(() -> rateLimiter.checkLimit(MEMBER_ID, COUPON_ID))
                .isInstanceOfSatisfying(CouponPinRateLimitedException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(300L));
    }

    @Test
    void Redis가_멈추면_통과시키고_그_횟수를_센다() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString()))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThatCode(() -> rateLimiter.checkLimit(MEMBER_ID, COUPON_ID)).doesNotThrowAnyException();
        assertThat(bypassedCount()).isEqualTo(1);
    }

    private double bypassedCount() {
        return meterRegistry.get(CouponPinRateLimiter.METRIC).tag("result", "bypassed").counter().count();
    }
}
