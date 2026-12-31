package com.lunchcatch.global.exception;

import com.lunchcatch.global.logging.AccessLogSignal;
import com.lunchcatch.global.logging.FailureLogDetails;
import com.lunchcatch.global.response.ResponseEnvelope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.stream.Collectors;

/*
 * Controller 경계까지 전파된 예외를 공통의 HTTP 응답으로 변환한다.
 * 예측 가능한 비즈니스 예외는 자기 ErrorCode 가 정한 상태와 문구를 그대로 쓴다.
 * 예측 못한 예외는 내부 상세를 감추고 공통 500 응답으로 바꾼다.
 * 응답에 담기는 문구는 언제나 ErrorCode 에서 나온다. 여기서 문장을 지어내지 않는다.
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /*
     * 재시도까지 기다릴 초. 선착순처럼 몰리는 경로에서 곧바로 되돌아오는 것을 늦춘다.
     *
     * 503 에는 이 값이 맞다. 잠시 뒤면 되는 상태라 "곧 다시" 가 답이다.
     *
     * 429 에는 모자란다. api-spec/api-spec.md 가 "다시 요청할 수 있을 때까지 남은 초" 를
     * 요구하는데, 그 값은 윈도우를 들고 있는 쪽만 안다. 속도 제한을 거는 쪽이 직접 헤더를
     * 넣어야 한다. AuthRateLimitFilter 가 카운터의 남은 수명으로 그렇게 한다. 여기 값은
     * 그것이 없을 때의 최소값일 뿐이다.
     */
    private static final int RETRY_AFTER_SECONDS = 1;

    /**
     * 도메인이 스스로 정의한 실패다. 상태와 문구를 {@code ErrorCode} 에 맡긴다.
     *
     * <p><b>스택 트레이스를 찍지 않는다.</b> 정책 위반은 코드가 어디서 났는지가 아니라 무엇이
     * 걸렸는지가 정보이고, 그 코드는 이미 이 한 줄에 있다.
     *
     * <p>찍으면 몰리는 경로에서 그것 자체가 장애가 된다. 2026-08-30 부하 시험에서 혼잡
     * 24,000건이 저마다 스택 트레이스를 들고 로그 큐(1024)를 채웠고, 큐가 차자 요청 스레드가
     * 거기서 막혔다. ALB 가 연결 오류 11,590건과 504 13,374건을 냈다.
     *
     * <p><b>예상된 답은 아예 안 남긴다.</b> 선착순의 소진과 혼잡이 그렇다. 남기면 그 규모가 곧
     * 로그 규모가 되는데, 세는 일은 {@code coupon_issue_results_total} 이 더 정확히 한다.
     * 접근 로그도 함께 내려야 효과가 있어 {@link AccessLogSignal} 로 그 사실을 넘긴다.
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleBusiness(BusinessException e, HttpServletRequest request) {
        ErrorCode errorCode = e.getErrorCode();
        if (errorCode.isExpectedTraffic()) {
            AccessLogSignal.markExpected(request);
            log.debug("business exception. code={}", errorCode.getCode());
        } else if (errorCode.getHttpStatus().is5xxServerError()) {
            // 필터가 따르는 "4xx=WARN, 5xx=ERROR" 를 여기서도 맞춘다. 전에는 상태와 무관하게 WARN 이었다
            log.error("business exception. code={}", errorCode.getCode());
        } else {
            log.warn("business exception. code={}", errorCode.getCode());
        }
        return toResponse(errorCode);
    }

    /*
     * 요청 본문의 Bean Validation 실패다. MethodArgumentNotValidException 이 BindException 을 상속해 함께 걸린다.
     * 어느 필드가 왜 틀렸는지는 로그에만 남기고 응답에는 넣지 않는다.
     * 거절된 값 자체는 비밀번호처럼 남기면 안 되는 것이 섞이므로 필드명과 사유만 찍는다.
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleBind(BindException e) {
        String fields = e.getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining(", "));
        log.warn("invalid body. fields=[{}]", fields);
        return toResponse(CommonErrorCode.INVALID_INPUT);
    }

    // 경로 변수와 쿼리 파라미터의 검증 실패다. 메시지에 거절된 값이 들어갈 수 있어 어느 파라미터인지만 남긴다.
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleConstraintViolation(ConstraintViolationException e) {
        return invalidParameter(e, e.getConstraintViolations().stream()
                .map(violation -> violation.getRootBeanClass().getSimpleName() + "." + violation.getPropertyPath())
                .sorted()
                .toList());
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleMethodValidation(HandlerMethodValidationException e) {
        String method = e.getMethod().getDeclaringClass().getSimpleName() + "." + e.getMethod().getName();
        return invalidParameter(e, e.getParameterValidationResults().stream()
                .map(result -> method + "." + result.getMethodParameter().getParameterName())
                .toList());
    }

    private ResponseEntity<ResponseEnvelope<Void>> invalidParameter(Exception e, List<String> parameters) {
        log.warn("invalid parameter. exceptionType={} parameters={}", e.getClass().getSimpleName(), parameters);
        return toResponse(CommonErrorCode.INVALID_INPUT);
    }

    /*
     * 도메인 엔티티가 자기 불변식을 스스로 지키려고 던지는 방어적 검증 실패다 (예: Category.validateName).
     * @Valid 가 먼저 걸러내는 경로가 대부분이지만, 그걸 우회해 여기까지 오는 경우를 위한 두 번째 방어선이다.
     * 메시지에 입력값이 들어갈 수 있어 예외 종류와 우리 코드에서 난 위치만 남긴다.
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleIllegalArgument(IllegalArgumentException e) {
        log.warn("invalid argument. exceptionType={} origin={}",
                e.getClass().getSimpleName(), FailureLogDetails.applicationOrigin(e));
        return toResponse(CommonErrorCode.INVALID_INPUT);
    }

    /*
     * 요청을 읽는 단계에서 깨진 것이라 검증까지 가지 못한 경우다.
     * 본문이 JSON 이 아니거나, 타입이 맞지 않거나, 필수 파라미터가 빠졌다.
     * 이름이 없거나 인코딩이 깨진 파라미터는 톰캣이 InvalidParameterException 으로 알린다.
     */
    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            InvalidParameterException.class
    })
    public ResponseEntity<ResponseEnvelope<Void>> handleMalformedRequest(Exception e) {
        // 파싱 예외 메시지에는 로그인 요청의 비밀번호가 포함될 수 있어 예외 종류만 기록한다.
        log.warn("malformed request. exceptionType={}", e.getClass().getSimpleName());
        return toResponse(CommonErrorCode.MALFORMED_REQUEST);
    }

    /*
     * 인증과 인가 실패는 여기서 다루지 않는다. auth.exception.AuthExceptionHandler 가
     * AUTH-005 과 AUTH-006 로 답한다(docs/api-spec/auth-api-spec.md 의 접근 제어).
     *
     * 그 둘은 두 곳에서 난다. @PreAuthorize 같은 메서드 보안과, 토큰을 검사하는 보안 필터다.
     * @RestControllerAdvice 는 디스패처 서블릿 안에서만 도는데 필터는 그 바깥이라 원래
     * advice 까지 오지 않는다. ApiSecurityDefaults 가 그것을 MVC 예외 처리로 다시 넘기므로
     * 둘 다 advice 로 모인다.
     *
     * 이 파일에 두면 global -> auth 의존이 생겨 설계 문서 1.1절의 방향이 뒤집힌다.
     * 덕분에 이 파일은 Spring Security 를 아예 모른다.
     */

    // 매핑된 핸들러가 없는 경로이며, 리소스를 못 찾은 것과 다르다
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleNoResource(NoResourceFoundException e) {
        log.warn("endpoint not found. path={}", e.getResourcePath());
        return toResponse(CommonErrorCode.ENDPOINT_NOT_FOUND);
    }

    // 경로는 있으나 HTTP 메서드가 다르다
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException e) {
        log.warn("method not allowed. method={}", e.getMethod());
        return toResponse(CommonErrorCode.METHOD_NOT_ALLOWED);
    }

    // 업로드 크기 상한 초과
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleContentTooLarge(MaxUploadSizeExceededException e) {
        log.warn("content too large. maxBytes={}", e.getMaxUploadSize());
        return toResponse(CommonErrorCode.CONTENT_TOO_LARGE);
    }

    // Content-Type 을 처리할 수 없다
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException e) {
        log.warn("unsupported media type. contentType={}", e.getContentType());
        return toResponse(CommonErrorCode.UNSUPPORTED_MEDIA_TYPE);
    }

    /*
     * 위 어디에도 걸리지 않은 예외다. 여기 도달했다는 것 자체가 예상하지 못했다는 뜻이라 스택을 남긴다.
     * 응답에는 예외 종류도 메시지도 싣지 않는다. 내부 구조의 단서가 되기 때문이다 (API-7-04).
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ResponseEnvelope<Void>> handleUnexpected(Exception e, HttpServletRequest request) {
        log.error("unhandled exception. method={}, uri={}", request.getMethod(), request.getRequestURI(), e);
        return toResponse(CommonErrorCode.INTERNAL_ERROR);
    }

    private ResponseEntity<ResponseEnvelope<Void>> toResponse(ErrorCode errorCode) {
        HttpStatus status = errorCode.getHttpStatus();
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);

        /*
         * 잠시 뒤면 되는 상태에는 언제 다시 오라는 값을 붙인다.
         * 도메인 지식이 아니라 상태 코드가 정하는 것이라 여기에 둔다. 이것이 없으면 클라이언트가
         * 곧바로 다시 눌러, 몰려서 못 받은 요청이 다시 몰리는 원인이 된다.
         */
        if (status == HttpStatus.SERVICE_UNAVAILABLE || status == HttpStatus.TOO_MANY_REQUESTS) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(RETRY_AFTER_SECONDS));
        }
        return builder.body(ResponseEnvelope.fail(errorCode));
    }
}
