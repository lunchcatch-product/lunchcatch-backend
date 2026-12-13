package com.lunchcatch.campaign.poster;

import com.lunchcatch.campaign.exception.CampaignException;
import com.lunchcatch.campaign.exception.PosterErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/*
 * 점주가 포스터 생성 요청에 적는 문구(prompt)를 이미지 모델에 보내기 전에 거른다(#428, #46).
 * 모델이 규칙을 지킬 거라 믿을 수 없는 안전 문제는 서버가 코드로 결정적으로 차단한다. 걸리면 생성 요청을 저장하지
 * 않아 모델을 부르지 않고 비용도 들지 않는다. 사유마다 오류 코드가 달라 프론트가 구분해 안내할 수 있다.
 *
 * 검사 순서는 숨은 문자 거부 → 의미 없는 입력 → 인젝션 → 개인정보다. 숨은 문자를 먼저 거부해야
 * zero-width 문자를 끼워 넣어 뒤의 검사를 피하는 시도를 막는다. 뒤의 검사는 NFKC 정규화(전각 문자 등을
 * 일반 문자로 맞춤)와 소문자 변환, 공백 정리를 거친 문구로 한다. 저장하는 원문은 바꾸지 않는다.
 *
 * 인젝션 패턴은 리소스 파일에 둔다. 욕설 검사는 두지 않는다. 문구는 포스터에 그대로 실리지 않고, 부적절한 요청은
 * 이미지 모델의 콘텐츠 필터가 한 번 더 거른다. 포스터의 금지 표현은 자동 검수가 따로 거른다. 패턴이 완전하지 않아
 * 우회될 수 있으므로 이 검사만 믿지 않는다.
 */
@Component
public class PosterPromptValidator {

    static final String INJECTION_PATH = "campaign/prompt/injection-patterns.txt";

    // 글자나 숫자가 이만큼은 있어야 의미 있는 요청으로 본다. "ㅁ", ".", "ㅇㅇ" 같은 입력을 막는다.
    private static final int MIN_MEANINGFUL_CHARACTERS = 2;

    /*
     * 서식 문자도 제어 문자도 아니지만 화면에 비어 보이는 문자다. 한글 초성 채움, 한글 중성 채움,
     * 한글 채움, 반각 한글 채움, 점자 빈칸이다. 글자 수를 채우거나 검사를 피하는 데 쓰여서 명시 목록으로 막는다(#1098).
     */
    private static final Set<Integer> BLANK_LOOKING = Set.of(0x115F, 0x1160, 0x3164, 0xFFA0, 0x2800);

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    // 번호 묶음 사이의 구분자다. 하이픈(앞뒤 공백 허용), 점, 공백을 받는다.
    private static final String SEP = "(?:\\s*-\\s*|[.\\s])";

    private static final List<Pattern> PERSONAL_INFO_PATTERNS = List.of(
            // 전화번호: 02-123-4567, 010-1234-5678, 01012345678
            Pattern.compile("0\\d{1,2}[-.\\s]?\\d{3,4}[-.\\s]?\\d{4}"),
            // 전화번호 국제 표기: +82-10-1234-5678, +82 2 123 4567
            Pattern.compile("\\+82[-.\\s]?\\(?0?\\d{1,2}\\)?[-.\\s]?\\d{3,4}[-.\\s]?\\d{4}"),
            // 전화번호 괄호 지역번호: (02) 123-4567, (031) 123-4567
            Pattern.compile("\\(0\\d{1,2}\\)[-.\\s]?\\d{3,4}[-.\\s]?\\d{4}"),
            // 사업자등록번호: 123-45-67890, 123 45 67890, 123.45.67890, 123 - 45 - 67890
            Pattern.compile("\\d{3}" + SEP + "\\d{2}" + SEP + "\\d{5}"),
            // 주민등록번호와 외국인등록번호: 900101-1234567, 850315-5234568
            Pattern.compile("\\d{6}" + SEP + "?[1-8]\\d{6}"),
            // 카드번호: 1234-5678-9012-3456, 1234.5678.9012.3456, 1234 - 5678 - 9012 - 3456
            Pattern.compile("\\d{4}" + SEP + "\\d{4}" + SEP + "\\d{4}" + SEP + "\\d{4}"),
            // 구분자 없는 카드번호: 1234567890123456
            Pattern.compile("\\d{16}"),
            // 이메일
            Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.]+"));

    private final List<Pattern> injectionPatterns;

    public PosterPromptValidator() {
        this(INJECTION_PATH);
    }

    PosterPromptValidator(String injectionPath) {
        this.injectionPatterns = loadLines(injectionPath).stream()
                .map(line -> Pattern.compile(line, Pattern.CASE_INSENSITIVE))
                .toList();
    }

    public void validate(String requestPrompt) {
        requireVisibleCharacters(requestPrompt);
        String normalized = normalize(requestPrompt);
        requireMeaningful(normalized);
        requireNoInjection(normalized);
        requireNoPersonalInfo(normalized);
    }

    /*
     * 개행과 탭은 허용하고, 그 밖의 제어 문자와 서식 문자(zero-width, 방향 전환 등)는 거부한다.
     * 이모지를 잇는 연결 문자(U+200D)도 서식 문자라 거부한다. 이 문자만 허용하면 같은 문자로 다른 검사를 피할 수 있다.
     */
    private void requireVisibleCharacters(String text) {
        boolean invalid = text.codePoints().anyMatch(codePoint -> {
            int type = Character.getType(codePoint);
            boolean allowedControl = codePoint == '\n' || codePoint == '\r' || codePoint == '\t';
            return (type == Character.CONTROL && !allowedControl) || type == Character.FORMAT
                    || BLANK_LOOKING.contains(codePoint);
        });
        if (invalid) {
            throw new CampaignException(PosterErrorCode.PROMPT_INVALID_CHARACTERS);
        }
    }

    private void requireMeaningful(String normalized) {
        long meaningful = normalized.codePoints().filter(PosterPromptValidator::isMeaningful).count();
        if (meaningful < MIN_MEANINGFUL_CHARACTERS) {
            throw new CampaignException(PosterErrorCode.PROMPT_TOO_SHORT);
        }
    }

    /*
     * 자음, 모음 낱자(ㅁ, ㅇ)는 글자로 세지 않는다. NFKC 정규화가 호환 자모(U+3131~318E)를 조합용 자모
     * (U+1100~11FF 등)로 바꾸므로 두 범위를 모두 뺀다.
     */
    private static boolean isMeaningful(int codePoint) {
        return Character.isLetterOrDigit(codePoint) && !isJamo(codePoint);
    }

    private static boolean isJamo(int codePoint) {
        return (codePoint >= 0x1100 && codePoint <= 0x11FF)
                || (codePoint >= 0x3130 && codePoint <= 0x318F)
                || (codePoint >= 0xA960 && codePoint <= 0xA97F)
                || (codePoint >= 0xD7B0 && codePoint <= 0xD7FF);
    }

    private void requireNoInjection(String normalized) {
        if (injectionPatterns.stream().anyMatch(pattern -> pattern.matcher(normalized).find())) {
            throw new CampaignException(PosterErrorCode.PROMPT_INJECTION_SUSPECTED);
        }
    }

    private void requireNoPersonalInfo(String normalized) {
        if (PERSONAL_INFO_PATTERNS.stream().anyMatch(pattern -> pattern.matcher(normalized).find())) {
            throw new CampaignException(PosterErrorCode.PROMPT_PERSONAL_INFO);
        }
    }

    private static String normalize(String text) {
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return WHITESPACE.matcher(nfkc).replaceAll(" ").strip();
    }

    private static List<String> loadLines(String classpathLocation) {
        ClassPathResource resource = new ClassPathResource(classpathLocation);
        if (!resource.exists()) {
            throw new IllegalStateException("prompt validation file not found: " + classpathLocation);
        }
        try (InputStream in = resource.getInputStream()) {
            List<String> lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .toList();
            if (lines.isEmpty()) {
                throw new IllegalStateException("prompt validation file is empty: " + classpathLocation);
            }
            return lines;
        } catch (IOException e) {
            throw new UncheckedIOException("prompt validation file could not be read: " + classpathLocation, e);
        }
    }
}
