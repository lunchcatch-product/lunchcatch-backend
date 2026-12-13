package com.lunchcatch.campaign.poster.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record OwnerPosterResponse(
        @Schema(description = "포스터 ID입니다.", example = "1")
        Long posterId,

        @Schema(description = "이 포스터가 속한 캠페인 ID입니다.", example = "10")
        Long campaignId,

        @Schema(description = "목록 검색과 정렬용 제목입니다. 생성할 때의 가게명입니다.")
        String title,

        @Schema(description = "슬롯이 전부 채워진 완성 HTML입니다.")
        String html,

        @Schema(description = "슬롯별 현재 값입니다. 편집 화면이 HTML 을 파싱하지 않고 입력칸을 채우는 데 씁니다.")
        PosterSlotsResponse slots
) {
}
