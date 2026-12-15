package com.lunchcatch.campaign.poster.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
    @Import({CodexPosterImageGenerator.class, FakePosterImageGenerator.class})
    static class Beans {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Beans.class)
            .withPropertyValues(
                    "campaign.poster-generation.rate-limit-per-minute=3",
                    "campaign.poster-generation.rate-limit-per-day=20",
                    "campaign.poster-generation.concurrency=1",
                    "campaign.poster-generation.codex-timeout=180s",
                    "campaign.poster-generation.text-retries=1",
                    "campaign.poster-generation.unfinished-timeout=15m",
                    "campaign.poster-generation.cleanup-interval=PT1M");

    private ApplicationContextRunner withProfile(String profile) {
        return runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile));
    }

    @Test
    @DisplayName("local 이나 test 프로필에서 Codex 실행 설정이 없으면 가짜만 뜬다")
    void 로컬과_테스트에서_설정이_없으면_가짜가_뜬다() {
        for (String profile : new String[] {"local", "test"}) {
            withProfile(profile).run(context -> {
                assertThat(context).hasSingleBean(PosterImageGenerator.class);
                assertThat(context).hasSingleBean(FakePosterImageGenerator.class);
            });
        }
    }

    @Test
    @DisplayName("local 프로필에서 Codex 실행 설정이 빈 값이거나 공백이면 가짜만 뜬다")
    void 로컬에서_설정이_비어_있으면_가짜가_뜬다() {
        withProfile("local").withPropertyValues(COMMAND + "=").run(context ->
                assertThat(context).hasSingleBean(FakePosterImageGenerator.class));
        withProfile("local").withPropertyValues(COMMAND + "=   ").run(context ->
                assertThat(context).hasSingleBean(FakePosterImageGenerator.class));
    }

    @Test
    @DisplayName("배포 프로필이나 프로필이 없을 때 Codex 실행 설정이 비면 가짜로 넘어가지 않고 시작이 실패한다")
    void 배포에서_설정이_비면_시작이_실패한다() {
        for (String profile : new String[] {"prod", "dev", "batch", "loadtest"}) {
            withProfile(profile).withPropertyValues(COMMAND + "=").run(context -> assertStartupRejected(context));
        }
        runner.run(context -> assertStartupRejected(context));
    }

    private void assertStartupRejected(org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
        assertThat(context).hasFailed();
        assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageContaining(COMMAND);
    }

    @Test
    @DisplayName("Codex 실행 설정이 있으면 어느 프로필에서도 Codex 구현만 뜬다")
    void 설정이_있으면_Codex_가_뜬다() {
        for (String profile : new String[] {"local", "prod"}) {
            withProfile(profile).withPropertyValues(COMMAND + "=codex").run(context -> {
                assertThat(context).hasSingleBean(PosterImageGenerator.class);
                assertThat(context).hasSingleBean(CodexPosterImageGenerator.class);
            });
        }
    }

    @Test
    @DisplayName("두 조건은 어떤 설정값과 프로필에서도 서로 반대다")
    void 두_조건은_서로_반대다() {
        for (String profile : new String[] {null, "local", "test", "prod"}) {
            for (String value : new String[] {null, "", "  ", "codex", "/usr/local/bin/codex", "false"}) {
                MockEnvironment environment = new MockEnvironment();
                if (profile != null) {
                    environment.setActiveProfiles(profile);
                }
                if (value != null) {
                    environment.setProperty(COMMAND, value);
                }
                boolean absent = CodexCommandAbsentCondition.isAbsent(environment);
                boolean present = CodexCommandPresentCondition.isPresent(environment);

                assertThat(absent).as("프로필 [%s] 설정값 [%s]", profile, value).isNotEqualTo(present);
            }
        }
    }
}
