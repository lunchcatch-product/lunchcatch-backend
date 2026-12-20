package com.lunchcatch.campaign.poster.dto;

import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.entity.PosterGenerationStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/*
 * 생성 요청과 상태 조회가 함께 쓴다.
 * 생성 요청 응답의 errorCode 와 finishedAt 은 같은 requestId 로 다시 보냈을 때만 값이 있을 수 있다.
 */
public record PosterGenerationResponse(
        @Schema(description = "생성 요청 ID입니다.", example = "7")
        Long generationId,

        @Schema(description = "캠페인 ID입니다.", example = "10")
        Long campaignId,

        @Schema(description = "생성 상태입니다. PENDING, RUNNING, SUCCEEDED, FAILED 중 하나입니다.")
        PosterGenerationStatus status,

        @Schema(description = "FAILED 일 때 실패한 이유의 오류 코드입니다. 그 밖에는 null 입니다.", example = "POSTER-032")
        String errorCode,

        @Schema(description = "요청을 받은 시각입니다.")
        OffsetDateTime requestedAt,

        @Schema(description = "성공이나 실패로 끝난 시각입니다. 끝나지 않았으면 null 입니다.")
        OffsetDateTime finishedAt
) {

    public static PosterGenerationResponse from(PosterGeneration generation, ZoneId zone) {
        return new PosterGenerationResponse(
                generation.getId(),
                generation.getCampaignId(),
                generation.getStatus(),
                generation.getErrorCode(),
                generation.getCreatedAt().atZone(zone).toOffsetDateTime(),
                generation.getFinishedAt() == null ? null : generation.getFinishedAt().atZone(zone).toOffsetDateTime());
    }
}
