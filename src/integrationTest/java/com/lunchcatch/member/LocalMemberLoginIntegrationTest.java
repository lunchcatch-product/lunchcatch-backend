package com.lunchcatch.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.member.entity.Member;
import com.lunchcatch.member.repository.MemberRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/*
 * 로컬 로그인 입구를 보안 체인까지 실제로 태운다. 이 입구는 local 프로필에서만 뜨므로 그 프로필을 더해 컨텍스트를 띄운다.
 * base.enabled 는 공통 기반이 꺼 두어 기본 세계 시드는 들어가지 않는다.
 */
@ActiveProfiles("local")
class LocalMemberLoginIntegrationTest extends AbstractMemberIntegrationTest {

    private static final String PATH = "/v1/local/member-login";

    @Autowired MockMvc mvc;
    @Autowired MemberRepository members;
    @Autowired Clock clock;

    private Long memberId;

    @AfterEach
    void clean() {
        if (memberId != null) {
            members.deleteById(memberId);
        }
    }

    private Member saveMember() {
        Member member = members.saveAndFlush(Member.create(UUID.randomUUID().toString(), "로컬 로그인", null));
        memberId = member.getId();
        return member;
    }

    @Test
    void 같은_PC_에서_활성_회원_번호로_부르면_로그인_쿠키를_받고_그_쿠키로_내_정보를_읽는다() throws Exception {
        Member member = saveMember();

        MockHttpServletResponse response = mvc.perform(get(PATH).param("memberId", String.valueOf(member.getId())))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/swipe"))
                .andReturn().getResponse();

        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE))
                .anySatisfy(value -> assertThat(value).startsWith("accessToken=").contains("HttpOnly"))
                .anySatisfy(value -> assertThat(value).startsWith("refreshToken=").contains("HttpOnly"));
        mvc.perform(get("/v1/members/me").cookie(response.getCookie("accessToken")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.memberId").value(member.getId()));
    }

    @Test
    void 같은_PC_밖에서_온_요청은_쿠키를_주지_않고_403이다() throws Exception {
        Member member = saveMember();

        mvc.perform(get(PATH).param("memberId", String.valueOf(member.getId()))
                        .with(request -> {
                            request.setRemoteAddr("192.168.0.5");
                            return request;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void 프록시_표시_헤더가_붙은_요청은_연결이_loopback_이어도_쿠키를_주지_않고_403이다() throws Exception {
        Member member = saveMember();

        mvc.perform(get(PATH).param("memberId", String.valueOf(member.getId()))
                        .header("X-Forwarded-For", "127.0.0.1"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void 활성이_아닌_회원은_쿠키를_주지_않고_404다() throws Exception {
        Member member = saveMember();
        member.withdraw(LocalDateTime.now(clock));
        members.saveAndFlush(member);

        mvc.perform(get(PATH).param("memberId", String.valueOf(member.getId())))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void 없는_회원_번호는_쿠키를_주지_않고_404다() throws Exception {
        mvc.perform(get(PATH).param("memberId", "999999999"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }
}
