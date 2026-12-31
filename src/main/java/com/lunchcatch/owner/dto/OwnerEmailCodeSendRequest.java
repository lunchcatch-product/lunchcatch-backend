package com.lunchcatch.owner.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record OwnerEmailCodeSendRequest(
        // 메일 라이브러리가 ASCII 가 아닌 글자를 다른 글자로 바꿔 보내므로 받지 않는다. 받으면 코드가 남의 메일함으로 간다.
        @NotBlank @Email(regexp = "\\p{ASCII}*") @Size(max = 255) String email
) {
    // 이메일이 로그에 남지 않게 한다.
    @Override
    public String toString() {
        return "OwnerEmailCodeSendRequest[REDACTED]";
    }
}
