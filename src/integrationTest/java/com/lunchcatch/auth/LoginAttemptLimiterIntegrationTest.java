package com.lunchcatch.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lunchcatch.auth.exception.LoginLockedException;
import com.lunchcatch.auth.opaque.TokenHasher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

class LoginAttemptLimiterIntegrationTest extends AbstractAuthIntegrationTest {

    private static final String EMAIL = "limit@example.com";
    private static final String KEY = "loginAttempt:OWNER:" + TokenHasher.sha256(EMAIL);

    @Autowired private LoginAttemptLimiter limiter;
    @Autowired private StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
        redis.delete(KEY);
    }

    @Test
    void 다섯_번까지_허용하고_여섯_번째부터_막는다() {
        attempt(5);
        assertThatThrownBy(() -> attempt(1)).isInstanceOfSatisfying(LoginLockedException.class,
                e -> assertThat(e.getRetryAfterSeconds()).isBetween(890L, 900L));
    }

    @Test
    void 다섯_번째_시도에서_잠금_시간을_다시_재고_막힌_시도는_늘리지_않는다() {
        attempt(4);
        redis.expire(KEY, Duration.ofSeconds(30));
        attempt(1);
        assertThat(redis.getExpire(KEY, TimeUnit.SECONDS)).isGreaterThan(890L);

        redis.expire(KEY, Duration.ofSeconds(30));
        assertThatThrownBy(() -> attempt(1)).isInstanceOf(LoginLockedException.class);
        assertThat(redis.getExpire(KEY, TimeUnit.SECONDS)).isLessThanOrEqualTo(30L);
    }

    @Test
    void 비밀번호가_맞으면_횟수를_처음부터_센다() {
        attempt(4);
        limiter.clear(Role.OWNER, EMAIL);
        assertThatCode(() -> attempt(5)).doesNotThrowAnyException();
    }

    @Test
    void 동시에_시도해도_다섯_번만_통과한다() throws Exception {
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            calls.add(() -> {
                try {
                    attempt(1);
                    return true;
                } catch (LoginLockedException e) {
                    return false;
                }
            });
        }
        int passed = 0;
        try (var pool = Executors.newFixedThreadPool(10)) {
            for (Future<Boolean> result : pool.invokeAll(calls)) {
                passed += result.get() ? 1 : 0;
            }
        }
        assertThat(passed).isEqualTo(5);
    }

    private void attempt(int times) {
        for (int i = 0; i < times; i++) {
            limiter.acquire(Role.OWNER, EMAIL);
        }
    }
}
