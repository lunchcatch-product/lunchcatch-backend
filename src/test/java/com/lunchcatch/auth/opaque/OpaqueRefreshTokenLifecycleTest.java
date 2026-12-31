package com.lunchcatch.auth.opaque;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.auth.Role;
import com.lunchcatch.auth.jwt.AccessTokenValidAfterRepository;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.transaction.CannotCreateTransactionException;

@ExtendWith(MockitoExtension.class)
class OpaqueRefreshTokenLifecycleTest {
    @Mock RefreshTokenRepository refreshTokenRepository;
    @Mock AccessTokenValidAfterRepository accessTokenValidAfterRepository;
    @Mock RefreshTokenBackupStore backupStore;
    @Mock RefreshTokenBackupStore duplicateBackupStore;

    private OpaqueRefreshTokenLifecycle lifecycle() {
        when(backupStore.role()).thenReturn(Role.MEMBER);
        return new OpaqueRefreshTokenLifecycle(
                refreshTokenRepository, accessTokenValidAfterRepository, List.of(backupStore));
    }

    @Test
    void Redis_장애면_DB_해시로_폴백해_회전하고_캐시를_채운다() {
        LocalDateTime now = LocalDateTime.of(2026, 10, 8, 12, 0);
        stubRedisDown();
        when(backupStore.findValidByHash(TokenHasher.sha256("old"), now))
                .thenReturn(Optional.of(backup(Role.MEMBER, now)));
        when(backupStore.rotateIfMatches(
                1L, TokenHasher.sha256("old"), TokenHasher.sha256("new"), now.plusDays(14), now))
                .thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThat(fallbackReissue(lifecycle, now))
                .isEqualTo(new OpaqueRefreshTokenLifecycle.ReissueResult(1L, "new"));
        verify(refreshTokenRepository).save("new", 1L, Role.MEMBER, true, Duration.ofDays(14));
        verify(refreshTokenRepository).revokeIfActiveHashMatches(TokenHasher.sha256("old"), Role.MEMBER, 1L);
    }

    @Test
    void 폴백_뒤_캐시_동기화가_실패해도_재발급은_성공한다() {
        LocalDateTime now = LocalDateTime.of(2026, 10, 8, 12, 0);
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenReturn(Optional.of(backup(Role.MEMBER, now)));
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenReturn(true);
        doThrow(new QueryTimeoutException("redis down"))
                .when(refreshTokenRepository).save(any(), any(), any(), anyBoolean(), any());
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThat(fallbackReissue(lifecycle, now))
                .isEqualTo(new OpaqueRefreshTokenLifecycle.ReissueResult(1L, "new"));
    }

    @Test
    void 폴백에서_DB에_유효한_해시가_없으면_유효하지_않은_토큰이다() {
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenReturn(Optional.empty());
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> fallbackReissue(lifecycle, LocalDateTime.now()))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("다시 로그인");
        verify(backupStore, never()).rotateIfMatches(any(), any(), any(), any(), any());
    }

    @Test
    void 폴백의_실제_역할이_요청_역할과_다르면_거부한다() {
        LocalDateTime now = LocalDateTime.of(2026, 10, 8, 12, 0);
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenReturn(Optional.of(backup(Role.OWNER, now)));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> fallbackReissue(lifecycle, now))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("다시 로그인");
        verify(backupStore, never()).rotateIfMatches(any(), any(), any(), any(), any());
    }

    @Test
    void 폴백_CAS가_실패하면_이미_교체된_토큰이라_거부하고_캐시를_건드리지_않는다() {
        LocalDateTime now = LocalDateTime.of(2026, 10, 8, 12, 0);
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenReturn(Optional.of(backup(Role.MEMBER, now)));
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenReturn(false);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> fallbackReissue(lifecycle, now))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("다시 로그인");
        verify(refreshTokenRepository, never()).save(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void 폴백_조회가_실패하면_저장소_장애_오류로_변환한다() {
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenThrow(new QueryTimeoutException("db down"));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> fallbackReissue(lifecycle, LocalDateTime.now()))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
    }

    @Test
    void 폴백_DB_회전이_예외여도_새_해시가_확인되면_성공으로_처리한다() {
        LocalDateTime now = LocalDateTime.of(2026, 10, 8, 12, 0);
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenReturn(Optional.of(backup(Role.MEMBER, now)));
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("db timeout"));
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of(TokenHasher.sha256("new")));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThat(fallbackReissue(lifecycle, now))
                .isEqualTo(new OpaqueRefreshTokenLifecycle.ReissueResult(1L, "new"));
    }

    @Test
    void 폴백_DB_회전이_예외이고_새_해시가_아니면_저장소_장애_오류로_변환한다() {
        LocalDateTime now = LocalDateTime.of(2026, 10, 8, 12, 0);
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenReturn(Optional.of(backup(Role.MEMBER, now)));
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("db timeout"));
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of(TokenHasher.sha256("old")));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> fallbackReissue(lifecycle, now))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
    }

    @Test
    void 캐시가_정상적으로_못_찾은_토큰에는_폴백하지_않는다() {
        when(refreshTokenRepository.compareAndRotate(any(), any(), any()))
                .thenReturn(RefreshTokenRepository.RotateOutcome.notFound());
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("다시 로그인");
        verify(backupStore, never()).findValidByHash(any(), any());
    }

    @Test
    void DB가_옛_해시면_Redis_회전을_롤백하고_실패한다() {
        stubSuccessfulRedisRotation();
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenReturn(false);
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of(TokenHasher.sha256("old")));
        when(refreshTokenRepository.rollbackRotation(any(), any(), any(), any())).thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
        verify(refreshTokenRepository).rollbackRotation(
                TokenHasher.sha256("old"), TokenHasher.sha256("new"), Role.MEMBER, 1L);
    }

    @Test
    void DB_예외_뒤_새_해시가_확인되면_회전_성공으로_처리한다() {
        stubSuccessfulRedisRotation();
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("db timeout"));
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of(TokenHasher.sha256("new")));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThat(reissue(lifecycle)).isEqualTo(new OpaqueRefreshTokenLifecycle.ReissueResult(1L, "new"));
        verify(refreshTokenRepository, never()).rollbackRotation(any(), any(), any(), any());
    }

    @Test
    void DB_예외_뒤_옛_해시가_확인되면_Redis_회전을_롤백한다() {
        stubSuccessfulRedisRotation();
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("db timeout"));
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of(TokenHasher.sha256("old")));
        when(refreshTokenRepository.rollbackRotation(any(), any(), any(), any())).thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
        verify(refreshTokenRepository).rollbackRotation(
                TokenHasher.sha256("old"), TokenHasher.sha256("new"), Role.MEMBER, 1L);
    }

    @Test
    void 요청_역할과_Redis_역할이_다르면_회전을_롤백한다() {
        when(refreshTokenRepository.compareAndRotate(any(), any(), any()))
                .thenReturn(RefreshTokenRepository.RotateOutcome.success(
                        new RefreshTokenRepository.RefreshTokenData(1L, Role.OWNER, true)));
        when(refreshTokenRepository.rollbackRotation(any(), any(), any(), any())).thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class);
        verify(refreshTokenRepository).rollbackRotation(
                TokenHasher.sha256("old"), TokenHasher.sha256("new"), Role.OWNER, 1L);
    }

    @Test
    void 재사용_탐지_폐기는_Access_Token_TTL을_사용한다() {
        LocalDateTime now = LocalDateTime.of(2026, 10, 7, 12, 0);
        Duration accessTokenTtl = Duration.ofMinutes(5);
        when(refreshTokenRepository.compareAndRotate(any(), any(), any()))
                .thenReturn(RefreshTokenRepository.RotateOutcome.reuseDetected(
                        new RefreshTokenRepository.RefreshTokenData(1L, Role.MEMBER, true)));
        when(refreshTokenRepository.findActiveHash(Role.MEMBER, 1L)).thenReturn(Optional.of("current"));
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of("current"));
        when(backupStore.clearIfMatches(1L, "current", now)).thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> lifecycle.reissue(
                "old", "new", Role.MEMBER, Duration.ofDays(14), accessTokenTtl, now))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class);
        verify(accessTokenValidAfterRepository).invalidateBefore(
                eq(Role.MEMBER), eq(1L), eq(now), eq(accessTokenTtl));
    }

    @Test
    void 오래된_활성_포인터가_있어도_DB_해시로_폐기한다() {
        when(refreshTokenRepository.findActiveHash(Role.MEMBER, 1L)).thenReturn(Optional.of("old-hash"));
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of("new-hash"));
        when(backupStore.clearIfMatches(any(), any(), any())).thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        lifecycle.revoke(Role.MEMBER, 1L, LocalDateTime.now(), Duration.ofMinutes(5));

        verify(refreshTokenRepository).revokeIfActiveHashMatches("new-hash", Role.MEMBER, 1L);
        verify(refreshTokenRepository).deleteActiveKeyIfMatches(Role.MEMBER, 1L, "old-hash");
    }

    @Test
    void 같은_Role의_스토어가_둘이면_생성에_실패한다() {
        when(backupStore.role()).thenReturn(Role.MEMBER);
        when(duplicateBackupStore.role()).thenReturn(Role.MEMBER);
        assertThatThrownBy(() -> new OpaqueRefreshTokenLifecycle(
                refreshTokenRepository, accessTokenValidAfterRepository,
                List.of(backupStore, duplicateBackupStore)))
                .isInstanceOf(IllegalStateException.class);
    }

    private OpaqueRefreshTokenLifecycle.ReissueResult reissue(OpaqueRefreshTokenLifecycle lifecycle) {
        return lifecycle.reissue(
                "old", "new", Role.MEMBER, Duration.ofDays(14), Duration.ofMinutes(5), LocalDateTime.now());
    }

    @Test
    void 첫_요청이_DB에_반영되는_동안_중복_요청은_새_세션을_폐기하지_않는다() {
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();
        when(refreshTokenRepository.compareAndRotate(any(), any(), any()))
                .thenReturn(RefreshTokenRepository.RotateOutcome.success(
                                new RefreshTokenRepository.RefreshTokenData(1L, Role.MEMBER, true)),
                        RefreshTokenRepository.RotateOutcome.notFound());
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            assertThatThrownBy(() -> reissue(lifecycle))
                    .isInstanceOfSatisfying(com.lunchcatch.auth.exception.AuthException.class,
                            e -> assertThat(e.getErrorCode())
                                    .isEqualTo(com.lunchcatch.auth.exception.AuthErrorCode.REFRESH_TOKEN_INVALID));
            return true;
        });

        assertThat(reissue(lifecycle)).isEqualTo(new OpaqueRefreshTokenLifecycle.ReissueResult(1L, "new"));

        verify(backupStore, never()).clearIfMatches(any(), any(), any());
        verify(accessTokenValidAfterRepository, never()).invalidateBefore(any(), any(), any(), any());
        verify(refreshTokenRepository).completeRotation(TokenHasher.sha256("old"), TokenHasher.sha256("new"));
    }

    @Test
    void DB_반영_뒤_재사용_확정_표시만_실패하면_새_토큰_발급은_성공한다() {
        stubSuccessfulRedisRotation();
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenReturn(true);
        doThrow(new QueryTimeoutException("redis down"))
                .when(refreshTokenRepository).completeRotation(any(), any());
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThat(reissue(lifecycle)).isEqualTo(new OpaqueRefreshTokenLifecycle.ReissueResult(1L, "new"));

        verify(refreshTokenRepository, never()).rollbackRotation(any(), any(), any(), any());
        verify(accessTokenValidAfterRepository, never()).invalidateBefore(any(), any(), any(), any());
    }

    // 안쪽 별도 트랜잭션이 커넥션을 얻지 못하면 TransactionException 이 온다. DataAccessException 이 아니어도 보상하고 503 이다(#1320)
    @Test
    void DB_회전이_커넥션을_얻지_못해도_옛_해시가_확인되면_Redis_회전을_롤백하고_저장소_장애다() {
        stubSuccessfulRedisRotation();
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any()))
                .thenThrow(new CannotCreateTransactionException("pool exhausted"));
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of(TokenHasher.sha256("old")));
        when(refreshTokenRepository.rollbackRotation(any(), any(), any(), any())).thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
        verify(refreshTokenRepository).rollbackRotation(
                TokenHasher.sha256("old"), TokenHasher.sha256("new"), Role.MEMBER, 1L);
    }

    // 코드 버그는 기다려도 낫지 않아 503 으로 감추지 않는다. 보상은 그대로 한다(#1320)
    @Test
    void DB_회전이_SQL_오류로_실패하면_Redis_회전을_롤백하고_원래_예외를_던진다() {
        stubSuccessfulRedisRotation();
        BadSqlGrammarException bug = new BadSqlGrammarException("rotate", "UPDATE", new SQLException("syntax"));
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenThrow(bug);
        when(backupStore.findCurrentHash(1L)).thenReturn(Optional.of(TokenHasher.sha256("old")));
        when(refreshTokenRepository.rollbackRotation(any(), any(), any(), any())).thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle)).isSameAs(bug);
        verify(refreshTokenRepository).rollbackRotation(
                TokenHasher.sha256("old"), TokenHasher.sha256("new"), Role.MEMBER, 1L);
    }

    // 응답은 처음 실패가 가른다. 뒤따른 확인의 시간 초과가 SQL 버그를 503 으로 덮지 않는다(#1320 리뷰)
    @Test
    void DB_회전의_SQL_오류_뒤_확인까지_실패해도_원래_예외를_던지고_확인_실패를_덧붙인다() {
        stubSuccessfulRedisRotation();
        BadSqlGrammarException bug = new BadSqlGrammarException("rotate", "UPDATE", new SQLException("syntax"));
        QueryTimeoutException confirmation = new QueryTimeoutException("confirm timeout");
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenThrow(bug);
        when(backupStore.findCurrentHash(1L)).thenThrow(confirmation);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle)).isSameAs(bug);
        assertThat(bug.getSuppressed()).containsExactly(confirmation);
        verify(refreshTokenRepository).revokeIfActiveHashMatches(TokenHasher.sha256("new"), Role.MEMBER, 1L);
    }

    @Test
    void DB_회전_뒤_확인까지_실패해도_Redis_회전을_롤백한다() {
        stubUnconfirmedRotation();
        when(refreshTokenRepository.rollbackRotation(TokenHasher.sha256("old"), TokenHasher.sha256("new"), Role.MEMBER, 1L))
                .thenReturn(true);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle)).isInstanceOf(com.lunchcatch.auth.exception.AuthException.class);
        verify(refreshTokenRepository, never()).revokeIfActiveHashMatches(any(), any(), any());
    }

    @Test
    void 확인_실패_뒤_롤백이_예외로_끝나면_새_토큰을_폐기한다() {
        stubUnconfirmedRotation();
        when(refreshTokenRepository.rollbackRotation(any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("redis down"));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle)).isInstanceOf(com.lunchcatch.auth.exception.AuthException.class);
        verify(refreshTokenRepository).revokeIfActiveHashMatches(TokenHasher.sha256("new"), Role.MEMBER, 1L);
    }

    @Test
    void DB_회전의_커넥션_실패_뒤_확인까지_실패하면_저장소_장애다() {
        stubSuccessfulRedisRotation();
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any()))
                .thenThrow(new CannotCreateTransactionException("pool exhausted"));
        when(backupStore.findCurrentHash(1L)).thenThrow(new CannotCreateTransactionException("pool exhausted"));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> reissue(lifecycle))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
    }

    @Test
    void 폴백_조회가_커넥션을_얻지_못하면_저장소_장애_오류로_변환한다() {
        stubRedisDown();
        when(backupStore.findValidByHash(any(), any())).thenThrow(new CannotCreateTransactionException("db down"));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> fallbackReissue(lifecycle, LocalDateTime.now()))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
    }

    @Test
    void 폴백_조회가_SQL_오류면_원래_예외를_던진다() {
        stubRedisDown();
        BadSqlGrammarException bug = new BadSqlGrammarException("find", "SELECT", new SQLException("syntax"));
        when(backupStore.findValidByHash(any(), any())).thenThrow(bug);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> fallbackReissue(lifecycle, LocalDateTime.now())).isSameAs(bug);
    }

    @Test
    void 폐기가_커넥션을_얻지_못하면_저장소_장애다() {
        when(backupStore.findCurrentHash(1L)).thenThrow(new CannotCreateTransactionException("pool exhausted"));
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> lifecycle.revoke(Role.MEMBER, 1L, LocalDateTime.now(), Duration.ofMinutes(5)))
                .isInstanceOf(com.lunchcatch.auth.exception.AuthException.class)
                .hasMessageContaining("일시적으로 처리할 수 없습니다");
    }

    @Test
    void 발급의_DB_저장이_SQL_오류면_원래_예외를_던진다() {
        BadSqlGrammarException bug = new BadSqlGrammarException("save", "UPDATE", new SQLException("syntax"));
        when(backupStore.save(any(), any(), any(), any())).thenThrow(bug);
        OpaqueRefreshTokenLifecycle lifecycle = lifecycle();

        assertThatThrownBy(() -> lifecycle.issue(1L, Role.MEMBER, "token", Duration.ofDays(14), LocalDateTime.now()))
                .isSameAs(bug);
    }

    private OpaqueRefreshTokenLifecycle.ReissueResult fallbackReissue(
            OpaqueRefreshTokenLifecycle lifecycle, LocalDateTime now) {
        return lifecycle.reissue("old", "new", Role.MEMBER, Duration.ofDays(14), Duration.ofMinutes(5), now);
    }

    private RefreshTokenBackup backup(Role role, LocalDateTime now) {
        return new RefreshTokenBackup(1L, role, TokenHasher.sha256("old"), now.plusDays(1));
    }

    private void stubUnconfirmedRotation() {
        stubSuccessfulRedisRotation();
        when(backupStore.rotateIfMatches(any(), any(), any(), any(), any())).thenThrow(new QueryTimeoutException("db down"));
        when(backupStore.findCurrentHash(1L)).thenThrow(new QueryTimeoutException("db down"));
    }

    private void stubRedisDown() {
        when(refreshTokenRepository.compareAndRotate(any(), any(), any()))
                .thenThrow(new QueryTimeoutException("redis down"));
    }

    private void stubSuccessfulRedisRotation() {
        when(refreshTokenRepository.compareAndRotate(any(), any(), any()))
                .thenReturn(RefreshTokenRepository.RotateOutcome.success(
                        new RefreshTokenRepository.RefreshTokenData(1L, Role.MEMBER, true)));
    }
}
