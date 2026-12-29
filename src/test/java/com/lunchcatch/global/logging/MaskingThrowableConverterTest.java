package com.lunchcatch.global.logging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.ConsoleAppender;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hibernate.engine.jdbc.spi.SQLExceptionLogging;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// logback-spring.xml 의 운영 설정을 그대로 읽어 최종 JSON 을 본다. 설정에서 변환기를 빼면 실패한다.
class MaskingThrowableConverterTest {

    private static final String SECRET = "TAILLEAK";

    private final LoggerContext context = new LoggerContext();
    private ConsoleAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        // 스프링 부트가 운영에서 넣어 주는 값이다.
        context.putObject(Environment.class.getName(), environment);
        context.setMDCAdapter(new LogbackMDCAdapter());

        String xml = new ClassPathResource("logback-spring.xml").getContentAsString(StandardCharsets.UTF_8);
        Matcher prod = Pattern.compile("<springProfile name=\"prod\">(.*?)</springProfile>", Pattern.DOTALL).matcher(xml);
        assertThat(prod.find()).isTrue();
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(new ByteArrayInputStream(
                ("<configuration>" + prod.group(1) + "</configuration>").getBytes(StandardCharsets.UTF_8)));

        AsyncAppender async = (AsyncAppender) context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("ASYNC_JSON");
        appender = (ConsoleAppender<ILoggingEvent>) async.getAppender("JSON_CONSOLE");
    }

    @AfterEach
    void tearDown() {
        context.stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "400 Bad Request from GET https://kauth.kakao.com/oauth/token?code=TAILLEAK",
            "Duplicate entry 'TAILLEAK' for key 'member.uk_provider'",
            "Duplicate entry 'it's TAILLEAK' for key 'member.uk_provider'",
            "Duplicate entry 'TAILLEAK",
            "password=TAILLEAK",
            "{\"password\":\"abc\\\"TAILLEAK\"}",
            "{\"password\":\"TAILLEAK",
            "Foo[address=서울시 강남구 TAILLEAK, id=1]",
            "rejected refresh_token: TAILLEAK",
            "http://localhost:8080 kakaoUserId=TAILLEAK",
            "Authorization header Bearer abcdefgh.TAILLEAK",
            "invalid jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.TAILLEAK",
            "이미 가입한 이메일입니다: TAILLEAK@test.com",
            "user@test.com%TAILLEAK@test.com"
    })
    void 예외_메시지의_민감한_값을_가린다(String message) {
        // when
        String log = encode(new IllegalStateException(message));

        // then
        assertThat(log).contains("IllegalStateException").doesNotContain(SECRET);
    }

    @Test
    void 원인_예외와_억제된_예외의_메시지도_가린다() {
        // given
        Exception failure = new IllegalStateException("password=" + SECRET,
                new IllegalArgumentException("token=" + SECRET));
        failure.addSuppressed(new RuntimeException("closed", new RuntimeException("secret=" + SECRET)));

        // when
        String log = encode(failure);

        // then
        assertThat(log).contains("IllegalStateException", "IllegalArgumentException", "Suppressed", "closed")
                .doesNotContain(SECRET);
    }

    @Test
    void 휴대폰_번호는_일부만_남긴다() {
        assertThat(encode(new IllegalStateException("번호 010-1234-5678"))).contains("010****5678");
    }

    @Test
    void 민감하지_않은_메시지와_스택은_그대로_남긴다() {
        // when
        String stack = stackTrace(new IllegalStateException(
                "campaignId=42 nickname=점심왕 url=https://api.tosspayments.com/v1/payments status=500"));

        // then
        assertThat(stack)
                .contains("campaignId=42 nickname=점심왕 url=https://api.tosspayments.com/v1/payments status=500")
                .contains("MaskingThrowableConverterTest.java:");
    }

    @Test
    void 메시지가_길이_제한을_넘어도_가리고_끝난다() {
        assertThat(encode(new IllegalStateException("x".repeat(8_185) + " token=" + SECRET))).doesNotContain(SECRET);
    }

    @Test
    void 메시지가_없는_예외도_남긴다() {
        assertThat(stackTrace(new IllegalStateException())).contains("IllegalStateException");
    }

    // 로거 이름은 Hibernate 의 상수를 쓴다. 이름이 바뀌면 설정이 듣지 않는 것을 여기서 잡는다.
    @Test
    void Hibernate_가_SQL_오류_문장을_직접_남기지_않는다() {
        assertThat(context.getLogger(SQLExceptionLogging.ERROR_NAME).isErrorEnabled()).isFalse();
    }

    @Test
    void 예외가_없는_로그는_스택을_남기지_않는다() {
        assertThat(JsonMapper.shared().readTree(encode(null)).has("stack_trace")).isFalse();
    }

    private String stackTrace(Throwable failure) {
        JsonNode log = JsonMapper.shared().readTree(encode(failure));
        return log.get("stack_trace").stringValue();
    }

    private String encode(Throwable failure) {
        LoggingEvent event = new LoggingEvent("fqcn", context.getLogger("com.lunchcatch.Example"), Level.ERROR,
                "unhandled exception.", failure, null);
        return new String(appender.getEncoder().encode(event), StandardCharsets.UTF_8);
    }
}
