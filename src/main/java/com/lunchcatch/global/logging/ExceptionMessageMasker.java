package com.lunchcatch.global.logging;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/*
 * 예외 메시지에서 민감한 값을 가린다.
 * 메시지는 정해진 문법이 없어 바디처럼 읽지 못하므로 값이 놓이는 모양을 찾아 가린다.
 */
final class ExceptionMessageMasker {

    private static final String REDACTED = "***REDACTED***";

    private static final Pattern URL_QUERY = Pattern.compile("(https?://[^\\s?\"'<>]+)\\?[^\\s\"'<>]*");

    // 값에 따옴표가 있어도 뒤의 for key 까지 한 값으로 본다. 잘린 메시지는 끝까지 가린다.
    private static final Pattern DUPLICATE_ENTRY = Pattern.compile(
            "(Duplicate entry ').*?(' for key|$)", Pattern.DOTALL);

    private static final Pattern BEARER = Pattern.compile(
            "\\b(Bearer)\\s+[A-Za-z0-9._~+/=-]{8,}", Pattern.CASE_INSENSITIVE);

    private static final Pattern JWT = Pattern.compile("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]*)?");

    private static final Pattern KEY = Pattern.compile("(?<![A-Za-z0-9_-])([A-Za-z0-9_-]++)[\"']?\\s*+[=:]\\s*+");

    // 따옴표가 없는 값은 공백이 들어갈 수 있어 다음 구분자까지 가린다.
    private static final Pattern VALUE = Pattern.compile(
            "\"(?:[^\"\\\\]|\\\\.)*+\"?|'(?:[^'\\\\]|\\\\.)*+'?|[^,;&)\\]}\\r\\n]++", Pattern.DOTALL);

    private final SensitiveKeys keys;

    ExceptionMessageMasker(SensitiveKeys keys) {
        this.keys = keys;
    }

    String mask(String message) {
        if (message == null || message.isBlank()) {
            return message;
        }
        String masked = URL_QUERY.matcher(message).replaceAll("$1?" + Matcher.quoteReplacement(REDACTED));
        masked = DUPLICATE_ENTRY.matcher(masked).replaceAll("$1" + Matcher.quoteReplacement(REDACTED) + "$2");
        masked = maskSensitiveValues(masked);
        masked = BEARER.matcher(masked).replaceAll("$1 " + Matcher.quoteReplacement(REDACTED));
        masked = JWT.matcher(masked).replaceAll(Matcher.quoteReplacement(REDACTED));
        return HttpBodyMasker.maskPatterns(masked);
    }

    private String maskSensitiveValues(String message) {
        StringBuilder masked = new StringBuilder(message.length());
        Matcher key = KEY.matcher(message);
        Matcher value = VALUE.matcher(message);
        int copied = 0;
        int from = 0;
        while (key.find(from)) {
            from = key.end();
            if (keys.matches(key.group(1)) && value.region(from, message.length()).lookingAt()) {
                masked.append(message, copied, from).append(REDACTED);
                copied = value.end();
                from = copied;
            }
        }
        return masked.append(message, copied, message.length()).toString();
    }
}
