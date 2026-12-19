package com.lunchcatch.member.controller;

import com.lunchcatch.auth.AuthCookieFactory;
import com.lunchcatch.auth.Role;
import com.lunchcatch.member.service.LocalMemberLoginService;
import com.lunchcatch.member.service.MemberTokenService;
import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/*
 * 로컬에서 카카오 없이 회원 앱에 들어가게 하는 입구다. 회원 번호를 받아 그 회원의 로그인 쿠키를 심고 화면으로 돌려보낸다.
 * 회원 로그인은 카카오뿐인데 로컬에는 카카오 앱 키가 없어 로그인 화면에서 막히기 때문이다.
 * 누구나 어느 회원으로든 들어갈 수 있으므로 local 프로필에서만 뜬다. 그 밖의 프로필에는 이 경로를 만드는 빈이 없다.
 */
@Hidden
@RestController
@Profile("local")
@RequiredArgsConstructor
public class LocalMemberLoginController {

    static final String PATH = "/v1/local/member-login";
    private static final String DEFAULT_NEXT = "/swipe";

    private final LocalMemberLoginService localMemberLoginService;
    private final AuthCookieFactory authCookieFactory;

    @GetMapping(PATH)
    public ResponseEntity<Void> login(
            @RequestParam long memberId, @RequestParam(defaultValue = DEFAULT_NEXT) String next) {
        MemberTokenService.TokenPair tokens = localMemberLoginService.issueFor(memberId).orElse(null);
        if (tokens == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, sameSitePath(next))
                .header(HttpHeaders.SET_COOKIE,
                        authCookieFactory.accessTokenCookie(tokens.accessToken(), Role.MEMBER).toString())
                .header(HttpHeaders.SET_COOKIE,
                        authCookieFactory.refreshTokenCookie(tokens.refreshToken(), Role.MEMBER, true).toString())
                .build();
    }

    // 같은 사이트의 경로만 따라간다. 다른 주소로 보내는 값은 기본 화면으로 바꾼다
    static String sameSitePath(String next) {
        boolean isSamePath = next.startsWith("/") && !next.startsWith("//") && !next.contains("\\");
        return isSamePath ? next : DEFAULT_NEXT;
    }
}
