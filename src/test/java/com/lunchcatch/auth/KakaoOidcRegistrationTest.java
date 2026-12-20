package com.lunchcatch.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.util.ReflectionTestUtils;

/*
 * 카카오 등록 정보가 application.yml 의 값으로만 만들어지는지 본다.
 * issuer-uri 를 두면 스프링이 컨텍스트를 띄울 때 카카오의 설정 문서를 외부에서 받아 와, 응답이 늦거나 막히면 서버가 뜨지 못한다.
 */
class KakaoOidcRegistrationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(OAuth2ClientAutoConfiguration.class))
            .withPropertyValues("KAKAO_CLIENT_ID=test-client-id", "KAKAO_CLIENT_SECRET=test-client-secret");

    @Test
    void 카카오_등록_정보를_설정에_적은_주소로_만든다() {
        runner.run(context -> {
            ClientRegistration kakao = context.getBean(ClientRegistrationRepository.class)
                    .findByRegistrationId("kakao");

            assertThat(kakao.getClientId()).isEqualTo("test-client-id");
            assertThat(kakao.getProviderDetails().getAuthorizationUri()).isEqualTo("https://kauth.kakao.com/oauth/authorize");
            assertThat(kakao.getProviderDetails().getTokenUri()).isEqualTo("https://kauth.kakao.com/oauth/token");
            assertThat(kakao.getProviderDetails().getJwkSetUri()).isEqualTo("https://kauth.kakao.com/.well-known/jwks.json");
            assertThat(kakao.getProviderDetails().getUserInfoEndpoint().getUri())
                    .isEqualTo("https://kapi.kakao.com/v1/oidc/userinfo");
        });
    }

    @Test
    void issuer_uri_를_두지_않고_검증용_발급자를_따로_적는다() {
        runner.run(context -> {
            assertThat(context.getEnvironment().getProperty("spring.security.oauth2.client.provider.kakao.issuer-uri"))
                    .isNull();
            assertThat(context.getEnvironment().getProperty("kakao.issuer")).isEqualTo("https://kauth.kakao.com");
        });
    }

    @Test
    void 토큰_검증기는_설정에_적은_서명_키_주소와_발급자로_만들어진다() {
        runner.run(context -> {
            KakaoOidcConfig config = new KakaoOidcConfig();
            ReflectionTestUtils.setField(config, "kakaoIssuerUri", context.getEnvironment().getProperty("kakao.issuer"));

            JwtDecoder decoder = config.kakaoJwtDecoder(context.getBean(ClientRegistrationRepository.class));

            assertThat(decoder).isNotNull();
        });
    }
}
