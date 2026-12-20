package com.lunchcatch.campaign.poster.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record PosterGenerationRequest(
        @Schema(description = "클라이언트가 만드는 요청 식별자입니다. 같은 값으로 다시 보내면 처음 만든 생성 요청을 돌려줍니다.")
        @NotBlank @Size(max = 64) String requestId,

        @Schema(description = "prepareUpload로 받아 업로드까지 마친 음식 사진의 객체 키입니다. 1장에서 3장까지입니다.")
        @NotNull List<@NotBlank @Size(max = 1024) String> foodImageKeys,

        @Schema(description = "prepareUpload로 받아 업로드까지 마친 매장 사진의 객체 키입니다. 1장에서 2장까지입니다.")
        @NotNull List<@NotBlank @Size(max = 1024) String> venueImageKeys,

        @Schema(description = "원하는 분위기나 색을 적는 문구입니다. 가게명, 할인, 시간은 서버가 넣습니다.",
                example = "따뜻한 가을 느낌, 주황색 위주", maxLength = 100)
        @Size(max = 100) String prompt
) {
}
