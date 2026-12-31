package com.lunchcatch.auth.exception;

import lombok.Getter;

// 비밀번호를 여러 번 틀려 잠긴 계정의 로그인이다. 다시 시도할 수 있을 때까지 남은 초를 Retry-After 헤더로 싣는다.
@Getter
public class LoginLockedException extends AuthException {

    private final long retryAfterSeconds;

    public LoginLockedException(long retryAfterSeconds) {
        super(AuthErrorCode.LOGIN_LOCKED);
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
