package com.lunchcatch.global.logging;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/*
 * 요청과 응답의 바디를 로그에 남길 수 있게 가린다.
 * JSON 과 폼은 문법대로 읽어 민감 키의 값을 통째로 가린다. 읽지 못한 바디는 어디까지가 민감한 값인지 알 수 없어 전체를 가린다.
 * 이메일과 휴대폰 번호는 키와 관계없이 바디 전체에서 찾아 일부를 가린다.
 */
final class HttpBodyMasker {

    static final String UNPARSEABLE = "***UNPARSEABLE_BODY_REDACTED***";

    // 응답 직렬화 설정이 바뀌어도 마스킹이 달라지지 않게 매퍼 빈을 쓰지 않는다.
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");

    private static final Pattern PHONE_PATTERN = Pattern.compile("01[016789]-?\\d{3,4}-?\\d{4}");

    private final SensitiveKeys keys;

    HttpBodyMasker(SensitiveKeys keys) {
        this.keys = keys;
    }

    String mask(byte[] content, String contentType) {
        String body = new String(content, StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return body;
        }
        if (isJson(contentType, body)) {
            return maskJson(body);
        }
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            return maskForm(body);
        }
        return maskPatterns(body);
    }

    // Content-Type 이 없거나 text/plain 이어도 바디가 JSON 모양이면 키로 가려야 한다.
    private static boolean isJson(String contentType, String body) {
        String stripped = body.stripLeading();
        return (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json"))
                || stripped.startsWith("{") || stripped.startsWith("[");
    }

    private String maskJson(String body) {
        try {
            JsonNode root = MAPPER.readTree(body);
            redactSensitiveValues(root);
            return maskPatterns(MAPPER.writeValueAsString(root));
        } catch (JacksonException e) {
            return UNPARSEABLE;
        }
    }

    private void redactSensitiveValues(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (String name : List.copyOf(object.propertyNames())) {
                JsonNode value = object.get(name);
                if (!keys.matches(name)) {
                    redactSensitiveValues(value);
                } else if (!isAbsent(value)) {
                    object.put(name, PiiMasker.redact(value.toString()));
                }
            }
        } else {
            node.forEach(this::redactSensitiveValues);
        }
    }

    // 빈 값과 null 은 그대로 둬야 값이 있는데 가렸다는 오해가 없다.
    private static boolean isAbsent(JsonNode value) {
        return value.isNull() || (value.isString() && value.stringValue().isEmpty());
    }

    private String maskForm(String body) {
        try {
            return maskPatterns(Arrays.stream(body.split("&"))
                    .map(this::maskFormField)
                    .collect(Collectors.joining("&")));
        } catch (IllegalArgumentException e) {
            return UNPARSEABLE;
        }
    }

    private String maskFormField(String field) {
        int separator = field.indexOf('=');
        if (separator < 0) {
            return decode(field);
        }
        String key = decode(field.substring(0, separator));
        String value = decode(field.substring(separator + 1));
        return key + "=" + (keys.matches(key) ? PiiMasker.redact(value) : value);
    }

    // 푼 값에 줄바꿈이 있으면 없던 로그 줄이 생기므로 제어 문자를 공백으로 바꾼다.
    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8).replaceAll("\\p{Cntrl}", " ");
    }

    private static String maskPatterns(String body) {
        String masked = replace(body, EMAIL_PATTERN, PiiMasker::maskEmail);
        return replace(masked, PHONE_PATTERN, PiiMasker::maskPhone);
    }

    private static String replace(String body, Pattern pattern, UnaryOperator<String> masker) {
        return pattern.matcher(body).replaceAll(
                match -> Matcher.quoteReplacement(masker.apply(match.group())));
    }
}
