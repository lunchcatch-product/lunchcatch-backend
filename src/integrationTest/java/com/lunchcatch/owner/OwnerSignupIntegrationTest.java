package com.lunchcatch.owner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerException;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

// 인증코드를 받아 확인하고 가입하기까지를 HTTP 로 본다.
class OwnerSignupIntegrationTest extends AbstractOwnerIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired StringRedisTemplate redis;
    @Autowired JavaMailSenderImpl javaMailSender;

    private final String email = UUID.randomUUID() + "@example.com";

    @BeforeEach
    void setUp() {
        doNothing().when(mailSender).send(anyString(), anyString(), anyString());
    }

    @Test
    void 받은_코드를_확인하고_가입하면_그_코드는_다시_쓸_수_없다() throws Exception {
        send().andExpect(status().isOk()).andExpect(jsonPath("$.data.expiresInSeconds").value(300));
        String code = sentCode();
        verifyCode(code).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresInSeconds").value(matchesSeconds(1800)));

        signup(code).andExpect(status().isCreated()).andExpect(jsonPath("$.data.email").value(email));

        assertThat(owners.existsByEmail(email)).isTrue();
        verifyCode(code).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OWNER-006"));
        send().andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OWNER-001"));
    }

    // DB 는 š 와 s 를 같은 글자로 보므로 받으면 남의 이메일을 먼저 차지할 수 있다.
    @Test
    void ASCII가_아닌_글자가_든_이메일로는_가입하지_못한다() throws Exception {
        call("", "{\"email\":\"š" + email + "\",\"password\":\"password12\",\"emailCode\":\"012345\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("COMMON-002"));
    }

    @Test
    void 코드를_받지_않았거나_틀리면_가입되지_않는다() throws Exception {
        signup("000000").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OWNER-006"));

        send();
        signup(wrong(sentCode())).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OWNER-005"));

        assertThat(owners.existsByEmail(email)).isFalse();
    }

    @Test
    void 확인과_가입에서_합쳐_다섯_번_틀리면_맞는_코드로도_가입되지_않는다() throws Exception {
        send();
        String code = sentCode();
        for (int i = 0; i < 4; i++) {
            verifyCode(wrong(code)).andExpect(jsonPath("$.code").value("OWNER-005"));
        }
        signup(wrong(code)).andExpect(jsonPath("$.code").value("OWNER-006"));

        signup(code).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OWNER-006"));
        assertThat(owners.existsByEmail(email)).isFalse();
    }

    @Test
    void 한_시간에_다섯_번을_넘게_요청하면_남은_초와_함께_거절한다() throws Exception {
        for (int i = 0; i < 5; i++) {
            send().andExpect(status().isOk());
        }

        send().andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("OWNER-007"))
                .andExpect(header().string("Retry-After", matchesPattern("35[0-9]{2}|3600")));
    }

    @Test
    void 같은_IP는_이메일을_바꿔도_하루_열_번까지만_보낸다() throws Exception {
        String ip = randomIp();
        for (int i = 0; i < 10; i++) {
            // 분당 10회인 IP 제한과 따로 보려고 그 카운터를 비운다.
            redis.delete("authRateLimit:" + ip);
            call(":sendEmailCode", "{\"email\":\"" + i + email + "\"}", ip).andExpect(status().isOk());
        }

        redis.delete("authRateLimit:" + ip);
        call(":sendEmailCode", "{\"email\":\"" + email + "\"}", ip).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("OWNER-007"))
                .andExpect(header().string("Retry-After", matchesPattern("86[34][0-9]{2}")));
        // 거절한 요청은 횟수에 남지 않는다.
        assertThat(redis.opsForValue().get("owner:emailCodeSendCount:ip:" + ip)).isEqualTo("10");
    }

    @Test
    void 메일이_나가지_않은_요청은_IP의_하루_횟수에_남지_않는다() throws Exception {
        String ip = randomIp();
        doThrow(new OwnerException(OwnerErrorCode.EMAIL_CODE_UNAVAILABLE))
                .when(mailSender).send(anyString(), anyString(), anyString());
        for (int i = 0; i < 11; i++) {
            redis.delete("authRateLimit:" + ip);
            call(":sendEmailCode", "{\"email\":\"" + i + email + "\"}", ip).andExpect(status().isServiceUnavailable());
        }

        doNothing().when(mailSender).send(anyString(), anyString(), anyString());
        redis.delete("authRateLimit:" + ip);
        call(":sendEmailCode", "{\"email\":\"" + email + "\"}", ip).andExpect(status().isOk());
    }

    // 실제로 읽은 설정에서 본다. 이름을 잘못 적으면 조용히 무시된다.
    @Test
    void 메일_서버의_종료_응답을_기다리지_않는다() {
        assertThat(javaMailSender.getJavaMailProperties()).containsEntry("mail.smtp.quitwait", "false");
    }

    @Test
    void 다시_받기가_실패해도_이미_받은_코드로_가입한다() throws Exception {
        send();
        String code = sentCode();
        doThrow(new OwnerException(OwnerErrorCode.EMAIL_CODE_UNAVAILABLE))
                .when(mailSender).send(anyString(), anyString(), anyString());
        send().andExpect(status().isServiceUnavailable());

        signup(code).andExpect(status().isCreated());
    }

    @Test
    void 메일을_보내지_못하면_503이고_그_코드로는_가입되지_않는다() throws Exception {
        doThrow(new OwnerException(OwnerErrorCode.EMAIL_CODE_UNAVAILABLE))
                .when(mailSender).send(anyString(), anyString(), anyString());

        send().andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("OWNER-008"));

        signup(sentCode()).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OWNER-006"));
    }

    @Test
    void Redis_장애로_코드를_읽지_못하면_503이고_가입되지_않는다() throws Exception {
        send();
        doThrow(new RedisConnectionFailureException("down"))
                .when(emailCodes).verify(anyString(), anyString(), anyInt(), any());

        signup(sentCode()).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("OWNER-008"));

        assertThat(owners.existsByEmail(email)).isFalse();
    }

    private ResultActions send() throws Exception {
        return call(":sendEmailCode", "{\"email\":\"" + email + "\"}");
    }

    private ResultActions verifyCode(String code) throws Exception {
        return call(":verifyEmailCode", "{\"email\":\"" + email + "\",\"emailCode\":\"" + code + "\"}");
    }

    private ResultActions signup(String code) throws Exception {
        return call("", "{\"email\":\"" + email + "\",\"password\":\"password12\",\"emailCode\":\"" + code + "\"}");
    }

    // IP 마다 분당 10회 제한에 걸리지 않게 요청마다 IP 를 바꾼다.
    private ResultActions call(String action, String body) throws Exception {
        return call(action, body, randomIp());
    }

    private ResultActions call(String action, String body, String ip) throws Exception {
        return mvc.perform(post("/v1/owners" + action).contentType(MediaType.APPLICATION_JSON).content(body)
                .with(request -> {
                    request.setRemoteAddr(ip);
                    return request;
                }));
    }

    private static String randomIp() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        return "10.%d.%d.%d".formatted(random.nextInt(256), random.nextInt(256), random.nextInt(256));
    }

    private String sentCode() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(mailSender, atLeastOnce()).send(eq(email), anyString(), text.capture());
        Matcher matcher = Pattern.compile("\\b\\d{6}\\b").matcher(text.getValue());
        assertThat(matcher.find()).isTrue();
        return matcher.group();
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    // 요청을 처리하는 동안 1초가 지날 수 있다.
    private static org.hamcrest.Matcher<Integer> matchesSeconds(int seconds) {
        return org.hamcrest.Matchers.allOf(org.hamcrest.Matchers.greaterThan(seconds - 5),
                org.hamcrest.Matchers.lessThanOrEqualTo(seconds));
    }
}
