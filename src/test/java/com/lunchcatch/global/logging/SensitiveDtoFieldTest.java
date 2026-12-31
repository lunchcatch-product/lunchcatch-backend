package com.lunchcatch.global.logging;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/*
 * 요청과 응답에 민감해 보이는 필드가 생기면 실패한다.
 * 새 필드가 걸렸을 때 민감하면 application.yml 의 app.logging.sensitive-keys.extra 에 더하고, 아니면 REVIEWED 에 이유와 함께 더한다.
 */
class SensitiveDtoFieldTest {

    private static final List<String> SUSPICIOUS = List.of(
            "password", "token", "secret", "credential", "address", "phone", "email", "name", "birth", "card",
            "account", "resident", "lat", "lng", "location", "sub", "userid", "providerid", "deviceid",
            "paymentkey", "businessnumber", "registrationnumber", "pin");

    // 가리지 않기로 검토한 이름이다. 이름은 정규화한 모양으로 적는다.
    private static final Map<String, String> REVIEWED = Map.ofEntries(
            entry("accounts", "아이디 찾기의 가린 이메일과 로그인 가능 여부 목록이다"),
            entry("cards", "피드에 내려 주는 광고 카드 목록이다"),
            entry("cumulative", "누적 금액이고 lat 과 글자만 겹친다"),
            entry("cumulativemembercount", "누적 회원 수다"),
            entry("cumulativestorecount", "누적 가게 수다"),
            entry("email", "키로 가리지 않고 값의 모양을 찾아 일부를 가린다"),
            entry("eventname", "전단지에 싣는 공개 이름이다"),
            entry("jobname", "배치 작업의 이름이다"),
            entry("locationoptedinat", "위치 동의 시각이고 위치가 아니다"),
            entry("locationoptin", "위치 동의 여부이고 위치가 아니다"),
            entry("menuname", "메뉴 이름은 공개 정보다"),
            entry("nickname", "로그_설계.md 6.2절이 마스킹 예외로 정했다"),
            entry("originalfilename", "올린 이미지의 파일 이름이다"),
            entry("storename", "가게 이름은 공개 정보다"),
            entry("targetmenuname", "메뉴 이름은 공개 정보다"));

    @Test
    void 민감해_보이는_필드는_가려지거나_검토를_마쳤다() {
        SensitiveKeys keys = new SensitiveKeys(SensitiveKeysFixture.fromApplicationYml());

        assertThat(violations(keys, new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.lunchcatch").stream().filter(SensitiveDtoFieldTest::isBody)))
                .as("민감하면 app.logging.sensitive-keys.extra 에, 아니면 REVIEWED 에 이유와 함께 더한다")
                .isEmpty();
    }

    // 운영 설정에 cardNumber 가 더해져도 깨지지 않게 고정한 키로 본다.
    @Test
    void 검토하지_않은_민감해_보이는_필드를_찾아낸다() {
        SensitiveKeys keys = new SensitiveKeys(
                new SensitiveKeysProperties(List.of("password"), List.of(), List.of(), List.of()));

        assertThat(violations(keys, new ClassFileImporter().importClasses(SampleRequest.class).stream()))
                .containsExactly("SampleRequest.cardNumber", "SampleRequest.resident_no");
    }

    private record SampleRequest(
            String cardNumber, @JsonProperty("resident_no") String number, String password, String nickname) {
    }

    private static List<String> violations(SensitiveKeys keys, Stream<JavaClass> classes) {
        return classes.flatMap(type -> type.getFields().stream())
                .filter(field -> !field.getModifiers().contains(JavaModifier.STATIC))
                .filter(field -> {
                    String name = SensitiveKeys.normalize(jsonName(field));
                    return SUSPICIOUS.stream().anyMatch(name::contains)
                            && !keys.matches(name) && !REVIEWED.containsKey(name);
                })
                .map(field -> field.getOwner().getSimpleName() + "." + jsonName(field)).sorted().toList();
    }

    private static boolean isBody(JavaClass type) {
        return type.getPackageName().contains(".dto") || type.getSimpleName().matches(".*(Request|Response|Payload)");
    }

    private static String jsonName(JavaField field) {
        return field.tryGetAnnotationOfType(JsonProperty.class).map(JsonProperty::value)
                .filter(name -> !name.isEmpty()).orElse(field.getName());
    }
}
