package com.lunchcatch.campaign.poster.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PosterGenerationTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 12, 11, 0);

    @Test
    @DisplayName("요청은 PENDING 으로 시작하고 RUNNING 을 거쳐 SUCCEEDED 로 끝난다")
    void PENDING_에서_RUNNING_을_거쳐_SUCCEEDED_로_간다() {
        PosterGeneration generation = request();

        generation.start(NOW);
        generation.succeed(NOW.plusMinutes(1));

        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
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
    }

    @Test
    @DisplayName("PENDING 이 아니면 시작하지 못하고, RUNNING 이 아니면 끝내지 못한다")
    void 순서를_건너뛰지_못한다() {
        PosterGeneration pending = request();
        assertThatThrownBy(() -> pending.succeed(NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> pending.fail(PosterGenerationFailure.GENERATION_FAILED, NOW))
                .isInstanceOf(IllegalStateException.class);

        pending.start(NOW);
        assertThatThrownBy(() -> pending.start(NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("사진 키 목록은 넘긴 목록을 바꿔도 따라 바뀌지 않는다")
    void 사진_키_목록을_복사한다() {
        List<String> food = new java.util.ArrayList<>(List.of("a"));
        PosterGeneration generation = PosterGeneration.request(1L, "req", food, List.of("b"), null);

        food.add("c");

        assertThat(generation.getFoodImageKeys()).containsExactly("a");
    }

    private PosterGeneration request() {
        return PosterGeneration.request(1L, "req", List.of("a"), List.of("b"), "문구");
    }
}
