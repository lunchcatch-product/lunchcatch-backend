package com.lunchcatch.owner.exception;

import lombok.Getter;

// 같은 사업자등록번호로 아이디를 너무 많이 찾았다. 다시 찾을 수 있을 때까지 남은 초를 Retry-After 헤더로 싣는다.
@Getter
public class OwnerFindEmailLimitedException extends OwnerException {

    private final long retryAfterSeconds;

    public OwnerFindEmailLimitedException(long retryAfterSeconds) {
        super(OwnerErrorCode.FIND_EMAIL_LIMITED);
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
