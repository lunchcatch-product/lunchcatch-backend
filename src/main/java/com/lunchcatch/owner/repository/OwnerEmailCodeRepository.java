package com.lunchcatch.owner.repository;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

// 가입용 인증코드와 보낸 횟수를 Valkey 에 둔다. 이메일과 코드는 해시로만 받는다.
@Repository
@RequiredArgsConstructor
public class OwnerEmailCodeRepository {

    public static final long MISMATCHED = -1;
    public static final long NOT_FOUND = -2;

    private static final String CODE_KEY_PREFIX = "owner:emailCode:";
    private static final String SEND_COUNT_KEY_PREFIX = "owner:emailCodeSendCount:";
    private static final RedisScript<Long> SAVE = script("scripts/owner/email_code_save.lua");
    private static final RedisScript<Long> VERIFY = script("scripts/owner/email_code_verify.lua");
    private static final RedisScript<Long> DELETE = script("scripts/owner/email_code_delete.lua");
    private static final RedisScript<Long> REFUND = script("scripts/owner/email_code_send_refund.lua");
    private static final RedisScript<Long> COUNT = script("scripts/auth_rate_limit.lua");

    private final StringRedisTemplate redis;

    // 보낸 횟수를 하나 늘리고 이번을 포함한 횟수를 돌려준다. 창은 첫 요청부터 잰다.
    public long countSend(String key, Duration window) {
        return redis.execute(COUNT, List.of(SEND_COUNT_KEY_PREFIX + key), String.valueOf(window.toMillis()));
    }

    public void refundSend(String key) {
        redis.execute(REFUND, List.of(SEND_COUNT_KEY_PREFIX + key));
    }

    // 다시 보낼 수 있을 때까지 남은 초다. 그사이 창이 끝났으면 1 이다.
    public long sendWindowSeconds(String key) {
        return Math.max(redis.getExpire(SEND_COUNT_KEY_PREFIX + key, TimeUnit.SECONDS), 1);
    }

    public void save(String emailHash, String codeHash, Duration ttl) {
        redis.execute(SAVE, List.of(CODE_KEY_PREFIX + emailHash), codeHash, String.valueOf(ttl.toMillis()));
    }

    // 맞으면 남은 밀리초, 아니면 MISMATCHED 나 NOT_FOUND 다. maxFailures 번째로 틀리면 코드를 지운다.
    public long verify(String emailHash, String codeHash, int maxFailures, Duration verifiedTtl) {
        return redis.execute(VERIFY, List.of(CODE_KEY_PREFIX + emailHash), codeHash,
                String.valueOf(maxFailures), String.valueOf(verifiedTtl.toMillis()));
    }

    public void delete(String emailHash, String codeHash) {
        redis.execute(DELETE, List.of(CODE_KEY_PREFIX + emailHash), codeHash);
    }

    private static RedisScript<Long> script(String path) {
        return RedisScript.of(new ClassPathResource(path), Long.class);
    }
}
