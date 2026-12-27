package com.lunchcatch.coupon.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lunchcatch.auth.ApiSecurityDefaults;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

// 필터 전체를 지나는 응답은 CouponIntegrationTest 가 본다. 여기서는 경로와 역할의 짝만 본다.
class CouponSecurityConfigTest {

    private static AnnotationConfigWebApplicationContext context;
    private static AuthorizationFilter authorization;

    @BeforeAll
    static void buildChain() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(WebSecurity.class, CouponSecurityConfig.class);
        context.refresh();
        authorization = (AuthorizationFilter) context.getBean(SecurityFilterChain.class).getFilters().stream()
                .filter(AuthorizationFilter.class::isInstance).findFirst().orElseThrow();
    }

    @AfterAll
    static void closeContext() {
        context.close();
    }

    @ParameterizedTest
    @CsvSource({
            "POST, /v1/coupons/1001:redeem, MEMBER, true",
            "POST, /v1/coupons/1001:redeem, OWNER, false",
            "POST, /v1/coupon-events:getStatus, MEMBER, true",
            "POST, /v1/coupons, MEMBER, true",
            "POST, /v1/coupons, OWNER, false",
            "GET, /v1/owner/stores/1/coupon-usages, OWNER, true",
            "GET, /v1/owner/stores/1/coupon-usages, MEMBER, false",
            "POST, /v1/coupons/1001:generateQr, MEMBER, false"
    })
    void 경로마다_허용한_역할만_통과하고_없는_API는_막는다(String method, String path, String role, boolean allowed) {
        TestingAuthenticationToken caller = new TestingAuthenticationToken("caller", null, "ROLE_" + role);

        assertThat(authorization.getAuthorizationManager()
                .authorize(() -> caller, new MockHttpServletRequest(method, path)).isGranted()).isEqualTo(allowed);
    }

    @EnableWebSecurity
    static class WebSecurity {

        @Bean
        ApiSecurityDefaults apiSecurityDefaults() throws Exception {
            ApiSecurityDefaults defaults = mock(ApiSecurityDefaults.class);
            when(defaults.apply(any())).thenAnswer(call -> call.getArgument(0));
            return defaults;
        }
    }
}
