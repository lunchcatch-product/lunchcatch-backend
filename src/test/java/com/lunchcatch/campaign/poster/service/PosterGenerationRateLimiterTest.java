package com.lunchcatch.campaign.poster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.campaign.exception.PosterErrorCode;
import com.lunchcatch.campaign.exception.PosterGenerationRateLimitedException;
import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.global.config.ClockConfig;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

@ExtendWith(MockitoExtension.class)
class PosterGenerationRateLimiterTest {

    private static final Long OWNER_ID = 7L;
    private static final String MINUTE_KEY = "posterGenerationRateLimit:minute:7";
    private static final String DAY_KEY = "posterGenerationRateLimit:day:7:2026-12-12";
    // 자정 30초 전이라 하루 창은 남은 30초다.
    private static final Clock CLOCK = Clock.fixed(
            ZonedDateTime.of(2026, 12, 12, 23, 59, 30, 0, ClockConfig.ZONE).toInstant(), ClockConfig.ZONE);

    @Mock
    private StringRedisTemplate redisTemplate;

    private PosterGenerationRateLimiter rateLimiter;

    @BeforeEach
    void setUp() {
        PosterGenerationProperties properties = new PosterGenerationProperties(true, 3, 20, 1, "codex",
                Duration.ofSeconds(180), 1, 80f, Duration.ofMinutes(15), Duration.ofMinutes(1), Duration.ofDays(7), 100);
        rateLimiter = new PosterGenerationRateLimiter(redisTemplate, CLOCK, properties);
    }

    @Test
    @DisplayName("분당 3회와 하루 20회 안이면 거부하지 않고, 하루 창은 한국 시간 자정에 끝난다")
    void 한도_안이면_거부하지_않는다() {
        givenCount(MINUTE_KEY, "60000", 3L);
        givenCount(DAY_KEY, "30000", 20L);

        assertThatCode(() -> rateLimiter.checkLimit(OWNER_ID)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("분당 3회를 넘으면 분 창의 남은 초를 실어 POSTER-029 로 거부하고 하루 한도는 세지 않는다")
    void 분당_한도를_넘으면_거부한다() {
        givenCount(MINUTE_KEY, "60000", 4L);
        when(redisTemplate.getExpire(MINUTE_KEY, TimeUnit.SECONDS)).thenReturn(42L);

        assertThatThrownBy(() -> rateLimiter.checkLimit(OWNER_ID))
                .isInstanceOfSatisfying(PosterGenerationRateLimitedException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_GENERATION_RATE_LIMITED);
                    assertThat(e.getRetryAfterSeconds()).isEqualTo(42L);
                });
        verify(redisTemplate, never()).execute(any(RedisScript.class), eq(List.of(DAY_KEY)), anyString());
    }

    @Test
    @DisplayName("하루 20회를 넘으면 자정까지 남은 초를 실어 거부한다")
    void 하루_한도를_넘으면_거부한다() {
        givenCount(MINUTE_KEY, "60000", 1L);
        givenCount(DAY_KEY, "30000", 21L);
        when(redisTemplate.getExpire(DAY_KEY, TimeUnit.SECONDS)).thenReturn(30L);

        assertThatThrownBy(() -> rateLimiter.checkLimit(OWNER_ID))
                .isInstanceOfSatisfying(PosterGenerationRateLimitedException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(30L));
    }

    @Test
    @DisplayName("남은 수명을 읽지 못하면 Retry-After 를 1초로 둔다")
    void 남은_수명이_없으면_일초다() {
        givenCount(MINUTE_KEY, "60000", 4L);
        when(redisTemplate.getExpire(MINUTE_KEY, TimeUnit.SECONDS)).thenReturn(-1L);

        assertThatThrownBy(() -> rateLimiter.checkLimit(OWNER_ID))
                .isInstanceOfSatisfying(PosterGenerationRateLimitedException.class,
                        e -> assertThat(e.getRetryAfterSeconds()).isEqualTo(1L));
    }

    @Test
    @DisplayName("Valkey 가 멈추면 세지 못할 뿐이라 통과시킨다(장애_처리_설계_가이드.md 의 캐시 기본 처리)")
    void Valkey_장애면_통과시킨다() {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(MINUTE_KEY)), anyString()))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThatCode(() -> rateLimiter.checkLimit(OWNER_ID)).doesNotThrowAnyException();
    }

    @SuppressWarnings("unchecked")
    private void givenCount(String key, String windowMillis, long count) {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(key)), eq(windowMillis))).thenReturn(count);
    }
}
