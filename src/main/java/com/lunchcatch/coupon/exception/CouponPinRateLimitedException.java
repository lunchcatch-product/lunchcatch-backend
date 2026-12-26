package com.lunchcatch.coupon.exception;

import lombok.Getter;

/*
 * 회원의 핀 입력 횟수를 넘은 요청이다.
 * 다시 요청할 수 있을 때까지 남은 초를 Retry-After 헤더로 싣는다.
 * CouponException 은 이 값을 담지 못해 따로 둔다.
 */
@Getter
public class CouponPinRateLimitedException extends CouponException {

    private final long retryAfterSeconds;

    public CouponPinRateLimitedException(long retryAfterSeconds) {
        super(CouponErrorCode.PIN_RATE_LIMITED);
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
