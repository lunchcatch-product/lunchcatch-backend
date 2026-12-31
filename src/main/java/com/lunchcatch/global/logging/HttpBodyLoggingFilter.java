package com.lunchcatch.global.logging;

import jakarta.servlet.FilterChain;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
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
 * - 무엇을 어떻게 가릴지는 HttpBodyMasker 와 SensitiveKeys 가 정한다.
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
@EnableConfigurationProperties(SensitiveKeysProperties.class)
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

    // 점주 로그인과 가입은 본문에 비밀번호나 인증코드, 이메일이 있어 상태와 소요 시간만 남긴다.
    private static final String OWNER_AUTH_PATH_PREFIX = "/v1/owner/auth/";
    private static final Set<String> OWNER_SIGNUP_PATHS = Set.of(
            "/v1/owners", "/v1/owners:sendEmailCode", "/v1/owners:verifyEmailCode");

    // (OBS-3-05) 이 목록에 없는 Content-Type은 캐싱/로깅 대상에서 뺀다. 텍스트 계열이 아닌
    // 요청(이미지 업로드 등 multipart/octet-stream)까지 무조건 ContentCachingRequestWrapper로
    // 감싸면, 4xx 응답에서 바이너리를 UTF-8로 억지로 디코드해 깨진 문자를 그대로 로그에 남기게
    // 된다 — 정상 응답이라 실제로는 안 남기는 경우조차 캐싱 자체는 매 요청 일어나는 것도 낭비다.
    private static final List<String> LOGGABLE_CONTENT_TYPE_PREFIXES = List.of(
            "application/json", "text/", "application/x-www-form-urlencoded"
    );

    private final HttpBodyMasker masker;

    public HttpBodyLoggingFilter(SensitiveKeysProperties sensitiveKeys) {
        this.masker = new HttpBodyMasker(new SensitiveKeys(sensitiveKeys));
    }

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

        String reqBody = needsBody ? maskedBody(request.getContentAsByteArray(), request.getContentType()) : "";
        String resBody = needsBody ? maskedBody(response.getContentAsByteArray(), response.getContentType()) : "";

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
        return uri.startsWith(OWNER_AUTH_PATH_PREFIX) || OWNER_SIGNUP_PATHS.contains(uri);
    }

    private String maskedBody(byte[] content, String contentType) {
        if (content == null || content.length == 0) {
            return "";
        }
        // 먼저 가린 뒤 길이를 제한해야 긴 민감 값의 일부가 로그 앞부분에 남지 않는다.
        String body = masker.mask(content, contentType);
        return body.length() > MAX_BODY_LOG_LENGTH
                ? body.substring(0, MAX_BODY_LOG_LENGTH) + "...(truncated)"
                : body;
    }
}
