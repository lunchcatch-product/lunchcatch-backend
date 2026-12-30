package com.lunchcatch.owner.controller;

import com.lunchcatch.global.response.ResponseEnvelope;
import com.lunchcatch.owner.dto.OwnerFindEmailRequest;
import com.lunchcatch.owner.dto.OwnerFindEmailResponse;
import com.lunchcatch.owner.service.OwnerFindEmailService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class OwnerFindEmailController {
    private final OwnerFindEmailService service;

    @Operation(summary = "점주 아이디 찾기", description = "사업자등록번호와 대표자명이 모두 맞는 계정의 가린 이메일과 로그인 가능 여부를 반환합니다.")
    @PostMapping("/v1/owners:findEmail")
    public ResponseEnvelope<OwnerFindEmailResponse> findEmail(@Valid @RequestBody OwnerFindEmailRequest request) {
        return ResponseEnvelope.success(service.findEmail(request));
    }
}
