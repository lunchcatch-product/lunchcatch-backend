package com.lunchcatch.global.logging;

import jakarta.servlet.FilterChain;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * 요청/응답 바디를 로그로 남기되, 민감정보는 마스킹해서 찍는 필터.
 *
 * - ContentCachingRequestWrapper/ResponseWrapper로 스트림을 감싸서 바디를 다시 읽을 수 있게 만든다
 *   (서블릿 InputStream/OutputStream은 원래 한 번만 읽고 버려짐).
 * - password/token/phone/address류 "키"는 값을 통째로 REDACTED 처리(자유 형식 텍스트라 부분 마스킹이
 *   애매해서), email/전화번호는 키 이름과 무관하게 본문 전체에서 패턴으로 찾아 부분 마스킹(catch-all).
 * - 정상 응답(2xx/3xx)은 상태코드+소요시간만 INFO로 남기고, 에러 응답(4xx/5xx)만 바디까지 남긴다
 *   (로그 볼륨 관리). DEBUG 레벨이면 정상 응답도 바디까지 남긴다 — logAccess() 참고.
 * - 다만 AccessLogSignal 이 붙은 요청은 4xx/5xx 여도 DEBUG로 내린다 — 선착순의 소진/혼잡처럼
 *   정상 운영에서 예상되는 답이라, 그 규모가 곧 로그 규모가 되는 것을 막는다.
 * - 응답은 반드시 copyBodyToResponse()로 실제 클라이언트에게 흘려보내야 한다 — 안 하면 빈 응답이 나감.
 * - 바이너리(이미지 업로드 등)나 SSE처럼 긴 스트리밍 응답은 본문 로깅 대상에서 제외.
 *
 * MdcLoggingFilter(HIGHEST_PRECEDENCE)보다 뒤에 실행되게 순서를 한 칸 늦췄다 — trace_id가 먼저 MDC에 박혀 있어야
 * 이 필터가 남기는 로그도 같은 trace_id로 묶인다.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class HttpBodyLoggingFilter extends OncePerRequestFilter {

    private static final int MAX_BODY_LOG_LENGTH = 2000;

    // ContentCachingRequestWrapper가 실제로 메모리에 캐싱해둘 최대 바이트 수. MAX_BODY_LOG_LENGTH(문자 수
    // 기준 자르기)보다 넉넉하게 잡는다 — UTF-8에서 한글 등 멀티바이트 문자는 1자당 최대 3바이트라,
    // 바이트 기준 캐시 한도를 문자 수랑 똑같이 잡으면 로그로 남기기도 전에 글자가 중간에 잘릴 수 있다.
    private static final int MAX_BODY_CACHE_BYTES = 8192;

    private static final List<String> EXCLUDED_PATH_PREFIXES = List.of(
            "/notifications/stream", // SSE 등 스트리밍 응답은 캐싱하면 안 됨
            "/v1/admin/auth/", // 관리자 로그인 본문은 비밀번호를 포함하므로 캐싱과 로깅에서 제외한다.
            "/v1/admin/admins" // 초기 비밀번호를 포함하므로 요청/응답 본문 로깅 제외
    );

    // 점주 로그인과 가입은 본문에 비밀번호가 있어 상태와 소요 시간만 남긴다.
    private static final String OWNER_AUTH_PATH_PREFIX = "/v1/owner/auth/";
    private static final String OWNER_SIGNUP_PATH = "/v1/owners";

    // (OBS-3-05) 이 목록에 없는 Content-Type은 캐싱/로깅 대상에서 뺀다. 텍스트 계열이 아닌
    // 요청(이미지 업로드 등 multipart/octet-stream)까지 무조건 ContentCachingRequestWrapper로
    // 감싸면, 4xx 응답에서 바이너리를 UTF-8로 억지로 디코드해 깨진 문자를 그대로 로그에 남기게
    // 된다 — 정상 응답이라 실제로는 안 남기는 경우조차 캐싱 자체는 매 요청 일어나는 것도 낭비다.
    private static final List<String> LOGGABLE_CONTENT_TYPE_PREFIXES = List.of(
            "application/json", "text/", "application/x-www-form-urlencoded"
    );

    /*
     * "password":"1234" 나 "refreshToken": "eyJ..." 같은 키와 값 쌍의 값을 통째로 가린다.
     *
     * 자유 형식 텍스트라 부분 마스킹이 애매한 것들을 함께 넣는다. 전화번호와 주소, 이름이 그렇다.
     * authorizationCode 와 state, nonce 도 넣는다. 로그인 실패는 흔한 4xx 경로라 이 필드가
     * 빠지면 WARN 로그에 카카오 인가 코드가 상시 평문으로 남는다. 카카오 sub 는 인증 정책이
     * 아니라 개인정보 정책이 평문 보관을 막는 값이다.
     *
     * 좌표를 넣는 이유는 개인정보 정책이다. 노출 로그와 접속 기록에는 소수점 3자리로 반올림한
     * 값만 남기기로 했는데, 요청 바디가 그대로 로그에 찍히면 그 정책이 로그 쪽에서 뚫린다.
     *
     * 도로명 주소와 위치 별칭을 넣는 이유도 같다. 회원이 저장한 위치는 집이나 회사 같은 실제 장소라
     * 좌표와 같은 급의 개인정보이고, address 는 키 이름이 정확히 같을 때만 걸려서 roadAddress 는
     * 따로 적어야 잡힌다. 점주가 가게를 등록할 때 보내는 roadAddress 도 함께 가려지지만, 요청 바디
     * 로그에서 가게 주소를 못 보는 불편이 회원 위치가 새는 위험보다 작다.
     *
     * 관리자 비밀번호 변경 바디의 currentPassword 와 newPassword 는 password 와 키 이름이 정확히
     * 달라서 따로 적어야 잡힌다. 대표자명과 기기 식별자 fid 도 개인정보라 같이 가린다. 카카오 회원번호
     * (providerUserId, kakaoUserId, 연결 끊기 웹훅의 user_id)와 결제 키 paymentKey 는 값이 새면
     * 계정이나 결제 건을 특정할 수 있어 넣는다.
     *
     * 사업자등록번호는 증빙 서류와 같은 급으로 다룬다. 닉네임은 넣지 않는다. 본인이 정하는
     * 공개 표시용 값이라 개인정보로 볼 근거가 약하다.
     *
     * 정규식은 키까지만 찾고 값의 끝은 jsonValueEnd() 가 찾는다. 값을 정규식으로 읽으면 이스케이프한
     * 따옴표, 숫자, 닫히지 않은 문자열에서 값이 로그에 남는다.
     */
    private static final Pattern SENSITIVE_JSON_KEY = Pattern.compile(
            "(?i)\"(?:password|accessToken|refreshToken|token|qrToken|secret|authorization|idToken|clientSecret"
                    + "|phone|address|roadAddress|locationNickname|name|sub|businessRegistrationNumber|businessNumber"
                    + "|lat|lng|latitude|longitude"
                    + "|initialPassword|currentPassword|newPassword|representativeName|fid"
                    + "|providerUserId|kakaoUserId|user_id|paymentKey"
                    + "|authorizationCode|state|nonce|couponPin)\"\\s*:\\s*");

    // (OBS-3-04/SEC-4-02) application/x-www-form-urlencoded 바디("password=1234&token=eyJ...")는
    // 위 JSON 전용 패턴("key":"value")에 안 걸려서 그대로 새어나갔다 — 로그인 폼 등 form-urlencoded로
    // 오는 요청의 민감 키도 동일한 키 목록으로 잡아서 "key=" 뒤 값(다음 "&" 전까지) 전체를 REDACTED 처리한다.
    // SENSITIVE_JSON_KEY와 같은 키 목록을 쓴다. 인코딩만 다를 뿐 같은 값이 새면 위험도가 같다.
    private static final Pattern SENSITIVE_FORM_FIELD = Pattern.compile(
            "(?i)((?:^|&)(?:password|accessToken|refreshToken|token|qrToken|secret|authorization|idToken|clientSecret"
                    + "|phone|address|roadAddress|locationNickname|name|sub|businessRegistrationNumber|businessNumber"
                    + "|lat|lng|latitude|longitude"
                    + "|initialPassword|currentPassword|newPassword|representativeName|fid"
                    + "|providerUserId|kakaoUserId|user_id|paymentKey"
                    + "|authorizationCode|state|nonce|couponPin)=)([^&]*)");

    // 위 키-값 패턴에 안 걸린 이메일/전화번호도 한 번 더 잡아서 부분 마스킹(키 이름이 다르거나
    // 문자열 안에 섞여 나오는 경우 대비 catch-all).
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");

    private static final Pattern PHONE_PATTERN = Pattern.compile("01[016789]-?\\d{3,4}-?\\d{4}");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (EXCLUDED_PATH_PREFIXES.stream().anyMatch(uri::startsWith)) {
            return true;
        }
        String contentType = request.getContentType();
        // GET/DELETE처럼 바디가 없는 요청은 contentType이 null이다 — 감쌀 필요는 있지만(응답
        // 바디는 여전히 로깅 대상) 바이너리 위험이 없어 그대로 통과시킨다. 값이 있는데 텍스트
        // 계열이 아니면(이미지 업로드 등) 이 필터를 건너뛴다.
        return contentType != null
                && LOGGABLE_CONTENT_TYPE_PREFIXES.stream().noneMatch(contentType::startsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        String key = HttpBodyLoggingFilter.class.getName();
        ContentCachingRequestWrapper wrappedRequest = (ContentCachingRequestWrapper) request.getAttribute(key + ".request");
        ContentCachingResponseWrapper wrappedResponse = (ContentCachingResponseWrapper) request.getAttribute(key + ".response");
        if (wrappedRequest == null) {
            wrappedRequest = new ContentCachingRequestWrapper(request, MAX_BODY_CACHE_BYTES);
            wrappedResponse = new ContentCachingResponseWrapper(response);
            request.setAttribute(key + ".request", wrappedRequest);
            request.setAttribute(key + ".response", wrappedResponse);
            request.setAttribute(key + ".start", System.currentTimeMillis());
        }
        try {
            filterChain.doFilter(wrappedRequest, wrappedResponse);
        } catch (IOException | ServletException | RuntimeException | Error error) {
            try {
                finishDispatch(request, wrappedRequest, wrappedResponse, key);
            } catch (IOException | RuntimeException finishError) {
                if (finishError != error) {
                    error.addSuppressed(finishError);
                }
            }
            throw error;
        }
        finishDispatch(request, wrappedRequest, wrappedResponse, key);
    }

    private void finishDispatch(HttpServletRequest request, ContentCachingRequestWrapper wrappedRequest,
            ContentCachingResponseWrapper wrappedResponse, String key) throws IOException {
        long start = (long) request.getAttribute(key + ".start");
        AtomicBoolean logged = (AtomicBoolean) request.getAttribute(key + ".logged");
        if (request.isAsyncStarted() && !isAsyncDispatch(request)) {
            if (logged == null) {
                logged = new AtomicBoolean();
                request.setAttribute(key + ".logged", logged);
            }
            AsyncAccessLog listener = new AsyncAccessLog(wrappedResponse, start, logged);
            try {
                request.getAsyncContext().addListener(listener);
            } catch (IllegalStateException alreadyCompleted) {
                listener.logUnfinished();
            }
        } else if (!request.isAsyncStarted() && (logged == null || logged.compareAndSet(false, true))) {
            logAccess(wrappedRequest, wrappedResponse, System.currentTimeMillis() - start);
            try {
                wrappedResponse.copyBodyToResponse();
            } catch (IOException error) {
                log.warn("event=HTTP_RESPONSE_WRITE_FAILED durationMs={} exceptionType={}",
                        System.currentTimeMillis() - start, error.getClass().getSimpleName());
                throw error;
            }
        }
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    // 최종 디스패치를 거치지 못한 요청만 본문 없이 기록한다.
    private static final class AsyncAccessLog implements AsyncListener {
        private final ContentCachingResponseWrapper response;
        private final long start;
        private final AtomicBoolean logged;
        private final Map<String, String> context = MDC.getCopyOfContextMap();
        private volatile String reason = "ASYNC_COMPLETED_WITHOUT_DISPATCH";

        private AsyncAccessLog(ContentCachingResponseWrapper response, long start, AtomicBoolean logged) {
            this.response = response;
            this.start = start;
            this.logged = logged;
        }

        @Override
        public void onComplete(AsyncEvent event) {
            logUnfinished();
        }

        @Override
        public void onTimeout(AsyncEvent event) {
            reason = "ASYNC_TIMEOUT";
        }

        @Override
        public void onError(AsyncEvent event) {
            reason = "ASYNC_ERROR";
        }

        @Override
        public void onStartAsync(AsyncEvent event) {
            event.getAsyncContext().addListener(this);
        }

        private void logUnfinished() {
            if (!logged.compareAndSet(false, true)) {
                return;
            }
            Map<String, String> previous = MDC.getCopyOfContextMap();
            try {
                if (context == null) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(context);
                }
                log.warn("event=HTTP_ACCESS httpStatus={} durationMs={} reason={}",
                        response.getStatus(), System.currentTimeMillis() - start, reason);
            } finally {
                if (previous == null) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(previous);
                }
            }
        }
    }

    /**
     * 정상 응답(2xx/3xx)은 상태코드+소요시간만 INFO로 남긴다 — 매 요청마다 바디를 통째로 남기면
     * 운영 환경에서 로그 볼륨이 감당이 안 된다. 에러 응답(4xx/5xx)은 원인 파악이 중요해서 바디까지
     * 남기되, GlobalExceptionHandler의 "4xx=WARN, 5xx=ERROR" 관례를 그대로 따른다.
     *
     * 정상 응답이라도 DEBUG 레벨이 켜져 있으면 바디까지 남긴다 — 운영 중 특정 순간만 원인을
     * 자세히 봐야 할 때 `/actuator/loggers`로 이 로거만 즉시 DEBUG로 올리면 재배포 없이 바디를
     * 볼 수 있게 하기 위함이다(DEBUG를 계속 켜둔 채로 잊으면 다시 로그 폭탄이 되니 임시 디버깅
     * 용도로만 쓸 것 — 상시 DEBUG 운영은 이 메서드를 만든 취지에 어긋난다).
     */
    private void logAccess(ContentCachingRequestWrapper request, ContentCachingResponseWrapper response, long durationMs) {
        int status = response.getStatus();
        /*
         * 예외를 다루는 쪽이 "이건 예상된 답" 이라고 남겨 둔 요청은 상태 코드를 안 따른다.
         *
         * 이 필터는 상태 코드밖에 못 보는데, 선착순의 소진과 혼잡은 4xx/5xx 이면서 정상 운영에서
         * 나오는 답이다. 그대로 두면 재고 1만짜리 이벤트 한 번이 만 줄을 남기고 그 줄마다 바디를
         * 싣는다. 세는 일은 coupon_issue_results_total 이 더 정확히 한다.
         */
        boolean expected = AccessLogSignal.isExpected(request);
        boolean needsBody = !isOwnerCredentialPath(request.getRequestURI())
                && ((status >= 400 && !expected) || log.isDebugEnabled());

        String reqBody = needsBody ? maskedBody(request.getContentAsByteArray()) : "";
        String resBody = needsBody ? maskedBody(response.getContentAsByteArray()) : "";

        if (expected) {
            if (log.isDebugEnabled()) {
                log.debug("event=HTTP_ACCESS status={} durationMs={} reqBody=\"{}\" resBody=\"{}\"",
                        status, durationMs, reqBody, resBody);
            }
        } else if (status >= 500) {
            log.error("event=HTTP_ACCESS status={} durationMs={} reqBody=\"{}\" resBody=\"{}\"",
                    status, durationMs, reqBody, resBody);
        } else if (status >= 400) {
            log.warn("event=HTTP_ACCESS status={} durationMs={} reqBody=\"{}\" resBody=\"{}\"",
                    status, durationMs, reqBody, resBody);
        } else if (log.isDebugEnabled()) {
            log.debug("event=HTTP_ACCESS status={} durationMs={} reqBody=\"{}\" resBody=\"{}\"",
                    status, durationMs, reqBody, resBody);
        } else if (log.isInfoEnabled()) {
            log.info("event=HTTP_ACCESS status={} durationMs={}", status, durationMs);
        }
    }

    private boolean isOwnerCredentialPath(String uri) {
        return uri.startsWith(OWNER_AUTH_PATH_PREFIX) || uri.equals(OWNER_SIGNUP_PATH);
    }

    private String maskedBody(byte[] content) {
        if (content == null || content.length == 0) {
            return "";
        }
        // 먼저 가린 뒤 길이를 제한해야 긴 민감 값의 일부가 로그 앞부분에 남지 않는다.
        String body = mask(new String(content, StandardCharsets.UTF_8));
        return body.length() > MAX_BODY_LOG_LENGTH
                ? body.substring(0, MAX_BODY_LOG_LENGTH) + "...(truncated)"
                : body;
    }

    private String mask(String body) {
        if (body.isBlank()) {
            return body;
        }
        String masked = maskJsonFields(body);
        // group(1)="&key=" 또는 "key="(구분자+키+등호), group(2)=값. JSON 패턴과 별개로 폼 인코딩
        // 바디에도 동일하게 적용 — 두 패턴은 문법이 달라 서로 겹쳐 매치되지 않는다.
        masked = SENSITIVE_FORM_FIELD.matcher(masked).replaceAll(
                mr -> mr.group(1) + PiiMasker.redact(mr.group(2)));
        masked = maskPattern(masked, EMAIL_PATTERN, PiiMasker::maskEmail);
        masked = maskPattern(masked, PHONE_PATTERN, PiiMasker::maskPhone);
        return masked;
    }

    private String maskJsonFields(String body) {
        Matcher matcher = SENSITIVE_JSON_KEY.matcher(body);
        StringBuilder sb = new StringBuilder();
        int copied = 0;
        while (matcher.find(copied)) {
            int valueStart = matcher.end();
            int valueEnd = jsonValueEnd(body, valueStart);
            String value = body.substring(valueStart, valueEnd);
            String stripped = value.strip();
            // 빈 값과 null 은 그대로 둬야 "값이 있는데 가렸다" 는 오해가 없다.
            boolean absent = stripped.isEmpty() || stripped.equals("\"\"") || stripped.equals("null");
            sb.append(body, copied, valueStart)
                    .append(absent ? value : "\"" + PiiMasker.redact(value) + "\"");
            copied = valueEnd;
        }
        return sb.append(body, copied, body.length()).toString();
    }

    /*
     * 값 바깥의 쉼표나 닫는 괄호가 나오는 자리를 값의 끝으로 본다.
     * 그런 자리가 없으면 깨졌거나 캐시 상한에서 잘린 본문이라, 본문의 끝까지를 값으로 본다.
     */
    private int jsonValueEnd(String body, int start) {
        int depth = 0;
        boolean inString = false;
        for (int i = start; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (depth == 0 && (c == ',' || c == '}' || c == ']')) {
                return i;
            } else if (c == '}' || c == ']') {
                depth--;
            }
        }
        return body.length();
    }

    private String maskPattern(String body, Pattern pattern, UnaryOperator<String> masker) {
        Matcher matcher = pattern.matcher(body);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(masker.apply(matcher.group())));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
