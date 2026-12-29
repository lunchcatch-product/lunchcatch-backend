package com.lunchcatch.owner.repository;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class OwnerSessionTokenRepositoryTest {
    private static final List<String> SESSION_KEYS = List.of("ownerSessionActive:key", "ownerSessionVersion:key");
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final OwnerSessionTokenRepository repository = new OwnerSessionTokenRepository(redis);

    @Test
    void 폐기는_세션의_RT_키만_다루고_결과가_없으면_저장소_장애로_알린다() {
        when(redis.execute(any(RedisScript.class), eq(SESSION_KEYS),
                eq("0000000000000000002"), eq("hash"), eq("ownerSessionToken:"), eq("1000")))
                .thenReturn(1L).thenReturn(null);

        assertThatCode(() -> repository.revoke("key", "hash", 2L, Duration.ofSeconds(1))).doesNotThrowAnyException();
        assertThatThrownBy(() -> repository.revoke("key", "hash", 2L, Duration.ofSeconds(1)))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }
}
