package com.lunchcatch.campaign.exception;

import lombok.Getter;

// 점주의 포스터 생성 요청 한도를 넘은 요청이고, 다시 요청할 수 있을 때까지 남은 초를 Retry-After 헤더로 싣는다.
@Getter
public class PosterGenerationRateLimitedException extends CampaignException {

    private final long retryAfterSeconds;

    public PosterGenerationRateLimitedException(long retryAfterSeconds) {
        super(PosterErrorCode.POSTER_GENERATION_RATE_LIMITED);
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
