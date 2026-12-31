package com.lunchcatch.owner.exception;

import lombok.Getter;

// 정해진 횟수를 넘었다. 다시 요청할 수 있을 때까지 남은 초를 Retry-After 헤더로 싣는다.
@Getter
public class OwnerLimitExceededException extends OwnerException {

    private final long retryAfterSeconds;

    public OwnerLimitExceededException(OwnerErrorCode errorCode, long retryAfterSeconds) {
        super(errorCode);
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
