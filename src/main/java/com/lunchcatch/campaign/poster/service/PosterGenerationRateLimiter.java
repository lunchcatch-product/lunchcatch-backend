package com.lunchcatch.campaign.poster.service;

import com.lunchcatch.auth.RedisFailureClassifier;
import com.lunchcatch.campaign.exception.PosterGenerationRateLimitedException;
import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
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
 * 점주 한 명의 포스터 생성 요청을 분당과 하루로 센다(#46). 생성 한 번마다 Codex 로 이미지 모델을 불러 비용이 든다.
 * CampaignActivationRateLimiter 와 같은 고정 창 카운터(auth_rate_limit.lua)를 쓰고, 하루 창은 Clock 의 시간대로 자정에 끝난다.
 * 분당 한도에 걸린 요청은 하루 한도를 세지 않는다. 한도를 넘으면 그 창의 남은 초를 Retry-After 로 돌려준다.
 * Valkey 가 멈추면 세지 못할 뿐 막지 않는다(장애_처리_설계_가이드.md 의 캐시 기본 처리). 캠페인당 하나라는 제한은 DB 가 지킨다.
 */
@Slf4j
@Component
public class PosterGenerationRateLimiter {

    private static final String MINUTE_KEY_PREFIX = "posterGenerationRateLimit:minute:";
    private static final String DAY_KEY_PREFIX = "posterGenerationRateLimit:day:";
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final long MIN_RETRY_AFTER_SECONDS = 1;
    private static final RedisScript<Long> RATE_LIMIT_SCRIPT = loadRateLimitScript();

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;
    private final int perMinute;
    private final int perDay;

    public PosterGenerationRateLimiter(StringRedisTemplate redisTemplate, Clock clock,
            PosterGenerationProperties properties) {
        this.redisTemplate = redisTemplate;
        this.clock = clock;
        this.perMinute = properties.rateLimitPerMinute();
        this.perDay = properties.rateLimitPerDay();
    }

    private static RedisScript<Long> loadRateLimitScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/auth_rate_limit.lua"));
        script.setResultType(Long.class);
        return script;
    }

    public void checkLimit(Long ownerId) {
        try {
            String minuteKey = MINUTE_KEY_PREFIX + ownerId;
            if (count(minuteKey, MINUTE) > perMinute) {
                throw new PosterGenerationRateLimitedException(retryAfterSeconds(minuteKey));
            }
            ZonedDateTime now = ZonedDateTime.now(clock);
            LocalDate today = now.toLocalDate();
            String dayKey = DAY_KEY_PREFIX + ownerId + ":" + today;
            Duration untilMidnight = Duration.between(now, today.plusDays(1).atStartOfDay(now.getZone()));
            if (count(dayKey, untilMidnight) > perDay) {
                throw new PosterGenerationRateLimitedException(retryAfterSeconds(dayKey));
            }
        } catch (DataAccessException e) {
            log.warn("event=POSTER_GENERATION_RATE_LIMIT_CHECK_FAILED ownerId={} reason={} fallback=PASS",
                    ownerId, RedisFailureClassifier.causeLabel(e), e);
        }
    }

    private long count(String key, Duration window) {
        Long count = redisTemplate.execute(RATE_LIMIT_SCRIPT, List.of(key), String.valueOf(window.toMillis()));
        return count == null ? 0 : count;
    }

    private long retryAfterSeconds(String key) {
        Long seconds = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        return seconds == null || seconds < MIN_RETRY_AFTER_SECONDS ? MIN_RETRY_AFTER_SECONDS : seconds;
    }
}
