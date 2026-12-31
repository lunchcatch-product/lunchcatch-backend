package com.lunchcatch.owner.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.global.exception.GlobalExceptionHandler;
import com.lunchcatch.owner.dto.OwnerEmailCodeSendRequest;
import com.lunchcatch.owner.dto.OwnerEmailCodeVerifyRequest;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerLimitExceededException;
import com.lunchcatch.owner.service.OwnerEmailCodeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class OwnerEmailCodeControllerTest {
    private static final String EMAIL = "owner@example.com";

    private final OwnerEmailCodeService service = mock(OwnerEmailCodeService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new OwnerEmailCodeController(service))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void 보내기와_확인은_남은_초를_준다() throws Exception {
        when(service.send(EMAIL, "127.0.0.1")).thenReturn(300L);
        when(service.verify(EMAIL, "012345")).thenReturn(1800L);

        call("send", "{\"email\":\"owner@example.com\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresInSeconds").value(300));
        call("verify", "{\"email\":\"owner@example.com\",\"emailCode\":\"012345\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresInSeconds").value(1800));
    }

    @Test
    void 발송_횟수를_넘으면_남은_초를_Retry_After로_준다() throws Exception {
        when(service.send(EMAIL, "127.0.0.1")).thenThrow(new OwnerLimitExceededException(OwnerErrorCode.EMAIL_CODE_SEND_LIMITED, 123));

        call("send", "{\"email\":\"owner@example.com\"}").andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "123"))
                .andExpect(jsonPath("$.code").value("OWNER-007"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"email\":\"bad\"}", "{\"email\":\" \"}",
            "{\"email\":\"šam@example.com\"}", "{\"email\":\"홍길동@example.com\"}", "{\"email\":\"owner@한글.kr\"}"})
    void 보낼_이메일이_잘못되면_400이다(String body) throws Exception {
        call("send", body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("COMMON-002"));
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"\"", "\"12345\"", "\"1234567\"", "\"12345a\"", "\"１２３４５６\""})
    void 코드가_숫자_6자리가_아니면_400이다(String code) throws Exception {
        call("verify", "{\"email\":\"owner@example.com\",\"emailCode\":" + code + "}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("COMMON-002"));
        verifyNoInteractions(service);
    }

    @Test
    void 확인할_이메일에_ASCII가_아닌_글자가_있으면_400이다() throws Exception {
        call("verify", "{\"email\":\"šam@example.com\",\"emailCode\":\"012345\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("COMMON-002"));
        verifyNoInteractions(service);
    }

    @Test
    void 요청을_문자열로_바꿔도_이메일과_코드가_드러나지_않는다() {
        assertThat(new OwnerEmailCodeSendRequest(EMAIL).toString()).doesNotContain(EMAIL);
        assertThat(new OwnerEmailCodeVerifyRequest(EMAIL, "012345").toString()).doesNotContain(EMAIL, "012345");
    }

    private ResultActions call(String action, String body) throws Exception {
        return mvc.perform(post("/v1/owners:" + action + "EmailCode")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
