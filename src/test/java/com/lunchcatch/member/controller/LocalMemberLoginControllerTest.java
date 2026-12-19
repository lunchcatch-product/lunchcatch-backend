package com.lunchcatch.member.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.auth.AuthCookieFactory;
import com.lunchcatch.auth.Role;
import com.lunchcatch.member.service.LocalMemberLoginService;
import com.lunchcatch.member.service.MemberTokenService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseCookie;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class LocalMemberLoginControllerTest {

    private final LocalMemberLoginService login = mock(LocalMemberLoginService.class);
    private final AuthCookieFactory cookies = mock(AuthCookieFactory.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new LocalMemberLoginController(login, cookies)).build();
    }

    @Test
    void 활성_회원이면_로그인_쿠키를_심고_화면으로_돌려보낸다() throws Exception {
        when(login.issueFor(10000003L))
                .thenReturn(Optional.of(new MemberTokenService.TokenPair("access", "refresh", 10000003L)));
        when(cookies.accessTokenCookie("access", Role.MEMBER)).thenReturn(ResponseCookie.from("accessToken", "access").build());
        when(cookies.refreshTokenCookie("refresh", Role.MEMBER, true)).thenReturn(ResponseCookie.from("refreshToken", "refresh").build());

        mvc.perform(get("/v1/local/member-login").param("memberId", "10000003"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/swipe"))
                .andExpect(header().stringValues("Set-Cookie", "accessToken=access", "refreshToken=refresh"));
    }

    @Test
    void 발급할_수_없는_회원이면_404다() throws Exception {
        when(login.issueFor(1L)).thenReturn(Optional.empty());

        mvc.perform(get("/v1/local/member-login").param("memberId", "1")).andExpect(status().isNotFound());
    }

    @Test
    void 같은_사이트의_경로만_따라가고_다른_주소는_기본_화면으로_바꾼다() {
        assertThat(LocalMemberLoginController.sameSitePath("/explore")).isEqualTo("/explore");
        assertThat(LocalMemberLoginController.sameSitePath("https://evil.example")).isEqualTo("/swipe");
        assertThat(LocalMemberLoginController.sameSitePath("//evil.example")).isEqualTo("/swipe");
        assertThat(LocalMemberLoginController.sameSitePath("/\\evil.example")).isEqualTo("/swipe");
    }

    @Test
    void local_프로필에서만_뜬다() {
        assertThat(LocalMemberLoginController.class.getAnnotation(Profile.class).value()).containsExactly("local");
    }
}
