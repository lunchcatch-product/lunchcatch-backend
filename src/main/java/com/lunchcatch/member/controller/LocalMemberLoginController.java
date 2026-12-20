package com.lunchcatch.member.controller;

import com.lunchcatch.auth.AuthCookieFactory;
import com.lunchcatch.auth.Role;
import com.lunchcatch.global.http.ClientIpResolver;
import com.lunchcatch.member.service.LocalMemberLoginService;
import com.lunchcatch.member.service.MemberTokenService;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/*
 * 로컬에서 카카오 없이 회원 앱에 들어가게 하는 입구다. 회원 번호를 받아 그 회원의 로그인 쿠키를 심고 정해 둔 화면으로 돌려보낸다. 돌아갈 주소를 요청에서 받지 않는다.
 * 회원 로그인은 카카오뿐인데 로컬에는 카카오 앱 키가 없어 로그인 화면에서 막히기 때문이다.
 * 누구나 어느 회원으로든 들어갈 수 있으므로 local 프로필에서만 뜨고, 그 서버를 띄운 PC 자신(loopback)에서 온 요청만 받는다.
 * 같은 네트워크의 다른 기기가 개발 서버의 포트로 이 경로를 불러 회원 쿠키를 받지 못하게 한다. 그 밖의 프로필에는 이 경로를 만드는 빈이 없다.
 */
@Hidden
@RestController
@Profile("local")
@RequiredArgsConstructor
public class LocalMemberLoginController {

    static final String PATH = "/v1/local/member-login";
    private static final String HOME = "/swipe";

    private final LocalMemberLoginService localMemberLoginService;
    private final AuthCookieFactory authCookieFactory;

    @GetMapping(PATH)
    public ResponseEntity<Void> login(@RequestParam long memberId, HttpServletRequest request) {
        if (!isCalledFromThisPc(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        MemberTokenService.TokenPair tokens = localMemberLoginService.issueFor(memberId).orElse(null);
        if (tokens == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, HOME)
                .header(HttpHeaders.SET_COOKIE,
                        authCookieFactory.accessTokenCookie(tokens.accessToken(), Role.MEMBER).toString())
                .header(HttpHeaders.SET_COOKIE,
                        authCookieFactory.refreshTokenCookie(tokens.refreshToken(), Role.MEMBER, true).toString())
                .build();
    }

    /*
     * 로컬에는 ALB 가 없어 프록시 표시 헤더가 붙은 요청은 호출자가 꾸민 것이다. 그런 요청은 거절하고,
     * 남은 요청은 공유 해석기가 돌려주는 연결의 상대 주소가 loopback 일 때만 받는다. 숫자 주소라 이름 조회가 일어나지 않는다.
     */
    private static boolean isCalledFromThisPc(HttpServletRequest request) {
        if (request.getHeader("X-Forwarded-For") != null || request.getHeader("Forwarded") != null) {
            return false;
        }
        try {
            return InetAddress.getByName(ClientIpResolver.resolve(request)).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
