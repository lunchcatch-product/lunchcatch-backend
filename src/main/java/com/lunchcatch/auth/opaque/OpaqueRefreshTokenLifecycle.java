package com.lunchcatch.auth.opaque;

import com.lunchcatch.auth.RedisFailureClassifier;
import com.lunchcatch.auth.Role;
import com.lunchcatch.auth.StoreFailures;
import com.lunchcatch.auth.exception.AuthErrorCode;
import com.lunchcatch.auth.exception.AuthException;
import com.lunchcatch.auth.jwt.AccessTokenValidAfterRepository;
import com.lunchcatch.global.logging.FailureLogDetails;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

/** 역할별 DB 백업 포트와 Redis를 조합해 opaque Refresh Token의 발급·회전·폐기를 일관되게 처리한다. */
@Slf4j
@Service
public class OpaqueRefreshTokenLifecycle {

    private final RefreshTokenRepository refreshTokenRepository;
    private final AccessTokenValidAfterRepository accessTokenValidAfterRepository;
    private final Map<Role, RefreshTokenBackupStore> backupStores;

    public OpaqueRefreshTokenLifecycle(
            RefreshTokenRepository refreshTokenRepository,
            AccessTokenValidAfterRepository accessTokenValidAfterRepository,
            List<RefreshTokenBackupStore> backupStores) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.accessTokenValidAfterRepository = accessTokenValidAfterRepository;
        Map<Role, RefreshTokenBackupStore> stores = new EnumMap<>(Role.class);
        backupStores.forEach(store -> {
            RefreshTokenBackupStore previous = stores.put(store.role(), store);
            if (previous != null) {
                throw new IllegalStateException("같은 역할의 갱신 토큰 백업 저장소가 중복 등록되었습니다.");
            }
        });
        this.backupStores = Map.copyOf(stores);
    }

    public void issue(Long subjectId, Role role, String refreshToken, Duration ttl, LocalDateTime now) {
        RefreshTokenBackupStore store = store(role);
        String hash = TokenHasher.sha256(refreshToken);
        try {
            if (!store.save(subjectId, hash, now.plus(ttl), now)) {
                throw unavailable();
            }
            try {
                refreshTokenRepository.save(refreshToken, subjectId, role, true, ttl);
            } catch (DataAccessException e) {
                log.warn("event=REFRESH_CACHE_SAVE_FAILED role={} subjectId={}", role, subjectId, e);
            }
        } catch (DataAccessException | TransactionException e) {
            throw StoreFailures.toResponse(e);
        }
    }

    public ReissueResult reissue(
            String oldRefreshToken,
            String newRefreshToken,
            Role role,
            Duration refreshTokenTtl,
            Duration accessTokenTtl,
            LocalDateTime now) {
        RefreshTokenRepository.RotateOutcome outcome;
        try {
            outcome = refreshTokenRepository.compareAndRotate(oldRefreshToken, newRefreshToken, refreshTokenTtl);
        } catch (DataAccessException redisFailure) {
            return reissueFromDatabase(
                    oldRefreshToken, newRefreshToken, role, refreshTokenTtl, now, redisFailure);
        }
        if (outcome.isReuseDetected()) {
            log.warn("event=REFRESH_TOKEN_REUSE_SUSPECTED role={} subjectId={}", outcome.data().role(), outcome.data().id());
            revoke(outcome.data().role(), outcome.data().id(), now, accessTokenTtl);
            throw new AuthException(AuthErrorCode.REFRESH_TOKEN_REUSED);
        }
        if (!outcome.isSuccess()) {
            throw new AuthException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }
        String oldHash = TokenHasher.sha256(oldRefreshToken);
        String newHash = TokenHasher.sha256(newRefreshToken);
        if (outcome.data().role() != role) {
            rollbackRotationOrThrow(
                    oldHash, newHash, outcome.data().role(), outcome.data().id());
            throw new AuthException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }
        boolean rotated;
        try {
            rotated = store(role).rotateIfMatches(
                    outcome.data().id(), oldHash, newHash, now.plus(refreshTokenTtl), now);
        } catch (DataAccessException | TransactionException dbFailure) {
            /*
             * 별도 트랜잭션이 커넥션을 얻지 못하면 TransactionException 으로 온다. 그 경우도 보상한다(#1320).
             * 보상은 실패의 종류와 상관없이 하고, 던지는 응답만 StoreFailures 가 회전의 실패로 가른다.
             * 확인은 이 catch 밖에서 한 번만 한다. 확인이 던진 예외가 이 catch 에 다시 걸려 두 번 확인하지 않게 한다.
             */
            if (!confirmOrRollbackDatabaseRotation(
                    outcome.data().id(), role, oldHash, newHash, dbFailure)) {
                throw StoreFailures.toResponse(dbFailure);
            }
            rotated = true;
        }
        if (!rotated && !confirmOrRollbackDatabaseRotation(outcome.data().id(), role, oldHash, newHash, null)) {
            throw unavailable();
        }
        /*
         * 회원 DB 백업이 확정되기 전의 중복 요청은 처리 중으로 거부한다.
         * 확정 표시만 실패하면 DB의 새 토큰을 유지하고 성공시킨다. 재사용으로 오인해 세션을 폐기하는 것보다 안전하다.
         */
        try {
            refreshTokenRepository.completeRotation(oldHash, newHash);
        } catch (DataAccessException completionFailure) {
            log.warn("event=REFRESH_ROTATION_COMPLETION_FAILED role={} subjectId={}", role, outcome.data().id(), completionFailure);
        }
        return new ReissueResult(outcome.data().id(), newRefreshToken);
    }

    /*
     * Redis 로 회전하지 못할 때의 재발급이다. 관계형 DB 의 해시를 기준으로 판정한다.
     *
     * 캐시가 정상적으로 만료, 폐기, 재사용을 판정한 토큰은 여기로 오지 않는다. DB 에 같은 해시가
     * 남아 있고 만료 전이며 로그인 가능한 상태일 때만 회전시킨다. 회전은 이전 해시가 일치할 때만
     * 갱신하는 CAS 라서 같은 토큰으로 동시에 와도 하나만 성공한다.
     *
     * 이 경로는 재사용을 탐지하지 못한다. 폐기된 토큰의 흔적이 캐시에만 있기 때문이다.
     * 회전한 뒤에는 캐시가 살아 있으면 새 토큰을 채워 넣고 이전 토큰을 지운다. 실패해도 DB 가
     * 기준이므로 로그만 남긴다.
     */
    private ReissueResult reissueFromDatabase(
            String oldRefreshToken,
            String newRefreshToken,
            Role role,
            Duration refreshTokenTtl,
            LocalDateTime now,
            DataAccessException redisFailure) {
        log.warn("event=REFRESH_REISSUE_DB_FALLBACK role={} reason={}",
                role, RedisFailureClassifier.causeLabel(redisFailure), redisFailure);
        RefreshTokenBackupStore store = store(role);
        String oldHash = TokenHasher.sha256(oldRefreshToken);
        String newHash = TokenHasher.sha256(newRefreshToken);
        RefreshTokenBackup backup;
        try {
            backup = store.findValidByHash(oldHash, now)
                    .orElseThrow(() -> new AuthException(AuthErrorCode.REFRESH_TOKEN_INVALID));
        } catch (DataAccessException | TransactionException dbFailure) {
            throw StoreFailures.toResponse(dbFailure);
        }
        if (backup.role() != role) {
            throw new AuthException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }
        boolean rotated;
        try {
            rotated = store.rotateIfMatches(
                    backup.subjectId(), oldHash, newHash, now.plus(refreshTokenTtl), now);
        } catch (DataAccessException | TransactionException dbFailure) {
            confirmFallbackRotation(store, backup.subjectId(), newHash, dbFailure);
            rotated = true;
        }
        if (!rotated) {
            throw new AuthException(AuthErrorCode.REFRESH_TOKEN_INVALID);
        }
        syncCacheAfterFallback(backup.subjectId(), role, oldHash, newRefreshToken, refreshTokenTtl);
        return new ReissueResult(backup.subjectId(), newRefreshToken);
    }

    /* DB 회전이 예외로 끝났어도 새 해시가 이미 반영됐으면 성공이다. 아니면 회전의 실패를 StoreFailures 가 가른 응답으로 끝난다. */
    private void confirmFallbackRotation(
            RefreshTokenBackupStore store, Long subjectId, String newHash, RuntimeException dbFailure) {
        try {
            if (store.findCurrentHash(subjectId).filter(newHash::equals).isPresent()) {
                return;
            }
        } catch (DataAccessException | TransactionException confirmationFailure) {
            dbFailure.addSuppressed(confirmationFailure);
        }
        throw StoreFailures.toResponse(dbFailure);
    }

    private void syncCacheAfterFallback(
            Long subjectId, Role role, String oldHash, String newRefreshToken, Duration ttl) {
        try {
            refreshTokenRepository.save(newRefreshToken, subjectId, role, true, ttl);
            refreshTokenRepository.revokeIfActiveHashMatches(oldHash, role, subjectId);
        } catch (DataAccessException e) {
            log.warn("event=REFRESH_CACHE_SYNC_AFTER_DB_FALLBACK_FAILED role={} subjectId={}", role, subjectId, e);
        }
    }

    public void revoke(Role role, Long subjectId, LocalDateTime now, Duration accessTokenTtl) {
        try {
            RefreshTokenBackupStore store = store(role);
            String cachedHash = refreshTokenRepository.findActiveHash(role, subjectId).orElse(null);
            String databaseHash = store.findCurrentHash(subjectId).orElse(null);
            if (databaseHash != null) {
                if (!store.clearIfMatches(subjectId, databaseHash, now)) {
                    throw unavailable();
                }
                refreshTokenRepository.revokeIfActiveHashMatches(databaseHash, role, subjectId);
                if (cachedHash != null && !cachedHash.equals(databaseHash)) {
                    refreshTokenRepository.deleteActiveKeyIfMatches(role, subjectId, cachedHash);
                }
            } else if (cachedHash != null) {
                refreshTokenRepository.revokeIfActiveHashMatches(cachedHash, role, subjectId);
            } else {
                refreshTokenRepository.deleteActiveKey(role, subjectId);
            }
            accessTokenValidAfterRepository.invalidateBefore(role, subjectId, now, accessTokenTtl);
        } catch (DataAccessException | TransactionException e) {
            throw StoreFailures.toResponse(e);
        }
    }

    /*
     * rotationFailure 는 회전이 예외로 끝났을 때의 그 예외이고, 회전이 false 를 돌려줬으면 null 이다.
     * 확인까지 실패하면 응답은 처음 실패가 가른다. 확인의 시간 초과가 SQL 버그를 503 으로 덮지 않게 확인 실패는 덧붙이기만 한다.
     */
    private boolean confirmOrRollbackDatabaseRotation(
            Long subjectId, Role role, String oldHash, String newHash, RuntimeException rotationFailure) {
        String currentHash;
        try {
            currentHash = store(role).findCurrentHash(subjectId).orElse(null);
        } catch (DataAccessException | TransactionException confirmationFailure) {
            restoreOrCompensate(oldHash, newHash, role, subjectId);
            if (rotationFailure == null) {
                throw StoreFailures.toResponse(confirmationFailure);
            }
            rotationFailure.addSuppressed(confirmationFailure);
            throw StoreFailures.toResponse(rotationFailure);
        }
        if (newHash.equals(currentHash)) {
            return true;
        }
        if (oldHash.equals(currentHash)) {
            rollbackRotationOrThrow(oldHash, newHash, role, subjectId);
            return false;
        }
        compensate(newHash, role, subjectId);
        return false;
    }

    private void rollbackRotationOrThrow(String oldHash, String newHash, Role role, Long subjectId) {
        try {
            if (!refreshTokenRepository.rollbackRotation(oldHash, newHash, role, subjectId)) {
                throw unavailable();
            }
        } catch (DataAccessException rollbackFailure) {
            throw StoreFailures.toResponse(rollbackFailure);
        }
    }

    /*
     * DB 에 저장됐는지 모를 때도 옛 토큰을 되살린다. 새 토큰만 지우면 DB 가 돌아온 뒤 다시 부른 사용자가 로그아웃된다(#218).
     * DB 에 이미 저장됐어도 다음 회전이 DB 해시를 비교해 거절하므로 옛 토큰으로 새 토큰이 나가지 않는다.
     */
    private void restoreOrCompensate(String oldHash, String newHash, Role role, Long subjectId) {
        try {
            if (refreshTokenRepository.rollbackRotation(oldHash, newHash, role, subjectId)) {
                return;
            }
        } catch (DataAccessException e) {
            log.warn("event=REFRESH_CACHE_ROTATION_RESTORE_FAILED role={} subjectId={} reason={} exceptionType={} origin={}",
                    role, subjectId, RedisFailureClassifier.causeLabel(e), e.getClass().getSimpleName(),
                    FailureLogDetails.from(e).origin());
        }
        compensate(newHash, role, subjectId);
    }

    private void compensate(String hash, Role role, Long subjectId) {
        try { refreshTokenRepository.revokeIfActiveHashMatches(hash, role, subjectId); }
        catch (DataAccessException e) { log.warn("event=REFRESH_CACHE_ROTATION_COMPENSATION_FAILED role={} subjectId={}", role, subjectId, e); }
    }

    private RefreshTokenBackupStore store(Role role) {
        RefreshTokenBackupStore store = backupStores.get(role);
        if (store == null) throw unavailable();
        return store;
    }

    private AuthException unavailable() { return new AuthException(AuthErrorCode.REFRESH_TOKEN_STORE_UNAVAILABLE); }

    public record ReissueResult(Long subjectId, String refreshToken) { }
}
