package com.lunchcatch.campaign.poster;

import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.campaign.poster.entity.PosterGenerationFailure;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/*
 * 포스터 생성의 지표다. 꼬리표 값은 result(성공과 실패 사유 코드), outcome(성공과 실패), reason(글자와 안전 검사) 뿐이라
 * 시계열이 값 조합의 곱을 넘지 않는다. 점주나 캠페인, 요청 식별자는 꼬리표에 넣지 않는다.
 * 첫 건을 놓치지 않게 생성자에서 모든 시계열을 0 으로 만들어 둔다.
 */
@Component
public class PosterGenerationMetrics {

    public static final String GENERATION = "campaign_poster_generation_total";
    public static final String DURATION = "campaign_poster_generation_duration";
    public static final String RETRY = "campaign_poster_generation_retry_total";
    public static final String IMAGE_UNSAFE = "campaign_poster_image_unsafe_total";
    public static final String CODEX_TIMEOUT = "campaign_poster_codex_timeout_total";

    private static final String SUCCESS = "success";

    /** 다시 만들게 한 검사다. 값은 reason 꼬리표에 소문자로 들어간다. */
    public enum RetryReason {
        TEXT, UNSAFE
    }

    private final MeterRegistry registry;
    private final Counter succeeded;
    private final Map<PosterGenerationFailure, Counter> failed = new EnumMap<>(PosterGenerationFailure.class);
    private final Map<RetryReason, Counter> retried = new EnumMap<>(RetryReason.class);
    private final Timer successDuration;
    private final Timer failureDuration;
    private final Counter codexTimeout;
    private final Counter imageUnsafe;

    public PosterGenerationMetrics(MeterRegistry registry, PosterGenerationProperties properties) {
        this.registry = registry;
        this.succeeded = registry.counter(GENERATION, "result", SUCCESS);
        for (PosterGenerationFailure failure : PosterGenerationFailure.values()) {
            failed.put(failure, registry.counter(GENERATION, "result", failure.code()));
        }
        for (RetryReason reason : RetryReason.values()) {
            retried.put(reason, registry.counter(RETRY, "reason", reason.name().toLowerCase(Locale.ROOT)));
        }
        this.successDuration = duration("success", properties.unfinishedTimeout());
        this.failureDuration = duration("failure", properties.unfinishedTimeout());
        this.codexTimeout = registry.counter(CODEX_TIMEOUT);
        this.imageUnsafe = registry.counter(IMAGE_UNSAFE);
    }

    public void succeeded() {
        succeeded.increment();
    }

    public void failed(PosterGenerationFailure failure) {
        failed(failure, 1);
    }

    public void failed(PosterGenerationFailure failure, long count) {
        failed.get(failure).increment(count);
    }

    public void recordDuration(Duration elapsed, boolean success) {
        (success ? successDuration : failureDuration).record(elapsed);
    }

    public void codexTimedOut() {
        codexTimeout.increment();
    }

    public void retried(RetryReason reason) {
        retried.get(reason).increment();
    }

    public void imageUnsafe() {
        imageUnsafe.increment();
    }

    /*
     * 구간의 상한은 정리 작업이 요청을 실패로 끝내는 시간(unfinished-timeout)이다.
     * 근거는 지표 설계서 3.4 의 표가 갖는다.
     */
    private Timer duration(String outcome, Duration maximum) {
        return Timer.builder(DURATION).tag("outcome", outcome)
                .publishPercentileHistogram()
                .maximumExpectedValue(maximum)
                .register(registry);
    }
}
