package com.lunchcatch.owner.service;

import com.lunchcatch.auth.RedisFailureClassifier;
import com.lunchcatch.auth.opaque.TokenHasher;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerLimitExceededException;
import java.time.Duration;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/*
 * 아이디 찾기를 사업자등록번호마다 15분에 5번으로 제한한다.
 * AuthRateLimitFilter 는 IP 마다 세므로 IP 를 바꿔 가며 한 번호에 이름을 넣어 보는 시도를 막지 못한다.
 * Redis 장애로 세지 못하면 로그인 제한과 같이 통과시킨다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OwnerFindEmailLimiter {

    static final String KEY_PREFIX = "owner:findEmailLimit:";
    static final int LIMIT = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private static final RedisScript<Long> SCRIPT =
            RedisScript.of(new ClassPathResource("scripts/login_attempt_limit.lua"), Long.class);

    private final StringRedisTemplate redisTemplate;

    // 한 번을 세고, 이미 상한에 닿았으면 OwnerLimitExceededException 을 던진다.
    public void acquire(String businessRegistrationNumber) {
        Long remainingMillis;
        try {
            remainingMillis = redisTemplate.execute(SCRIPT,
                    List.of(KEY_PREFIX + TokenHasher.sha256(businessRegistrationNumber)),
                    String.valueOf(LIMIT), String.valueOf(WINDOW.toMillis()));
        } catch (DataAccessException e) {
            log.warn("event=OWNER_FIND_EMAIL_LIMIT_CHECK_FAILED reason={} fallback=PASS_THROUGH",
                    RedisFailureClassifier.causeLabel(e), e);
            return;
        }
        if (remainingMillis != null && remainingMillis > 0) {
            throw new OwnerLimitExceededException(OwnerErrorCode.FIND_EMAIL_LIMITED, Math.ceilDiv(remainingMillis, 1000L));
        }
    }
}
