package com.lunchcatch.global.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class HttpBodyMaskerTest {

    private static final String JSON = "application/json";
    private static final String FORM = "application/x-www-form-urlencoded;charset=UTF-8";
    private static final String MASKED = "***REDACTED***";

    private final HttpBodyMasker masker = new HttpBodyMasker(
            new SensitiveKeys(SensitiveKeysFixture.fromApplicationYml()));

    private String mask(String body, String contentType) {
        return masker.mask(body.getBytes(StandardCharsets.UTF_8), contentType);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"password\":\"ab\\\"SECRET\"}",
            "{\"password\":\"ab\\\\\\\"SECRET\"}",
            "{\"password\":9876543210}",
            "{\"password\":true}",
            "{\"password\":[\"a]\",\"SECRET\"]}",
            "{\"password\":{\"value\":\"a}\",\"other\":\"SECRET\"}}",
            "{\"pass\\u0077ord\":\"SECRET\"}"
    })
    void 민감_키의_값은_자료형과_관계없이_가린다(String body) {
        assertThat(mask(body, JSON)).isEqualTo("{\"password\":\"" + MASKED + "\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"password\":\"SECRET",
            "{\"password\":\"SECRET\\",
            "{\"password\":\"ab\"SECRET\"}",
            "{\"password\":\"ab\",SECRET\"}",
            "{\"password\":SECRET}",
            "{\"password\":\"line\nSECRET\"}",
            "{\"count\":1}{\"password\":\"SECRET\"}",
            "password=SECRET"
    })
    void 읽지_못한_JSON은_전체를_가린다(String body) {
        assertThat(mask(body, JSON)).isEqualTo(HttpBodyMasker.UNPARSEABLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"newPassword", "resetToken", "refresh_token", "client-secret", "homeAddress", "KAKAO_USER_ID"})
    void 접미사와_표기가_다른_키도_가린다(String key) {
        assertThat(mask("{\"" + key + "\":\"SECRET\"}", JSON)).isEqualTo("{\"" + key + "\":\"" + MASKED + "\"}");
    }

    @Test
    void 안쪽_객체와_배열의_민감_키도_가리고_나머지는_남긴다() {
        assertThat(mask("{\"items\":[{\"phone\":\"SECRET\",\"count\":7}],\"storeName\":\"한식당\",\"nickname\":\"맛집\"}", JSON))
                .isEqualTo("{\"items\":[{\"phone\":\"" + MASKED + "\",\"count\":7}],\"storeName\":\"한식당\",\"nickname\":\"맛집\"}");
    }

    @Test
    void 빈_값과_null은_그대로_둔다() {
        String body = "{\"password\":\"\",\"token\":null}";

        assertThat(mask(body, JSON)).isEqualTo(body);
    }

    @Test
    void 민감하지_않은_키의_이메일과_전화번호는_일부를_가린다() {
        assertThat(mask("{\"memo\":\"abcdef@test.com 01012345678\"}", JSON))
                .isEqualTo("{\"memo\":\"ab****@test.com 010****5678\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "application/problem+json"})
    void JSON_모양이면_Content_Type이_달라도_키로_가린다(String contentType) {
        assertThat(mask(" {\"password\":\"SECRET\"}", contentType)).doesNotContain("SECRET").contains(MASKED);
    }

    @Test
    void Content_Type이_없어도_JSON_모양이면_키로_가린다() {
        assertThat(mask("[{\"password\":\"SECRET\"}]", null)).isEqualTo("[{\"password\":\"" + MASKED + "\"}]");
    }

    @Test
    void 폼은_키와_값을_풀어서_가린다() {
        assertThat(mask("to%6ben=SECRET&password=&memo=abcdef%40test.com%0Afake", FORM))
                .isEqualTo("token=" + MASKED + "&password=&memo=ab****@test.com fake");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {FORM, "text/plain", "text/html"})
    void JSON이_아니면_Content_Type과_관계없이_폼처럼_키로_가린다(String contentType) {
        assertThat(mask("memo=1&password=SECRET", contentType)).isEqualTo("memo=1&password=" + MASKED);
    }

    @Test
    void 줄이_나뉜_텍스트의_민감_키도_가린다() {
        assertThat(mask("memo\npassword=SECRET\nSECRET", "text/plain")).isEqualTo("memo password=" + MASKED);
    }

    @ParameterizedTest
    @ValueSource(strings = {FORM, "text/plain"})
    void 풀지_못한_바디는_전체를_가린다(String contentType) {
        assertThat(mask("memo=1&password=SECRET%4", contentType)).isEqualTo(HttpBodyMasker.UNPARSEABLE);
    }
}
