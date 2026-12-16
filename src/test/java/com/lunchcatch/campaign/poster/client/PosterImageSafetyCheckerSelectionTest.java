package com.lunchcatch.campaign.poster.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import software.amazon.awssdk.services.rekognition.RekognitionClient;

/*
 * 안전 검사 구현은 프로필만으로 정한다. local 과 test 에서는 항상 SAFE 인 대역이, 그 밖의 프로필에서는 Rekognition 을
 * 부르는 구현이 뜬다. 어느 프로필에서도 둘이 함께 뜨거나 함께 빠지지 않고, 배포 프로필에는 대역이 뜨지 않는다.
 */
class PosterImageSafetyCheckerSelectionTest {

    @Configuration
    @EnableConfigurationProperties(PosterGenerationProperties.class)
    @Import({RekognitionPosterImageSafetyChecker.class, FakePosterImageSafetyChecker.class})
    static class Beans {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Beans.class)
            .withBean(RekognitionClient.class, () -> mock(RekognitionClient.class))
            .withPropertyValues(
                    "s3.media-bucket=bucket",
                    "campaign.poster-generation.rate-limit-per-minute=3",
                    "campaign.poster-generation.rate-limit-per-day=20",
                    "campaign.poster-generation.concurrency=1",
                    "campaign.poster-generation.codex-timeout=180s",
                    "campaign.poster-generation.text-retries=1",
                    "campaign.poster-generation.safety-min-confidence=80",
                    "campaign.poster-generation.unfinished-timeout=15m",
                    "campaign.poster-generation.cleanup-interval=PT1M",
                    "campaign.poster-generation.image-retention=7d",
                    "campaign.poster-generation.image-cleanup-batch-size=100");

    private ApplicationContextRunner withProfile(String profile) {
        return runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    @DisplayName("local 이나 test 프로필에서는 대역만 뜨고 항상 SAFE 다")
    void 로컬과_테스트에서는_대역이_뜬다(String profile) {
        withProfile(profile).run(context -> {
            assertThat(context).hasSingleBean(PosterImageSafetyChecker.class);
            assertThat(context).hasSingleBean(FakePosterImageSafetyChecker.class);
            assertThat(context).doesNotHaveBean(RekognitionPosterImageSafetyChecker.class);
            assertThat(context.getBean(PosterImageSafetyChecker.class).check("campaigns/1/poster/generated/1-1.png"))
                    .isEqualTo(PosterImageSafety.SAFE);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "dev", "batch", "loadtest", "staging"})
    @DisplayName("배포 프로필에서는 Rekognition 구현만 뜨고 대역은 뜨지 않는다")
    void 배포에서는_실제_구현만_뜬다(String profile) {
        withProfile(profile).run(context -> {
            assertThat(context).hasSingleBean(PosterImageSafetyChecker.class);
            assertThat(context).hasSingleBean(RekognitionPosterImageSafetyChecker.class);
            assertThat(context).doesNotHaveBean(FakePosterImageSafetyChecker.class);
        });
    }

    @Test
    @DisplayName("프로필이 없을 때도 대역은 뜨지 않고 Rekognition 구현이 뜬다")
    void 프로필이_없으면_실제_구현이_뜬다() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(RekognitionPosterImageSafetyChecker.class);
            assertThat(context).doesNotHaveBean(FakePosterImageSafetyChecker.class);
        });
    }

    @Test
    @DisplayName("local 과 prod 를 함께 켜면 둘 중 하나만 뜬다. local 이 켜져 있으면 대역이다")
    void 프로필이_섞여도_하나만_뜬다() {
        runner.withInitializer(context -> context.getEnvironment().setActiveProfiles("prod", "local")).run(context -> {
            assertThat(context).hasSingleBean(PosterImageSafetyChecker.class);
            assertThat(context).hasSingleBean(FakePosterImageSafetyChecker.class);
        });
    }
}
