package com.lunchcatch.global.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class HttpBodyLoggingFilterWiringTest {

    // 필터가 설정까지 스스로 등록해야 필터만 올리는 웹 계층 테스트에서도 컨텍스트가 뜬다.
    @Test
    void 필터만_등록해도_키_설정을_읽어_뜬다() {
        new ApplicationContextRunner()
                .withUserConfiguration(HttpBodyLoggingFilter.class)
                .withPropertyValues("app.logging.sensitive-keys.extra=fid,sub")
                .run(context -> {
                    assertThat(context).hasSingleBean(HttpBodyLoggingFilter.class);
                    SensitiveKeysProperties properties = context.getBean(SensitiveKeysProperties.class);
                    assertThat(properties.extra()).containsExactly("fid", "sub");
                    assertThat(properties.suffixes()).contains("password");
                    assertThat(properties.excluded()).isEmpty();
                });
    }
}
