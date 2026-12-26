package com.lunchcatch.coupon.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

@Schema(description = "매장에서 입력한 핀으로 쿠폰 사용을 요청한다.")
public record CouponRedeemRequest(
        @Schema(description = "캠페인의 숫자 4자리 핀이다. 0으로 시작할 수 있어 문자열로 보낸다.", example = "0482",
                requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull @Pattern(regexp = "[0-9]{4}") String couponPin
) {
}
