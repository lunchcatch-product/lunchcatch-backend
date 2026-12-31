package com.lunchcatch.owner.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record OwnerEmailCodeSendRequest(@NotBlank @Email @Size(max = 255) String email) {
    // 이메일이 로그에 남지 않게 한다.
    @Override
    public String toString() {
        return "OwnerEmailCodeSendRequest[REDACTED]";
    }
}
