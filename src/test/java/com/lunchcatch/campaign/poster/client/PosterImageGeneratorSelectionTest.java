package com.lunchcatch.campaign.poster.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.campaign.poster.PosterGenerationMetrics;
import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.env.MockEnvironment;

/*
 * Codex 실행 설정(campaign.poster-generation.codex-command)이 있으면 Codex 구현이, 없으면 가짜가 뜬다.
 * 두 조건은 같은 설정값을 보고 서로 반대여서 어떤 값에서도 둘이 함께 뜨거나 함께 빠지지 않는다.
 */
class PosterImageGeneratorSelectionTest {

    private static final String COMMAND = "campaign.poster-generation.codex-command";

    @Configuration
    @EnableConfigurationProperties(PosterGenerationProperties.class)
    @Import({CodexPosterImageGenerator.class, FakePosterImageGenerator.class, PosterGenerationMetrics.class})
    static class Beans {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Beans.class)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withPropertyValues(
                    "campaign.poster-generation.rate-limit-per-minute=3",
                    "campaign.poster-generation.rate-limit-per-day=20",
                    "campaign.poster-generation.concurrency=1",
                    "campaign.poster-generation.codex-timeout=180s",
                    "campaign.poster-generation.text-retries=1",
                    "campaign.poster-generation.unfinished-timeout=15m",
                    "campaign.poster-generation.cleanup-interval=PT1M",
                    "campaign.poster-generation.image-retention=7d",
                    "campaign.poster-generation.image-cleanup-batch-size=100");

    private ApplicationContextRunner withProfile(String profile) {
        return runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    @DisplayName("local 이나 test 프로필에서 Codex 실행 설정이 없으면 가짜만 뜬다")
    void 로컬과_테스트에서_설정이_없으면_가짜가_뜬다(String profile) {
        withProfile(profile).run(context -> {
            assertThat(context).hasSingleBean(PosterImageGenerator.class);
            assertThat(context).hasSingleBean(FakePosterImageGenerator.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("local 프로필에서 Codex 실행 설정이 빈 값이거나 공백이면 가짜만 뜬다")
    void 로컬에서_설정이_비어_있으면_가짜가_뜬다(String command) {
        withProfile("local").withPropertyValues(COMMAND + "=" + command).run(context ->
                assertThat(context).hasSingleBean(FakePosterImageGenerator.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "dev", "batch", "loadtest"})
    @DisplayName("배포 프로필에서 Codex 실행 설정이 비면 가짜로 넘어가지 않고 시작이 실패한다")
    void 배포에서_설정이_비면_시작이_실패한다(String profile) {
        withProfile(profile).withPropertyValues(COMMAND + "=").run(this::assertStartupRejected);
    }

    @Test
    @DisplayName("프로필이 없을 때 Codex 실행 설정이 비면 시작이 실패한다")
    void 프로필이_없고_설정이_비면_시작이_실패한다() {
        runner.run(this::assertStartupRejected);
    }

    private void assertStartupRejected(org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
        assertThat(context).hasFailed();
        assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageContaining(COMMAND);
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "prod"})
    @DisplayName("Codex 실행 설정이 있으면 어느 프로필에서도 Codex 구현만 뜬다")
    void 설정이_있으면_Codex_가_뜬다(String profile) {
        withProfile(profile).withPropertyValues(COMMAND + "=codex").run(context -> {
            assertThat(context).hasSingleBean(PosterImageGenerator.class);
            assertThat(context).hasSingleBean(CodexPosterImageGenerator.class);
        });
    }

    @ParameterizedTest
    @CsvSource(value = {"local,", "local,''", "test,codex", "prod,", "prod,codex", "none,  ", "none,/usr/bin/codex"})
    @DisplayName("두 조건은 어떤 설정값과 프로필에서도 서로 반대다")
    void 두_조건은_서로_반대다(String profile, String value) {
        MockEnvironment environment = new MockEnvironment();
        if (!"none".equals(profile)) {
            environment.setActiveProfiles(profile);
        }
        if (value != null) {
            environment.setProperty(COMMAND, value);
        }

        assertThat(CodexCommandAbsentCondition.isAbsent(environment))
                .as("프로필 [%s] 설정값 [%s]", profile, value)
                .isNotEqualTo(CodexCommandPresentCondition.isPresent(environment));
    }
}
