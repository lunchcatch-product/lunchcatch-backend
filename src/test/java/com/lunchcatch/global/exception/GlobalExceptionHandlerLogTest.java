package com.lunchcatch.global.exception;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.Pattern;
import java.time.DayOfWeek;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// 예외 메시지에 들어간 입력값이 로그 문장에 남지 않고, 원인을 찾을 단서는 남는지 본다.
class GlobalExceptionHandlerLogTest {

    private static final String INPUT = "TAILLEAK";

    private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    @Test
    void 컨트롤러_파라미터의_검증_실패는_파라미터_이름만_남긴다() throws Exception {
        // given
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new SearchController()).setControllerAdvice(handler).build();

        // when
        int status = mvc.perform(MockMvcRequestBuilders.get("/search").param("keyword", INPUT))
                .andReturn().getResponse().getStatus();

        // then
        assertThat(status).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(message()).isEqualTo("invalid parameter. exceptionType=HandlerMethodValidationException"
                + " parameters=[SearchController.search.keyword]");
    }

    @Test
    void 제약_위반은_필드_이름만_남긴다() {
        // given
        ConstraintViolationException failure;
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            failure = new ConstraintViolationException(factory.getValidator().validate(new Search(INPUT)));
        }

        // when
        handler.handleConstraintViolation(failure);

        // then
        assertThat(message()).isEqualTo("invalid parameter. exceptionType=ConstraintViolationException"
                + " parameters=[Search.keyword]");
    }

    @Test
    void 잘못된_인자는_메시지_대신_종류와_우리_코드의_위치를_남긴다() {
        // when
        try {
            DayOfWeek.valueOf(INPUT);
        } catch (IllegalArgumentException e) {
            handler.handleIllegalArgument(e);
        }

        // then
        assertThat(message())
                .startsWith("invalid argument. exceptionType=IllegalArgumentException"
                        + " origin=com.lunchcatch.global.exception.GlobalExceptionHandlerLogTest.")
                .doesNotContain(INPUT);
    }

    private String message() {
        assertThat(logs.list).hasSize(1);
        return logs.list.getFirst().getFormattedMessage();
    }

    record Search(@Pattern(regexp = "[a-z]+", message = "틀린 값: ${validatedValue}") String keyword) {
    }

    @RestController
    static class SearchController {

        @GetMapping("/search")
        String search(@RequestParam("keyword")
                      @Pattern(regexp = "[a-z]+", message = "틀린 값: ${validatedValue}") String keyword) {
            return keyword;
        }
    }
}
