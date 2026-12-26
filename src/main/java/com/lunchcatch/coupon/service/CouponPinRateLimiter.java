package com.lunchcatch.coupon.service;

import com.lunchcatch.auth.RedisFailureClassifier;
import com.lunchcatch.coupon.exception.CouponErrorCode;
import com.lunchcatch.coupon.exception.CouponPinRateLimitedException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/*
 * 회원 1명의 핀 사용 요청을 5분에 5번으로 제한한다.
 * 핀은 1만 가지뿐이라 제한이 없으면 프로그램으로 모두 넣어 볼 수 있다.
 * 다른 상한과 같은 고정 창 카운터(auth_rate_limit.lua)를 쓴다.
 * Redis 장애로 세지 못하면 쿠폰 사용을 막지 않고 통과시키며 그 횟수를 지표로 센다.
 */
@Slf4j
@Component
public class CouponPinRateLimiter {

    static final String METRIC = "coupon.pin.rate.limit";
    static final String KEY_PREFIX = "coupon:pinRateLimit:";
    static final int LIMIT = 5;
    static final Duration WINDOW = Duration.ofMinutes(5);

    private static final RedisScript<Long> RATE_LIMIT_SCRIPT = loadRateLimitScript();

    private final StringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;

    public CouponPinRateLimiter(StringRedisTemplate redisTemplate, MeterRegistry meterRegistry) {
        this.redisTemplate = redisTemplate;
        this.meterRegistry = meterRegistry;
        // 처음 통과시키기 전에도 지표가 0으로 있어야 increase() 가 첫 증가를 센다.
        meterRegistry.counter(METRIC, "result", "bypassed");
    }

    private static RedisScript<Long> loadRateLimitScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/auth_rate_limit.lua"));
        script.setResultType(Long.class);
        return script;
    }

    // 상한을 넘으면 CouponPinRateLimitedException 을 던지고 넘지 않았거나 세지 못했으면 그대로 돌아간다.
    public void checkLimit(Long memberId, Long memberCouponId) {
        String key = KEY_PREFIX + memberId;
        Long count;
        try {
            count = redisTemplate.execute(RATE_LIMIT_SCRIPT, List.of(key), String.valueOf(WINDOW.toMillis()));
        } catch (DataAccessException e) {
            log.warn("event=COUPON_PIN_RATE_LIMIT_CHECK_FAILED memberId={} reason={} fallback=PASS",
                    memberId, RedisFailureClassifier.causeLabel(e), e);
            meterRegistry.counter(METRIC, "result", "bypassed").increment();
            return;
        }
        if (count != null && count > LIMIT) {
            log.info("event=COUPON_USAGE_FAILED memberId={} memberCouponId={} errorCode={}",
                    memberId, memberCouponId, CouponErrorCode.PIN_RATE_LIMITED.getCode());
            throw new CouponPinRateLimitedException(retryAfterSeconds(key, memberId));
        }
    }

    /*
     * 카운터의 남은 수명을 돌려주며 읽지 못하면 창 길이로 답한다.
     * 초로 올림해야 알려 준 시각에 다시 온 요청이 아직 남은 창에 걸리지 않는다.
     */
    private long retryAfterSeconds(String key, Long memberId) {
        try {
            Long remainingMillis = redisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
            return remainingMillis == null ? WINDOW.toSeconds() : Math.max(Math.ceilDiv(remainingMillis, 1000L), 1);
        } catch (DataAccessException e) {
            log.warn("event=COUPON_PIN_RATE_LIMIT_TTL_FAILED memberId={} reason={} fallback=WINDOW_LENGTH",
                    memberId, RedisFailureClassifier.causeLabel(e), e);
            return WINDOW.toSeconds();
        }
    }
}
