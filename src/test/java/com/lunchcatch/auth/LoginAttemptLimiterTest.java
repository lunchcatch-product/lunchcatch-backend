package com.lunchcatch.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.auth.exception.LoginLockedException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class LoginAttemptLimiterTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final LoginAttemptLimiter limiter = new LoginAttemptLimiter(redis);

    @Test
    void 막히면_남은_시간을_초로_올려_알려준다() {
        scriptReturns(1_001L);
        assertThatThrownBy(() -> limiter.acquire(Role.OWNER, "owner@example.com"))
                .isInstanceOfSatisfying(LoginLockedException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(2L));
    }

    @Test
    void 저장소_장애면_통과시킨다() {
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString()))
                .thenThrow(new QueryTimeoutException("down"));
        when(redis.delete(anyString())).thenThrow(new QueryTimeoutException("down"));
        assertThatCode(() -> limiter.acquire(Role.OWNER, "owner@example.com")).doesNotThrowAnyException();
        assertThatCode(() -> limiter.clear(Role.OWNER, "owner@example.com")).doesNotThrowAnyException();
    }

    @Test
    void 아이디를_드러내지_않고_대소문자와_악센트가_달라도_함께_센다() {
        String key = keyOf("owner@example.com");
        assertThat(key).startsWith("loginAttempt:OWNER:").doesNotContain("owner@example.com");
        assertThat(keyOf("ÓWNER@example.com")).isEqualTo(key);
    }

    @Test
    void 보이지_않는_글자를_붙인_아이디는_다른_아이디다() {
        assertThat(LoginAttemptLimiter.isSameLoginId("admin01", "ADMIN01")).isTrue();
        assertThat(LoginAttemptLimiter.isSameLoginId("admin01", "admin01\u00AD")).isFalse();
    }

    private void scriptReturns(Long value) {
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString())).thenReturn(value);
    }

    @SuppressWarnings("unchecked")
    private String keyOf(String loginId) {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        new LoginAttemptLimiter(template).acquire(Role.OWNER, loginId);
        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(template).execute(any(RedisScript.class), keys.capture(), anyString(), anyString());
        return keys.getValue().getFirst();
    }
}
