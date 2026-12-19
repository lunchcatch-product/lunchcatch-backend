package com.lunchcatch.member;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/*
 * 로컬 회원 로그인 입구(LocalMemberLoginController)만 로그인 없이 연다. local 프로필에서만 뜬다.
 * 그 밖의 프로필에는 이 체인이 없어 그 경로가 기본 체인에 막힌다.
 */
@Configuration
@Profile("local")
public class LocalMemberLoginSecurityConfig {

    private static final int LOCAL_CHAIN_ORDER = 11;

    @Bean
    @Order(LOCAL_CHAIN_ORDER)
    public SecurityFilterChain localMemberLoginFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/v1/local/member-login")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
