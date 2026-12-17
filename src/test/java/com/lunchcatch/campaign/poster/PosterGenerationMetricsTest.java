package com.lunchcatch.campaign.poster;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.campaign.poster.PosterGenerationMetrics.RetryReason;
import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.campaign.poster.entity.PosterGenerationFailure;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PosterGenerationMetricsTest {

    private SimpleMeterRegistry registry;
    private PosterGenerationMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        PosterGenerationProperties properties = new PosterGenerationProperties(true, 3, 20, 1, "codex",
                Duration.ofSeconds(180), 1, 80f, Duration.ofMinutes(15), Duration.ofMinutes(1),
                Duration.ofDays(7), 100);
        metrics = new PosterGenerationMetrics(registry, properties);
    }

    @Test
    @DisplayName("첫 건을 놓치지 않게 성공과 모든 실패 사유의 건수를 0 으로 미리 만든다")
    void 건수를_0으로_미리_만든다() {
        // find 는 이미 등록된 것만 읽는다. counter 는 없으면 새로 만들어 지연 등록도 통과시킨다
        assertThat(registered(PosterGenerationMetrics.GENERATION, "result", "success")).isZero();
        for (PosterGenerationFailure failure : PosterGenerationFailure.values()) {
            assertThat(registered(PosterGenerationMetrics.GENERATION, "result", failure.code())).isZero();
        }
        assertThat(registered(PosterGenerationMetrics.CODEX_TIMEOUT, null, null)).isZero();
        assertThat(registered(PosterGenerationMetrics.IMAGE_UNSAFE, null, null)).isZero();
        assertThat(registered(PosterGenerationMetrics.RETRY, "reason", "text")).isZero();
        assertThat(registered(PosterGenerationMetrics.RETRY, "reason", "unsafe")).isZero();
        assertThat(registry.find(PosterGenerationMetrics.DURATION).tag("outcome", "success").timer()).isNotNull();
        assertThat(registry.find(PosterGenerationMetrics.DURATION).tag("outcome", "failure").timer()).isNotNull();
    }

    @Test
    @DisplayName("성공과 실패 사유별 건수를 센다")
    void 성공과_실패_사유별로_센다() {
        metrics.succeeded();
        metrics.failed(PosterGenerationFailure.TEXT_NOT_REMOVED);
        metrics.failed(PosterGenerationFailure.TEXT_NOT_REMOVED);
        metrics.failed(PosterGenerationFailure.GENERATION_FAILED, 3);

        assertThat(count("result", "success")).isEqualTo(1);
        assertThat(count("result", "POSTER-034")).isEqualTo(2);
        assertThat(count("result", "POSTER-032")).isEqualTo(3);
    }

    @Test
    @DisplayName("생성에 걸린 시간을 성공과 실패로 나눠 잰다")
    void 걸린_시간을_결과별로_잰다() {
        metrics.recordDuration(Duration.ofSeconds(40), true);
        metrics.recordDuration(Duration.ofSeconds(90), false);

        Timer success = registry.get(PosterGenerationMetrics.DURATION).tag("outcome", "success").timer();
        Timer failure = registry.get(PosterGenerationMetrics.DURATION).tag("outcome", "failure").timer();
        assertThat(success.count()).isEqualTo(1);
        assertThat(success.totalTime(java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(40);
        assertThat(failure.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Codex 시간 초과와 안전 검사에 걸린 수와 다시 만든 수를 센다")
    void 시간_초과와_안전_검사와_재시도를_센다() {
        metrics.codexTimedOut();
        metrics.imageUnsafe();
        metrics.retried(RetryReason.TEXT);
        metrics.retried(RetryReason.UNSAFE);
        metrics.retried(RetryReason.UNSAFE);

        assertThat(registry.counter(PosterGenerationMetrics.CODEX_TIMEOUT).count()).isEqualTo(1);
        assertThat(registry.counter(PosterGenerationMetrics.IMAGE_UNSAFE).count()).isEqualTo(1);
        assertThat(registry.counter(PosterGenerationMetrics.RETRY, "reason", "text").count()).isEqualTo(1);
        assertThat(registry.counter(PosterGenerationMetrics.RETRY, "reason", "unsafe").count()).isEqualTo(2);
    }

    @Test
    @DisplayName("꼬리표는 결과, 결과 구분, 사유뿐이라 점주나 캠페인 식별자가 들어가지 않는다")
    void 꼬리표에_식별자가_없다() {
        metrics.succeeded();
        metrics.failed(PosterGenerationFailure.IMAGE_UNSAFE);
        metrics.recordDuration(Duration.ofSeconds(1), true);
        metrics.retried(RetryReason.TEXT);

        registry.getMeters().forEach(meter -> meter.getId().getTags()
                .forEach(tag -> assertThat(tag.getKey()).isIn("result", "outcome", "reason")));
    }

    private double registered(String name, String key, String value) {
        io.micrometer.core.instrument.search.Search search = registry.find(name);
        if (key != null) {
            search = search.tag(key, value);
        }
        io.micrometer.core.instrument.Counter counter = search.counter();
        assertThat(counter).as("%s %s=%s 가 미리 등록되어 있다", name, key, value).isNotNull();
        return counter.count();
    }

    private double count(String key, String value) {
        return registry.counter(PosterGenerationMetrics.GENERATION, key, value).count();
    }
}
