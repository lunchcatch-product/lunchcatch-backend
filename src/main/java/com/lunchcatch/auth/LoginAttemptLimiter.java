package com.lunchcatch.auth;

import com.lunchcatch.auth.exception.LoginLockedException;
import com.lunchcatch.auth.opaque.TokenHasher;
import java.text.Normalizer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/*
 * 비밀번호 로그인의 시도 횟수를 계정마다 제한한다(qa-security-guideline.md 6장).
 *
 * AuthRateLimitFilter 는 IP 마다 세므로 IP 를 바꿔 가며 한 계정을 노리는 시도를 막지 못한다.
 *
 * 비밀번호를 비교하기 전에 먼저 센다. 틀린 뒤에 세면 동시에 보낸 요청이 모두 세기 전에 비교까지 간다.
 * 비밀번호가 맞으면 clear 로 지우므로 남는 횟수는 틀린 횟수와 같다.
 *
 * 캐시 장애 때는 세지 못하는 것뿐이라 통과시킨다. AuthRateLimitFilter 와 같다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LoginAttemptLimiter {

    static final String KEY_PREFIX = "loginAttempt:";
    static final int LIMIT = 5;
    static final Duration LOCK = Duration.ofMinutes(15);

    private static final RedisScript<Long> SCRIPT = loadScript();

    private final StringRedisTemplate redisTemplate;

    private static RedisScript<Long> loadScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/login_attempt_limit.lua"));
        script.setResultType(Long.class);
        return script;
    }

    /*
     * 시도 한 번을 세고, 이미 상한에 닿았으면 LoginLockedException 을 던진다.
     * 없는 계정도 똑같이 불러야 한다. 잠기는지가 다르면 계정이 있는지 알 수 있다.
     */
    public void acquire(Role role, String loginId) {
        Long remainingMillis;
        try {
            remainingMillis = redisTemplate.execute(SCRIPT, List.of(key(role, loginId)),
                    String.valueOf(LIMIT), String.valueOf(LOCK.toMillis()));
        } catch (DataAccessException e) {
            log.warn("event=AUTH_LOGIN_ATTEMPT_CHECK_FAILED role={} reason={} fallback=PASS_THROUGH",
                    role, RedisFailureClassifier.causeLabel(e), e);
            return;
        }
        if (remainingMillis != null && remainingMillis > 0) {
            throw new LoginLockedException(Math.ceilDiv(remainingMillis, 1000L));
        }
    }

    // 비밀번호가 맞은 계정의 횟수를 지운다.
    public void clear(Role role, String loginId) {
        try {
            redisTemplate.delete(key(role, loginId));
        } catch (DataAccessException e) {
            log.warn("event=AUTH_LOGIN_ATTEMPT_CLEAR_FAILED role={} reason={} fallback=KEEP_COUNT",
                    role, RedisFailureClassifier.causeLabel(e), e);
        }
    }

    /*
     * DB 가 찾은 계정의 아이디와 입력한 아이디를 같은 것으로 볼지 정한다. 다르면 없는 계정으로 다룬다.
     *
     * DB 의 정렬 규칙(utf8mb4_0900_ai_ci)은 대소문자와 악센트, 보이지 않는 글자까지 무시하고 계정을 찾는다.
     * 여기서 세는 기준과 다르므로 이 확인이 없으면 표기를 바꿔 횟수를 새로 받을 수 있다.
     */
    public static boolean isSameLoginId(String stored, String input) {
        return normalize(stored).equals(normalize(input));
    }

    // 있는 계정과 없는 계정을 같은 방식으로 센다. 해시로 바꿔 이메일이 캐시에 그대로 남지 않는다.
    private static String key(Role role, String loginId) {
        return KEY_PREFIX + role + ":" + TokenHasher.sha256(normalize(loginId));
    }

    private static String normalize(String loginId) {
        return Normalizer.normalize(loginId, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
    }
}
