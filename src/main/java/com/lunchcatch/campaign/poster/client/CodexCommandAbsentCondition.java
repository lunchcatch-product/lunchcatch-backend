package com.lunchcatch.campaign.poster.client;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/*
 * campaign.poster-generation.codex-command 가 없거나 비어 있을 때만 참이다(#106). FakePosterImageGenerator 가 쓴다.
 * CodexPosterImageGenerator 는 CodexCommandPresentCondition 으로 같은 값을 보고 정반대로 판정해 두 빈이 함께 뜨지 않는다.
 * @ConditionalOnProperty 는 빈 문자열을 "값이 있음" 으로 보므로 쓰지 않는다.
 */
public class CodexCommandAbsentCondition implements Condition {

    static final String PROPERTY = "campaign.poster-generation.codex-command";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return isAbsent(context.getEnvironment());
    }

    static boolean isAbsent(Environment environment) {
        String command = environment.getProperty(PROPERTY);
        return command == null || command.isBlank();
    }
}
