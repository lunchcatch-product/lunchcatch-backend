package com.lunchcatch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;

import com.querydsl.core.types.dsl.EntityPathBase;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.properties.HasName;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.persistence.Entity;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.jpa.repository.Query;
import org.springframework.scheduling.annotation.EnableScheduling;

/*
 * 계층과 도메인 경계를 빌드에서 강제한다.
 * 규칙의 근거는 docs/architecture/런치캐치_도메인_구조와_의존성_설계.md 1.5절과 2.5절에 있다.
 *
 * 도메인이 생기기 전에 넣는다. 클래스가 쌓인 뒤에 넣으면 이미 깨진 것을 무더기로 만나
 * 고치는 대신 규칙을 끄게 된다.
 *
 * 그래서 규칙마다 allowEmptyShould(true) 를 붙인다. ArchUnit 은 검사 대상이 0개인 규칙을
 * 기본으로 실패시키는데, 지금은 대부분이 그 상태다. 규칙이 잠자고 있다가 첫 클래스가
 * 생기는 순간부터 문다.
 */
@AnalyzeClasses(packages = ArchitectureTest.BASE, importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    static final String BASE = "com.lunchcatch";

    /*
     * 업무 도메인 10개. 설계 문서 1.2절의 표가 원본이다.
     * global, auth, ops 는 누구나 쓰는 하위 모듈이라 여기 없다.
     */
    private static final List<String> DOMAINS = List.of(
            "admin", "owner", "member", "store", "campaign",
            "billing", "adserving", "coupon", "notification", "analytics");

    private static String[] domainPackages(String... except) {
        List<String> excluded = Arrays.asList(except);
        return DOMAINS.stream()
                .filter(d -> !excluded.contains(d))
                .map(d -> ".." + d + "..")
                .toArray(String[]::new);
    }

    /** com.lunchcatch.store.repository.StoreRepository -> "store" */
    private static String domainOf(JavaClass c) {
        String p = c.getPackageName();
        if (!p.startsWith(BASE + ".")) {
            return "";
        }
        String rest = p.substring(BASE.length() + 1);
        int dot = rest.indexOf('.');
        String head = dot < 0 ? rest : rest.substring(0, dot);
        return DOMAINS.contains(head) ? head : "";
    }

    /** 그 도메인의 공개면인지 본다. com.lunchcatch.store.contract 와 그 아래가 공개면이다. */
    private static boolean isContract(JavaClass c, String domain) {
        String contract = BASE + "." + domain + ".contract";
        String p = c.getPackageName();
        return p.equals(contract) || p.startsWith(contract + ".");
    }

    // --- 1.5절. 계층을 지키는 테스트 -------------------------------------------------

    /*
     * 설계 문서 1.4절의 표를 그대로 옮긴 것이다.
     * 진입점은 둘이다. 바깥 HTTP 로 들어오는 Controller 와, 이벤트와 스케줄로 들어오는 Entry.
     * contract 는 계층이 아니라 계약이므로 층으로 넣지 않는다. 인터페이스와 record, enum 만
     * 있어 부를 코드가 없다.
     */
    @ArchTest
    static final ArchRule 계층_의존_규칙 = layeredArchitecture().consideringAllDependencies()
            .layer("Controller").definedBy("..controller..")
            .layer("Entry").definedBy("..listener..", "..job..")
            .layer("Service").definedBy("..service..")
            .layer("Repository").definedBy("..repository..")
            .whereLayer("Controller").mayNotBeAccessedByAnyLayer()
            .whereLayer("Entry").mayNotBeAccessedByAnyLayer()
            .whereLayer("Service").mayOnlyBeAccessedByLayers("Controller", "Entry")
            .whereLayer("Repository").mayOnlyBeAccessedByLayers("Service")
            .allowEmptyShould(true);

    /** 규칙 5. 운영은 아래에서 떠받치는 설정 제공 모듈이라 어떤 업무 도메인도 모른다. */
    @ArchTest
    static final ArchRule 운영은_어떤_도메인도_의존하지_않는다 =
            noClasses().that().resideInAPackage("..ops..")
                    .should().dependOnClassesThat().resideInAnyPackage(domainPackages())
                    .allowEmptyShould(true);

    /** 규칙 3. 인증은 모든 도메인이 올라타는 바닥이라 반대 방향이 없다. */
    @ArchTest
    static final ArchRule 인증_모듈은_어떤_도메인도_의존하지_않는다 =
            noClasses().that().resideInAPackage("..auth..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(withExtra(domainPackages(), "..ops.."))
                    .allowEmptyShould(true);

    /** global 은 가장 아래 모듈이다. 도메인 지식이 없어야 거리 계산과 응답 포맷을 모두가 쓴다. */
    @ArchTest
    static final ArchRule 기술_공통은_아무것도_의존하지_않는다 =
            noClasses().that().resideInAPackage("..global..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(withExtra(domainPackages(), "..ops..", "..auth.."))
                    .allowEmptyShould(true);

    /*
     * 클라이언트 IP 는 ClientIpResolver 만 정한다. getRemoteAddr() 를 그냥 부르면 ALB 의 IP 를 받는다.
     * X-Forwarded-For 를 읽는 것은 getHeader 의 인자라 이 규칙으로 막지 못하고 리뷰가 본다.
     */
    @ArchTest
    static final ArchRule 클라이언트_IP는_공유_해석기만_정한다 =
            noClasses().that().doNotHaveFullyQualifiedName(BASE + ".global.http.ClientIpResolver")
                    .should().callMethodWhere(JavaCall.Predicates.target(HasName.Predicates.name("getRemoteAddr")))
                    .allowEmptyShould(true);

    /*
     * 기능을 데이터 소유 도메인에 둔다는 결정을 고정한다.
     * 관리자 화면에 점주 정보를 붙이려고 admin 에서 owner 를 부르기 시작하면 관리자 도메인이
     * 다시 커지고, 계정을 셋으로 나눈 이유가 사라진다. 관리자만 부를 수 있다는 제약은
     * 도메인이 아니라 auth 의 역할 검사가 맡는다(규칙 3).
     */
    @ArchTest
    static final ArchRule 관리자는_다른_업무_도메인을_의존하지_않는다 =
            noClasses().that().resideInAPackage("..admin..")
                    .should().dependOnClassesThat().resideInAnyPackage(domainPackages("admin"))
                    .allowEmptyShould(true);

    /*
     * contract 에 로직이 들어갈 자리를 없앤다 (설계 문서 1.3절).
     * 조회와 명령을 모두 인터페이스로 두고 구현은 내부 service 에 둔다. 그래야 다른 도메인이
     * 보는 것이 계약뿐이고, 내부를 리팩터링해도 남의 코드가 바뀌지 않는다.
     */
    @ArchTest
    static final ArchRule contract에는_인터페이스_record_enum만_둔다 = classes()
            .that().resideInAPackage("..contract..")
            .should(new ArchCondition<>("인터페이스나 record, enum 이다") {
                @Override
                public void check(JavaClass c, ConditionEvents events) {
                    if (!c.isTopLevelClass()) {
                        return;
                    }
                    if (c.isInterface() || c.isEnum() || isRecord(c)) {
                        return;
                    }
                    events.add(SimpleConditionEvent.violated(c,
                            c.getName() + " 는 인터페이스도 record 도 enum 도 아니다. 구현은 service 에 둔다"));
                }
            })
            .allowEmptyShould(true);

    /** contract 인터페이스와 record 가 엔티티를 드러내면 계약을 지나 내부가 새어 나간다. */
    @ArchTest
    static final ArchRule contract는_entity와_repository를_참조하지_않는다 =
            noClasses().that().resideInAPackage("..contract..")
                    .should().dependOnClassesThat().resideInAnyPackage("..entity..", "..repository..")
                    .allowEmptyShould(true);

    // --- 2.5절. 그래프를 지키는 테스트 -----------------------------------------------

    /*
     * 규칙 1. 다른 업무 도메인은 contract 패키지만 참조한다.
     *
     * entity 와 repository 만 막지 않는다. service 와 controller 도 막는다. 남의 service 를
     * 직접 부르면 그 도메인이 무엇을 공개하기로 했는지와 무관하게 내부 구현에 묶이고, 그 쪽이
     * 리팩터링할 때마다 이 쪽이 깨진다. 공개면을 contract 하나로 좁히는 것이 규칙 1 이다.
     *
     * 계층_의존_규칙으로는 이것을 잡을 수 없다. 패키지를 도메인 우선으로 두면 ..repository..
     * 패턴이 모든 도메인의 리포지토리를 한 계층으로 묶어서, adserving.service 가
     * store.repository.StoreRepository 를 주입받아도 "Service 가 Repository 를 쓴다" 로 보여
     * 통과한다. 규칙 1 을 실제로 지키는 것은 이 규칙 하나뿐이다.
     *
     * 예외는 없다. 분석의 집계 배치도 원천 도메인이 contract 에 공개한 집계 조회로 읽는다(규칙 4).
     */
    @ArchTest
    static final ArchRule 다른_도메인은_contract만_참조한다 = classes()
            .should(new ArchCondition<>("다른 업무 도메인의 contract 만 참조한다") {
                @Override
                public void check(JavaClass item, ConditionEvents events) {
                    String mine = domainOf(item);
                    if (mine.isEmpty()) {
                        return;
                    }
                    for (Dependency d : item.getDirectDependenciesFromSelf()) {
                        JavaClass target = d.getTargetClass();
                        String theirs = domainOf(target);
                        if (theirs.isEmpty() || theirs.equals(mine)) {
                            continue;
                        }
                        if (isContract(target, theirs)) {
                            continue;
                        }
                        events.add(SimpleConditionEvent.violated(item,
                                "%s 가 %s 의 contract 밖을 참조한다: %s"
                                        .formatted(mine, theirs, d.getDescription())));
                    }
                }
            })
            .allowEmptyShould(true);

    /*
     * 규칙 1. 도메인 간 연관은 객체 참조가 아니라 ID 로만 갖는다.
     * 예를 들어 Coupon 은 Campaign 객체가 아니라 campaignId 를 갖는다.
     */
    @ArchTest
    static final ArchRule 엔티티는_다른_도메인_엔티티를_참조하지_않는다 = classes()
            .that().areAnnotatedWith(Entity.class)
            .should(new ArchCondition<>("다른 도메인의 엔티티를 참조하지 않는다") {
                @Override
                public void check(JavaClass item, ConditionEvents events) {
                    String mine = domainOf(item);
                    for (Dependency d : item.getDirectDependenciesFromSelf()) {
                        JavaClass target = d.getTargetClass();
                        if (!target.isAnnotatedWith(Entity.class)) {
                            continue;
                        }
                        String theirs = domainOf(target);
                        if (theirs.isEmpty() || theirs.equals(mine)) {
                            continue;
                        }
                        events.add(SimpleConditionEvent.violated(item,
                                "%s 의 엔티티가 %s 의 엔티티를 참조한다. 연관은 ID 로만 갖는다: %s"
                                        .formatted(mine, theirs, d.getDescription())));
                    }
                }
            })
            .allowEmptyShould(true);

    /*
     * 규칙 4. 집계 조회는 분석의 일별 집계 배치만 부른다.
     *
     * 원천 도메인이 자기 contract 에 {도메인}StatsQueryService 를 두고 집계 SQL 을 소유한다.
     * 분석 밖에서 부르면 묶은 개수를 업무 로직이 쓰기 시작하고, 그 숫자의 소유가 흐려진다.
     * 구현하는 원천 도메인 자신은 대상이 아니다. 자기 것을 부르는 것은 도메인 안의 일이다.
     */
    @ArchTest
    static final ArchRule 집계_조회는_분석만_부른다 = classes()
            .that().resideOutsideOfPackage("..analytics..")
            .should(new ArchCondition<>("다른 도메인의 집계 조회를 참조하지 않는다") {
                @Override
                public void check(JavaClass item, ConditionEvents events) {
                    String mine = domainOf(item);
                    for (Dependency d : item.getDirectDependenciesFromSelf()) {
                        JavaClass target = d.getTargetClass();
                        if (!target.getSimpleName().endsWith("StatsQueryService")) {
                            continue;
                        }
                        String theirs = domainOf(target);
                        if (theirs.isEmpty() || theirs.equals(mine)) {
                            continue;
                        }
                        events.add(SimpleConditionEvent.violated(item,
                                "%s 가 %s 의 집계 조회를 참조한다. 집계 조회는 분석만 부른다: %s"
                                        .formatted(mine, theirs, d.getDescription())));
                    }
                }
            })
            .allowEmptyShould(true);

    // 규칙 4. analytics.query의 배치 지표 조회는 집계 테이블만 읽는다
    @ArchTest
    static final ArchRule 분석_조회는_집계만_읽는다 =
            noClasses().that().resideInAPackage("..analytics.query..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(withExtra(domainPackages("analytics"), "..analytics.event.."))
                    .allowEmptyShould(true);

    /** 규칙 2. 두 도메인이 서로를 조회하는 쌍이 없어야 이 규칙이 통과한다. */
    @ArchTest
    static final ArchRule 순환_의존이_없다 =
            slices().matching(BASE + ".(*)..").should().beFreeOfCycles()
                    .allowEmptyShould(true);

    /*
     * 규칙 1. 네이티브 쿼리에 다른 도메인의 테이블 이름이 없다.
     *
     * JPQL 은 엔티티 타입을 쓰므로 다른 도메인의 테이블을 읽으면 import 가 생겨 위 규칙에 걸린다.
     * 네이티브 쿼리는 문자열이라 import 없이 남의 테이블을 읽을 수 있고, 그래서 경계를 넘는
     * 유일한 구멍이다.
     *
     * 테이블 소유는 마이그레이션 폴더로 판정한다. 표로 적어 두면 테이블을 더한 사람이 그 표도
     * 함께 고쳐야 하고, 잊으면 그 테이블은 아무 도메인 것도 아니어서 검사에서 조용히 빠진다.
     *
     * 소유를 모르는 이름은 넘긴다. 이름이 걸리지 않은 것은 별칭이나 함수일 수 있어서, 그것까지
     * 위반으로 보면 멀쩡한 쿼리가 빨갛게 된다. 여기서 잡을 것은 "남의 테이블"뿐이다.
     */
    @ArchTest
    static final ArchRule 네이티브_쿼리는_자기_도메인_테이블만_쓴다 = classes()
            .should(new ArchCondition<>("네이티브 쿼리가 자기 도메인 테이블만 쓴다") {
                @Override
                public void check(JavaClass item, ConditionEvents events) {
                    String mine = domainOf(item);
                    if (mine.isEmpty()) {
                        return;
                    }
                    for (String table : nativeQueryTables(item)) {
                        String owner = TABLE_OWNER.get(table);
                        if (owner == null || owner.equals(mine)) {
                            continue;
                        }
                        events.add(SimpleConditionEvent.violated(item,
                                "%s 의 네이티브 쿼리가 %s 의 테이블 %s 를 쓴다. 그 도메인의 contract 로 읽는다"
                                        .formatted(mine, owner, table)));
                    }
                }
            })
            .allowEmptyShould(true);

    /*
     * 이벤트 타입마다 둘 도메인을 고정한다. 다른 곳에 두면 그 타입 하나를 가리켜 실패한다.
     * 설계 문서 2.4절의 표가 원본이고, 새 이벤트를 만들면 이 목록도 함께 고친다.
     *
     * 발행 도메인의 contract 에 두어야 하는 이유는, 발행자 패키지 안쪽에 두면 수신자가
     * 발행자의 내부를 import 하게 되어 통보로 지운 간선이 import 로 되살아나기 때문이다.
     */
    private static final Map<String, String> EVENT_HOME = Map.ofEntries(
            Map.entry("CampaignEndedEvent", "campaign"),
            Map.entry("CampaignStatusChangedEvent", "campaign"),
            Map.entry("StoreFinalizedEvent", "store"),
            Map.entry("SwipedEvent", "adserving"),
            Map.entry("CouponIssuedEvent", "coupon"),
            Map.entry("CouponIssueOpenedEvent", "coupon"),
            Map.entry("CouponRedeemedEvent", "coupon"),
            Map.entry("CouponExpiredEvent", "coupon"),
            Map.entry("NotificationSentEvent", "notification"),
            Map.entry("RechargeReservedEvent", "billing"));

    // Event로 끝나는 엔티티와 그 Querydsl 타입은 도메인 메시지 이벤트가 아니다.
    @ArchTest
    static final ArchRule 이벤트_타입은_정해진_도메인_contract에_둔다 = classes()
            .that().haveSimpleNameEndingWith("Event")
            .and().resideOutsideOfPackage("..analytics..")
            .and().areNotAnnotatedWith(Entity.class)
            .and().areNotAssignableTo(EntityPathBase.class)
            .should(new ArchCondition<>("목록에 적힌 도메인의 contract 에 있다") {
                @Override
                public void check(JavaClass c, ConditionEvents events) {
                    String home = EVENT_HOME.get(c.getSimpleName());
                    if (home == null) {
                        events.add(SimpleConditionEvent.violated(c,
                                c.getName() + " 가 목록에 없다. 설계 문서 2.4절의 표와 이 목록을 함께 고친다"));
                    } else if (!c.getPackageName().equals(BASE + "." + home + ".contract")) {
                        events.add(SimpleConditionEvent.violated(c,
                                c.getName() + " 는 " + home + ".contract 에 있어야 한다"));
                    }
                }
            })
            .allowEmptyShould(true);

    private static final String SCHEDULING_CONFIG = BASE + ".global.config.SchedulingConfig";

    private static final String SCHEDULER_FLAG = "lunchcatch.scheduler.enabled";

    /*
     * 규칙 6. 스케줄러는 배치 서버에서만 켜고, 켜는 자리는 SchedulingConfig 하나다.
     *
     * @Scheduled 를 가진 클래스마다 @Profile 을 붙이지 않고 이 한 곳에서 가른다. 관리자 수동 재실행이
     * API 서버에서 잡 빈을 이름으로 찾으므로 잡 빈은 어느 서버에나 있어야 한다.
     * 그래서 안전성이 이 한 곳에 모인다. 다른 클래스에 @EnableScheduling 을 붙이거나 조건을 떼면
     * API 서버마다 배치가 함께 켜진다.
     * 그런데 그렇게 되어도 떨어지는 것이 없다. 중복 실행은 batch_execution_log 의 유일 제약이 조용히
     * 막고, 통합 테스트는 기본 프로필이라 스케줄러가 꺼진 채로 돈다.
     *
     * 메타 애노테이션까지 본다. @EnableScheduling 을 단 애노테이션을 만들어 붙여도 같은 사고다.
     * 이 규칙에는 allowEmptyShould 를 붙이지 않는다. @EnableScheduling 이 하나도 없으면 배치 서버에서도
     * 스케줄러가 꺼진 것이라 그것도 실패로 본다.
     */
    @ArchTest
    static final ArchRule 스케줄러는_설정값으로만_켠다 = classes()
            .that().areMetaAnnotatedWith(EnableScheduling.class)
            .should(new ArchCondition<>("SchedulingConfig 이고 " + SCHEDULER_FLAG + "=true 일 때만 뜬다") {
                @Override
                public void check(JavaClass c, ConditionEvents events) {
                    if (!c.getName().equals(SCHEDULING_CONFIG)) {
                        events.add(SimpleConditionEvent.violated(c,
                                c.getName() + " 가 @EnableScheduling 을 갖는다. 스케줄러는 SchedulingConfig 에서만 켠다"));
                    } else if (!isGatedBySchedulerFlag(c)) {
                        events.add(SimpleConditionEvent.violated(c, c.getName()
                                + " 에 @ConditionalOnProperty(name = \"" + SCHEDULER_FLAG
                                + "\", havingValue = \"true\") 가 없다. 없으면 API 서버에서도 배치가 돈다"));
                    }
                }
            });

    // prefix 나 matchIfMissing 을 바꾸면 기본 프로필에서도 켜질 수 있어서 그 둘까지 기본값인지 본다.
    private static boolean isGatedBySchedulerFlag(JavaClass c) {
        return c.tryGetAnnotationOfType(ConditionalOnProperty.class)
                .filter(p -> p.prefix().isEmpty())
                .filter(p -> Stream.concat(Arrays.stream(p.name()), Arrays.stream(p.value()))
                        .toList().equals(List.of(SCHEDULER_FLAG)))
                .filter(p -> p.havingValue().equals("true"))
                .filter(p -> !p.matchIfMissing())
                .isPresent();
    }

    private static String[] withExtra(String[] base, String... extra) {
        String[] merged = Arrays.copyOf(base, base.length + extra.length);
        System.arraycopy(extra, 0, merged, base.length, extra.length);
        return merged;
    }

    private static final Path MIGRATION_DIR = Path.of("src/main/resources/db/migration");

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+`?(\\w+)`?", Pattern.CASE_INSENSITIVE);

    /** 네이티브 쿼리에서 테이블 이름이 올 자리. 하위 쿼리는 여는 괄호라 걸리지 않는다. */
    private static final Pattern TABLE_SLOT = Pattern.compile(
            "(?:FROM|JOIN|INTO|UPDATE)\\s+`?(\\w+)`?", Pattern.CASE_INSENSITIVE);

    /*
     * 테이블 소유 목록이 비면 네이티브_쿼리 규칙이 영원히 통과한다.
     * 마이그레이션 경로가 바뀌거나 작업 디렉터리가 달라지면 그 상태가 된다.
     */
    @Test
    void 테이블_소유_탐색() {
        assertThat(TABLE_OWNER).as("마이그레이션에서 읽은 테이블 소유").isNotEmpty();
    }

    /*
     * 테이블 이름 -> 소유 도메인. 마이그레이션 폴더가 원본이다.
     * db/migration/{도메인}/*.sql 의 CREATE TABLE 을 모은다.
     * 위의 세 필드를 쓰므로 선언이 그 뒤에 와야 한다. 정적 초기화는 적은 순서대로 돈다.
     */
    private static final Map<String, String> TABLE_OWNER = tableOwners();

    private static Map<String, String> tableOwners() {
        Map<String, String> owners = new HashMap<>();
        try (Stream<Path> paths = Files.walk(MIGRATION_DIR)) {
            paths.filter(path -> path.toString().endsWith(".sql")).forEach(path -> {
                String domain = path.getParent().getFileName().toString();
                CREATE_TABLE.matcher(read(path)).results()
                        .forEach(found -> owners.put(found.group(1).toLowerCase(Locale.ROOT), domain));
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Map.copyOf(owners);
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 그 클래스의 @Query(nativeQuery = true) 들이 가리키는 테이블 이름. */
    private static Set<String> nativeQueryTables(JavaClass c) {
        Set<String> tables = new LinkedHashSet<>();
        for (JavaMethod method : c.getMethods()) {
            if (!method.isAnnotatedWith(Query.class)) {
                continue;
            }
            Query query = method.getAnnotationOfType(Query.class);
            if (!query.nativeQuery()) {
                continue;
            }
            TABLE_SLOT.matcher(query.value()).results()
                    .forEach(found -> tables.add(found.group(1).toLowerCase(Locale.ROOT)));
        }
        return tables;
    }

    /*
     * JavaClass.isRecord() 는 ArchUnit 판에 따라 없을 수 있다.
     * 상위 클래스가 java.lang.Record 인지로 본다. 판이 올라가도 이 판정은 그대로 맞는다.
     */
    private static boolean isRecord(JavaClass c) {
        return c.getRawSuperclass()
                .map(s -> "java.lang.Record".equals(s.getName()))
                .orElse(false);
    }
}
