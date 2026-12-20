package com.lunchcatch.campaign.poster.dto;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

// 문구 검사기가 긴 입력을 받지 않게 요청에서 문구 길이를 자른다. 컨트롤러까지 올리지 않고 검증기만 돌린다.
class PosterGenerationRequestValidationTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();

    @AfterAll
    static void closeFactory() {
        FACTORY.close();
    }

    @Test
    @DisplayName("문구는 100자까지 받고 101자부터 거부한다")
    void 문구는_100자까지_받는다() {
        assertThat(VALIDATOR.validate(request("가".repeat(100)))).isEmpty();
        assertThat(VALIDATOR.validate(request("가".repeat(101)))).hasSize(1);
    }

    @Test
    @DisplayName("문구는 없어도 된다")
    void 문구는_없어도_된다() {
        assertThat(VALIDATOR.validate(request(null))).isEmpty();
    }

    private PosterGenerationRequest request(String prompt) {
        return new PosterGenerationRequest("req-1", List.of("food"), List.of("venue"), prompt);
    }
}
