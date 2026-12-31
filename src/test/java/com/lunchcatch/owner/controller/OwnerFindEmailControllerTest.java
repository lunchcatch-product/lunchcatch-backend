package com.lunchcatch.owner.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.global.exception.GlobalExceptionHandler;
import com.lunchcatch.owner.dto.OwnerFindEmailRequest;
import com.lunchcatch.owner.dto.OwnerFindEmailResponse;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerLimitExceededException;
import com.lunchcatch.owner.service.OwnerFindEmailService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class OwnerFindEmailControllerTest {
    private static final String BODY = "{\"businessRegistrationNumber\":\"1234567890\",\"representativeName\":\"홍길동\"}";

    private final OwnerFindEmailService service = mock(OwnerFindEmailService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new OwnerFindEmailController(service))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void 찾은_계정을_공통_응답으로_준다() throws Exception {
        when(service.findEmail(any())).thenReturn(new OwnerFindEmailResponse(
                List.of(new OwnerFindEmailResponse.Account("ho***@example.com", false))));

        findEmail(BODY).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("SUCCESS"))
                .andExpect(jsonPath("$.data.accounts[0].email").value("ho***@example.com"))
                .andExpect(jsonPath("$.data.accounts[0].canLogin").value(false));
    }

    @Test
    void 횟수를_넘으면_남은_초를_Retry_After로_준다() throws Exception {
        when(service.findEmail(any())).thenThrow(new OwnerLimitExceededException(OwnerErrorCode.FIND_EMAIL_LIMITED, 123));

        findEmail(BODY).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "123"))
                .andExpect(jsonPath("$.code").value("OWNER-004"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"businessRegistrationNumber\":\"123-45-67890\",\"representativeName\":\"홍길동\"}",
            "{\"businessRegistrationNumber\":\"1234567890\",\"representativeName\":\" \"}"})
    void 입력_오류는_400이며_서비스를_호출하지_않는다(String body) throws Exception {
        findEmail(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("COMMON-002"));

        verifyNoInteractions(service);
    }

    @Test
    void 요청을_문자열로_바꿔도_입력한_값이_드러나지_않는다() {
        assertThat(new OwnerFindEmailRequest("1234567890", "홍길동").toString())
                .doesNotContain("1234567890", "홍길동");
    }

    private ResultActions findEmail(String body) throws Exception {
        return mvc.perform(post("/v1/owners:findEmail").contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
