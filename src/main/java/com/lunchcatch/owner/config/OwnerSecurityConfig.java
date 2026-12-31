package com.lunchcatch.owner.config;

import com.lunchcatch.auth.ApiSecurityDefaults;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
public class OwnerSecurityConfig {
    @Bean
    @Order(ApiSecurityDefaults.DOMAIN_CHAIN_ORDER)
    public SecurityFilterChain ownerAuthFilterChain(HttpSecurity http, ApiSecurityDefaults defaults)
            throws Exception {
        return defaults.apply(http)
                .securityMatcher("/v1/owner/auth/tokens", "/v1/owner/auth/tokens:refresh", "/v1/owners", "/v1/owners:findEmail", "/v1/owners:sendEmailCode", "/v1/owners:verifyEmailCode", "/v1/owner/me", "/v1/owner/me/tutorial", "/v1/owner/store")
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/v1/owner/auth/tokens", "/v1/owner/auth/tokens:refresh", "/v1/owners", "/v1/owners:findEmail", "/v1/owners:sendEmailCode", "/v1/owners:verifyEmailCode")
                        .permitAll()
                        .requestMatchers(HttpMethod.DELETE, "/v1/owner/auth/tokens").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/v1/owner/me", "/v1/owner/store").hasRole("OWNER")
                        .requestMatchers(HttpMethod.PATCH, "/v1/owner/me/tutorial").hasRole("OWNER")
                        .anyRequest().denyAll())
                .build();
    }
}
