package com.lunchcatch.owner.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record OwnerEmailCodeVerifyRequest(
        @NotBlank @Email(regexp = "\\p{ASCII}*") @Size(max = 255) String email,
        @NotNull @Pattern(regexp = "[0-9]{6}") String emailCode
) {
    // 두 값이 로그에 남지 않게 한다.
    @Override
    public String toString() {
        return "OwnerEmailCodeVerifyRequest[REDACTED]";
    }
}
