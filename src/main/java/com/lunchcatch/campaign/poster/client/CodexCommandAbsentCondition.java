package com.lunchcatch.campaign.poster.client;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.core.type.AnnotatedTypeMetadata;

/*
 * campaign.poster-generation.codex-command 가 없거나 비어 있고 local 이나 test 프로필이 켜져 있을 때만 참이다(#106).
 * FakePosterImageGenerator 가 쓴다. 배포에서 값이 실수로 비어도 고정 이미지가 점주 포스터로 나가지 않게 그 밖의 프로필은 가짜를 허용하지 않는다.
 * CodexPosterImageGenerator 는 CodexCommandPresentCondition 으로 같은 판정을 뒤집어 두 빈이 함께 뜨지 않는다.
 * 배포에서 값이 비면 Codex 구현이 뜨다가 시작을 거부한다.
 * @ConditionalOnProperty 는 빈 문자열을 "값이 있음" 으로 보므로 쓰지 않는다.
 */
public class CodexCommandAbsentCondition implements Condition {

    static final String PROPERTY = "campaign.poster-generation.codex-command";
    private static final Profiles FAKE_ALLOWED = Profiles.of("local", "test");

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return isAbsent(context.getEnvironment());
    }

    static boolean isAbsent(Environment environment) {
        String command = environment.getProperty(PROPERTY);
        return (command == null || command.isBlank()) && environment.acceptsProfiles(FAKE_ALLOWED);
    }
}
