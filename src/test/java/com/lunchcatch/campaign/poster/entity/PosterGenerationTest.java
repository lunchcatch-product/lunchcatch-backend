package com.lunchcatch.campaign.poster.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PosterGenerationTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 12, 11, 0);
    private static final String RESULT_KEY = "campaigns/1/poster/generated/31-1.png";

    @Test
    @DisplayName("요청은 PENDING 으로 시작하고 RUNNING 을 거쳐 SUCCEEDED 로 끝난다")
    void PENDING_에서_RUNNING_을_거쳐_SUCCEEDED_로_간다() {
        PosterGeneration generation = request();

        generation.start(NOW);
        generation.succeed(RESULT_KEY, NOW.plusMinutes(1));

        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
        assertThat(generation.getResultImageKey()).isEqualTo(RESULT_KEY);
        assertThat(generation.getStartedAt()).isEqualTo(NOW);
        assertThat(generation.getFinishedAt()).isEqualTo(NOW.plusMinutes(1));
        assertThat(generation.getErrorCode()).isNull();
    }

    @Test
    @DisplayName("실패로 끝나면 사유 코드를 남긴다")
    void 실패하면_사유_코드를_남긴다() {
        PosterGeneration generation = request();
        generation.start(NOW);

        generation.fail(PosterGenerationFailure.CAMPAIGN_NOT_DRAFT, NOW);

        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.FAILED);
        assertThat(generation.getErrorCode()).isEqualTo("CAMPAIGN-006");
        assertThat(generation.getResultImageKey()).isNull();
    }

    @Test
    @DisplayName("접수하지 않고 거절한 요청은 시작 없이 FAILED 와 사유 코드, 끝난 시각을 갖는다 (임시 결정 #106)")
    void 임시_접수하지_않고_거절할_수_있다() {
        PosterGeneration generation = request();

        generation.reject(PosterGenerationFailure.GENERATION_FAILED, NOW);

        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.FAILED);
        assertThat(generation.getErrorCode()).isEqualTo("POSTER-032");
        assertThat(generation.getStartedAt()).isNull();
        assertThat(generation.getFinishedAt()).isEqualTo(NOW);
        assertThat(generation.getResultImageKey()).isNull();
    }

    @Test
    @DisplayName("PENDING 이 아니면 거절하지 못한다")
    void PENDING_이_아니면_거절하지_못한다() {
        PosterGeneration running = request();
        running.start(NOW);

        assertThatThrownBy(() -> running.reject(PosterGenerationFailure.GENERATION_FAILED, NOW))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("PENDING 이 아니면 시작하지 못하고, RUNNING 이 아니면 끝내지 못한다")
    void 순서를_건너뛰지_못한다() {
        PosterGeneration pending = request();
        assertThatThrownBy(() -> pending.succeed(RESULT_KEY, NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> pending.fail(PosterGenerationFailure.GENERATION_FAILED, NOW))
                .isInstanceOf(IllegalStateException.class);

        pending.start(NOW);
        assertThatThrownBy(() -> pending.start(NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("결과 이미지 키가 비었거나 255자를 넘으면 성공으로 끝내지 못한다")
    void 잘못된_결과_이미지_키를_거부한다() {
        PosterGeneration blank = request();
        blank.start(NOW);
        PosterGeneration tooLong = request();
        tooLong.start(NOW);

        assertThatThrownBy(() -> blank.succeed(" ", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> blank.succeed(null, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tooLong.succeed("k".repeat(256), NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThat(blank.getStatus()).isEqualTo(PosterGenerationStatus.RUNNING);
        tooLong.succeed("k".repeat(255), NOW);
        assertThat(tooLong.getResultImageKey()).hasSize(255);
    }

    @Test
    @DisplayName("사진 키 목록은 넘긴 목록을 바꿔도 따라 바뀌지 않는다")
    void 사진_키_목록을_복사한다() {
        List<String> food = new java.util.ArrayList<>(List.of("a"));
        PosterGeneration generation = PosterGeneration.request(1L, "req", food, List.of("b"), null);

        food.add("c");

        assertThat(generation.getFoodImageKeys()).containsExactly("a");
    }

    @Test
    @DisplayName("요청 식별자가 비었거나 64자를 넘으면 만들지 않는다")
    void 잘못된_요청_식별자를_거부한다() {
        assertThatThrownBy(() -> PosterGeneration.request(1L, " ", List.of("a"), List.of("b"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PosterGeneration.request(1L, "r".repeat(65), List.of("a"), List.of("b"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PosterGeneration.request(1L, "r".repeat(64), List.of("a"), List.of("b"), null).getRequestId())
                .hasSize(64);
    }

    @Test
    @DisplayName("음식 사진은 1장에서 3장, 매장 사진은 1장에서 2장이 아니면 만들지 않는다")
    void 사진_장수가_틀리면_거부한다() {
        assertThatThrownBy(() -> PosterGeneration.request(1L, "req", List.of(), List.of("b"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PosterGeneration.request(1L, "req", List.of("a", "b", "c", "d"), List.of("b"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PosterGeneration.request(1L, "req", List.of("a"), List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PosterGeneration.request(1L, "req", List.of("a"), List.of("b", "c", "d"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PosterGeneration.request(1L, "req", List.of("a", "b", "c"), List.of("d", "e"), null)
                .getVenueImageKeys()).hasSize(2);
    }

    private PosterGeneration request() {
        return PosterGeneration.request(1L, "req", List.of("a"), List.of("b"), "문구");
    }
}
