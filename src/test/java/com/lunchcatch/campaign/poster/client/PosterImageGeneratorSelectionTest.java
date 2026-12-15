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

    @Test
    @DisplayName("Codex 실행 설정이 없으면 가짜만 뜬다")
    void 설정이_없으면_가짜가_뜬다() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(PosterImageGenerator.class);
            assertThat(context).hasSingleBean(FakePosterImageGenerator.class);
        });
    }

    @Test
    @DisplayName("Codex 실행 설정이 빈 값이거나 공백이면 가짜만 뜬다")
    void 설정이_비어_있으면_가짜가_뜬다() {
        runner.withPropertyValues(COMMAND + "=").run(context -> {
            assertThat(context).hasSingleBean(PosterImageGenerator.class);
            assertThat(context).hasSingleBean(FakePosterImageGenerator.class);
        });
        runner.withPropertyValues(COMMAND + "=   ").run(context -> {
            assertThat(context).hasSingleBean(PosterImageGenerator.class);
            assertThat(context).hasSingleBean(FakePosterImageGenerator.class);
        });
    }

    @Test
    @DisplayName("Codex 실행 설정이 있으면 Codex 구현만 뜬다")
    void 설정이_있으면_Codex_가_뜬다() {
        runner.withPropertyValues(COMMAND + "=codex").run(context -> {
            assertThat(context).hasSingleBean(PosterImageGenerator.class);
            assertThat(context).hasSingleBean(CodexPosterImageGenerator.class);
        });
    }

    @Test
    @DisplayName("두 조건은 어떤 설정값에서도 서로 반대다")
    void 두_조건은_서로_반대다() {
        for (String value : new String[] {null, "", "  ", "codex", "/usr/local/bin/codex", "false"}) {
            MockEnvironment environment = new MockEnvironment();
            if (value != null) {
                environment.setProperty(COMMAND, value);
            }
            boolean absent = CodexCommandAbsentCondition.isAbsent(environment);
            boolean present = CodexCommandPresentCondition.isPresent(environment);

            assertThat(absent).as("설정값 [%s]", value).isNotEqualTo(present);
        }
    }
}
