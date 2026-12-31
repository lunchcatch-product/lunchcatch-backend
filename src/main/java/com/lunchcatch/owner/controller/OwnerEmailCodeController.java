package com.lunchcatch.owner.controller;

import com.lunchcatch.global.http.ClientIpResolver;
import com.lunchcatch.global.response.ResponseEnvelope;
import com.lunchcatch.owner.dto.OwnerEmailCodeResponse;
import com.lunchcatch.owner.dto.OwnerEmailCodeSendRequest;
import com.lunchcatch.owner.dto.OwnerEmailCodeVerifyRequest;
import com.lunchcatch.owner.exception.OwnerLimitExceededException;
import com.lunchcatch.owner.service.OwnerEmailCodeService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class OwnerEmailCodeController {
    private final OwnerEmailCodeService service;

    @Operation(summary = "가입용 인증코드 보내기", description = "가입할 이메일로 6자리 인증코드를 보내고 확인할 수 있는 남은 초를 반환합니다.")
    @PostMapping("/v1/owners:sendEmailCode")
    public ResponseEnvelope<OwnerEmailCodeResponse> send(@Valid @RequestBody OwnerEmailCodeSendRequest request,
                                                         HttpServletRequest http) {
        return ResponseEnvelope.success(new OwnerEmailCodeResponse(
                service.send(request.email(), ClientIpResolver.resolve(http))));
    }

    @Operation(summary = "가입용 인증코드 확인", description = "인증코드가 맞으면 회원가입을 마칠 수 있는 남은 초를 반환합니다.")
    @PostMapping("/v1/owners:verifyEmailCode")
    public ResponseEnvelope<OwnerEmailCodeResponse> verify(@Valid @RequestBody OwnerEmailCodeVerifyRequest request) {
        return ResponseEnvelope.success(new OwnerEmailCodeResponse(
                service.verify(request.email(), request.emailCode())));
    }

    // 공통 예외 처리는 Retry-After 에 고정값을 넣으므로 남은 시간을 싣는 이 예외만 여기서 받는다.
    @ExceptionHandler(OwnerLimitExceededException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleLimited(OwnerLimitExceededException e) {
        return ResponseEntity.status(e.getErrorCode().getHttpStatus())
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.getRetryAfterSeconds()))
                .body(ResponseEnvelope.fail(e.getErrorCode()));
    }
}
