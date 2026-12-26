package com.lunchcatch.global.logging;

import java.io.IOException;
import java.io.UncheckedIOException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

// 운영 설정 파일의 키를 그대로 읽는다. 설정에서 키를 빼면 마스킹 테스트가 실패한다.
final class SensitiveKeysFixture {

    private SensitiveKeysFixture() {
    }

    static SensitiveKeysProperties fromApplicationYml() {
        try {
            var sources = new YamlPropertySourceLoader()
                    .load("application", new ClassPathResource("application.yml"));
            return new Binder(ConfigurationPropertySources.from(sources))
                    .bindOrCreate(SensitiveKeysProperties.PREFIX, SensitiveKeysProperties.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
