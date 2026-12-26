package com.lunchcatch.global.logging;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 바디 로그에서 값을 가릴 키다. 키를 고른 이유는 docs/observability/로그_설계.md 6.2절이 갖는다.
 *
 * @param suffixes 이 문자열로 끝나는 키를 가린다
 * @param exact    이 문자열과 같은 키를 가린다
 * @param extra    이 저장소가 더한 키다. exact 와 같은 방법으로 판정한다
 * @param excluded 위 규칙에 걸려도 가리지 않는 키다
 */
@ConfigurationProperties(prefix = SensitiveKeysProperties.PREFIX)
public record SensitiveKeysProperties(
        @DefaultValue({"password", "token", "secret", "address"}) List<String> suffixes,
        @DefaultValue({"authorization", "authorizationCode", "state", "nonce", "name", "phone",
                "lat", "lng", "latitude", "longitude", "paymentKey"}) List<String> exact,
        @DefaultValue List<String> extra,
        @DefaultValue List<String> excluded
) {

    static final String PREFIX = "app.logging.sensitive-keys";
}
