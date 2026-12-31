package com.lunchcatch.owner.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record OwnerFindEmailRequest(
        @NotNull @Pattern(regexp = "[0-9]{10}") String businessRegistrationNumber,
        @NotBlank @Size(max = 100) String representativeName
) {
    // 두 값이 로그에 남지 않게 한다.
    @Override
    public String toString() {
        return "OwnerFindEmailRequest[REDACTED]";
    }
}
