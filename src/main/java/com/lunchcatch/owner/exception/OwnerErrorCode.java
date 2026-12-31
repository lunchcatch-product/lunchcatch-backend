package com.lunchcatch.owner.exception;

import com.lunchcatch.global.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum OwnerErrorCode implements ErrorCode {
    EMAIL_ALREADY_EXISTS(HttpStatus.CONFLICT, "OWNER-001", "이미 사용 중인 이메일입니다."),
    STATUS_NOT_ALLOWED(HttpStatus.FORBIDDEN, "OWNER-002", "현재 점주 상태에서는 요청한 기능을 사용할 수 없습니다."),
    ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "OWNER-003", "입력한 정보와 일치하는 계정이 없습니다."),
    FIND_EMAIL_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "OWNER-004", "아이디 찾기 횟수를 초과했습니다. 잠시 후 다시 시도해 주세요."),
    EMAIL_CODE_MISMATCHED(HttpStatus.BAD_REQUEST, "OWNER-005", "인증코드가 맞지 않습니다."),
    EMAIL_CODE_EXPIRED(HttpStatus.BAD_REQUEST, "OWNER-006", "인증코드를 다시 받아 주세요."),
    EMAIL_CODE_SEND_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "OWNER-007", "인증코드를 너무 많이 요청했습니다. 잠시 후 다시 시도해 주세요."),
    EMAIL_CODE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "OWNER-008", "인증코드를 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.");

    private final HttpStatus httpStatus;
    private final String code;
    private final String message;
}