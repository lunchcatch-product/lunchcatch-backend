package com.lunchcatch.global.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;

/*
 * 통합 테스트가 카카오 서버를 부르지 않게 카카오 등록 정보를 값으로 직접 준다.
 * application.yml 의 issuer-uri 가 있으면 스프링 부트가 컨텍스트를 띄울 때 카카오의 OIDC 설정 문서를 읽는다.
 * 그 호출이 시간 초과로 실패하면 컨텍스트가 뜨지 못하고, 그 컨텍스트를 쓰는 테스트가 모두 연쇄로 실패한다.
 * 부트의 기본 빈은 이 빈이 있으면 만들어지지 않으므로 조회가 일어나지 않는다.
 * 통합 테스트는 카카오 토큰 검증을 거치지 않아 값은 형식만 맞으면 된다.
 */
@Configuration
class KakaoClientRegistrationTestConfig {

    @Bean
    ClientRegistrationRepository clientRegistrationRepository() {
        ClientRegistration kakao = ClientRegistration.withRegistrationId("kakao")
                .clientId("test-kakao-client-id")
                .clientSecret("test-kakao-client-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("http://localhost:5173/oauth/callback")
                .scope("openid", "profile_nickname", "profile_image")
                .authorizationUri("https://kauth.kakao.com/oauth/authorize")
                .tokenUri("https://kauth.kakao.com/oauth/token")
                .jwkSetUri("https://kauth.kakao.com/.well-known/jwks.json")
                .userInfoUri("https://kapi.kakao.com/v1/oidc/userinfo")
                .userNameAttributeName("sub")
                .issuerUri("https://kauth.kakao.com")
                .build();
        return new InMemoryClientRegistrationRepository(kakao);
    }
}
