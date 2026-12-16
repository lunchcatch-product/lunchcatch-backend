package com.lunchcatch.campaign.poster.client;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

// CodexCommandAbsentCondition 의 반대다. 같은 설정값을 그 조건과 같은 방법으로 읽는다.
public class CodexCommandPresentCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return isPresent(context.getEnvironment());
    }

    static boolean isPresent(Environment environment) {
        return !CodexCommandAbsentCondition.isAbsent(environment);
    }
}
