package com.lunchcatch.global.logging;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

// 키 이름만 보고 값을 가릴지 판정한다. 대소문자와 밑줄, 붙임표의 차이는 무시한다.
final class SensitiveKeys {

    private final Set<String> suffixes;
    private final Set<String> exact;
    private final Set<String> excluded;

    SensitiveKeys(SensitiveKeysProperties properties) {
        this.suffixes = normalize(properties.suffixes());
        this.exact = new HashSet<>(normalize(properties.exact()));
        this.exact.addAll(normalize(properties.extra()));
        this.excluded = normalize(properties.excluded());
    }

    boolean matches(String key) {
        String normalized = normalize(key);
        if (excluded.contains(normalized)) {
            return false;
        }
        return exact.contains(normalized) || suffixes.stream().anyMatch(normalized::endsWith);
    }

    static String normalize(String key) {
        return key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    }

    private static Set<String> normalize(List<String> keys) {
        return keys.stream().map(SensitiveKeys::normalize).collect(Collectors.toUnmodifiableSet());
    }
}
