package com.lunchcatch.campaign.poster;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/*
 * 점주의 요청 문구가 전단지 배경 이미지를 꾸미는 요청인지 거칠게 가린다(#76).
 * 분위기, 색, 구도 같은 디자인 단어(design-terms.txt)가 하나도 없는 문구는 이미지 요청으로 보지 않고 버린다.
 * 요청을 거절하지 않고 기본 구도로 이미지를 만들게 하므로 오류 코드가 새로 생기지 않는다.
 * 단어가 하나라도 있으면 통과하므로 디자인 요청에 다른 요청을 섞은 문구는 걸러내지 못한다. 그것은 이미지 지시문의
 * 범위 제한이 모델의 판단으로 막는다. PosterPromptValidator 와 달리 문구를 저장하기 전이 아니라 이미지를 만들기 직전에 쓴다.
 */
@Component
public class PosterPromptTopicFilter {

    static final String TERMS_PATH = "campaign/prompt/design-terms.txt";

    private final List<String> designTerms;

    public PosterPromptTopicFilter() {
        this(TERMS_PATH);
    }

    PosterPromptTopicFilter(String termsPath) {
        this.designTerms = loadLines(termsPath);
    }

    // 디자인 요청이면 문구를 그대로, 아니면 null 을 돌려준다. 문구가 없으면 없는 채로 둔다.
    public String designRequestOrNull(String prompt) {
        if (prompt == null) {
            return null;
        }
        String normalized = Normalizer.normalize(prompt, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return designTerms.stream().anyMatch(normalized::contains) ? prompt : null;
    }

    private static List<String> loadLines(String classpathLocation) {
        ClassPathResource resource = new ClassPathResource(classpathLocation);
        if (!resource.exists()) {
            throw new IllegalStateException("design terms file not found: " + classpathLocation);
        }
        try (InputStream in = resource.getInputStream()) {
            List<String> lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .toList();
            if (lines.isEmpty()) {
                throw new IllegalStateException("design terms file is empty: " + classpathLocation);
            }
            return lines;
        } catch (IOException e) {
            throw new UncheckedIOException("design terms file could not be read: " + classpathLocation, e);
        }
    }
}
