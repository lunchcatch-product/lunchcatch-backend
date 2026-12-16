package com.lunchcatch.campaign.poster.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PosterGenerationPropertiesTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    @DisplayName("채택되지 않은 이미지의 보관 기간이 0 이하면 시작을 거부한다")
    void 보관_기간이_0_이하면_거부한다(long seconds) {
        assertThatThrownBy(() -> properties(Duration.ofSeconds(seconds), 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("image-retention");
    }

    @Test
    @DisplayName("보관 기간이 양수면 받는다")
    void 보관_기간이_양수면_받는다() {
        assertThat(properties(Duration.ofDays(7), 100).imageRetention()).isEqualTo(Duration.ofDays(7));
    }

    @Test
    @DisplayName("보관 기간이 비어 있으면 검증이 막는다")
    void 보관_기간이_비면_검증이_막는다() {
        assertThat(VALIDATOR.validate(properties(null, 100))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -5})
    @DisplayName("한 번에 지우는 개수가 0 이하면 검증이 막는다")
    void 지우는_개수가_0_이하면_검증이_막는다(int batchSize) {
        assertThat(VALIDATOR.validate(properties(Duration.ofDays(7), batchSize))).hasSize(1);
    }

    private PosterGenerationProperties properties(Duration retention, int batchSize) {
        return new PosterGenerationProperties(true, 3, 20, 1, "codex", Duration.ofSeconds(180), 1, 80f,
                Duration.ofMinutes(15), Duration.ofMinutes(1), retention, batchSize);
    }
}
