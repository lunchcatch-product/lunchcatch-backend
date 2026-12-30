package com.lunchcatch.owner.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lunchcatch.auth.opaque.TokenHasher;
import com.lunchcatch.owner.exception.OwnerFindEmailLimitedException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class OwnerFindEmailLimiterTest {
    private static final String NUMBER = "1234567890";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final OwnerFindEmailLimiter limiter = new OwnerFindEmailLimiter(redis);

    @Test
    void 상한_안이면_통과한다() {
        whenCounted().thenReturn(0L);

        assertThatCode(() -> limiter.acquire(NUMBER)).doesNotThrowAnyException();
    }

    @Test
    void 상한에_닿으면_남은_시간을_초로_올림해_거절한다() {
        whenCounted().thenReturn(119_001L);

        assertThatThrownBy(() -> limiter.acquire(NUMBER)).isInstanceOfSatisfying(OwnerFindEmailLimitedException.class,
                e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(120L));
    }

    @Test
    void Redis_장애로_세지_못하면_통과시킨다() {
        whenCounted().thenThrow(new RedisConnectionFailureException("down"));

        assertThatCode(() -> limiter.acquire(NUMBER)).doesNotThrowAnyException();
    }

    // 키에 사업자등록번호 원문이 들어가면 스텁이 맞지 않아 실패한다.
    private OngoingStubbing<Long> whenCounted() {
        return when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("owner:findEmailLimit:" + TokenHasher.sha256(NUMBER))), eq("5"), eq("900000")));
    }
}
