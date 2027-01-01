package com.lunchcatch.adserving;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.adserving.engine.FeedCandidate;
import com.lunchcatch.adserving.engine.entity.DiscountTarget;
import com.lunchcatch.adserving.engine.entity.DiscountType;
import com.lunchcatch.adserving.engine.entity.TargetGender;
import com.lunchcatch.adserving.engine.repository.AdCandidateRepository;
import com.lunchcatch.adserving.engine.repository.CandidateQuery;
import com.lunchcatch.adserving.engine.repository.ScoredCandidate;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@DisplayName("피드 후보를 점수 순으로 읽기")
class CandidateRankingIntegrationTest extends AbstractAdservingIntegrationTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 1);
    private static final double LAT = 37.5;
    private static final double LNG = 127.0;
    // 위도 1도가 약 111,195m 다
    private static final double DEG_PER_M = 1 / 111_195.0;

    @Autowired AdCandidateRepository adCandidateRepository;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM ad_candidate");
    }

    private static CandidateQuery query() {
        return new CandidateQuery(TODAY, LAT, LNG, Set.of(), Set.of(), "FEMALE", "AGE_30S", Map.of());
    }

    private Row north(long campaignId, double meters) {
        return new Row(campaignId, LAT + meters * DEG_PER_M);
    }

    private static List<Long> ids(List<ScoredCandidate> rows) {
        return rows.stream().map(r -> r.candidate().campaignId()).toList();
    }

    // 기본값은 노출 반경 3000m, 한식, 전체 성별, 20대와 30대, 20% 할인인 그날 서빙할 수 있는 후보다
    private final class Row {
        private final long campaignId;
        private final double latitude;
        private LocalDate businessDate = TODAY;
        private int radius = 3000;
        private String category = "KOREAN";
        private String gender = "ALL";
        private String ages = "AGE_20S,AGE_30S";
        private String discountType = "PERCENT";
        private int discountValue = 20;
        private String state = "SERVABLE";
        private LocalDateTime soldOutAt;

        Row(long campaignId, double latitude) {
            this.campaignId = campaignId;
            this.latitude = latitude;
        }

        Row radius(int v) { radius = v; return this; }
        Row category(String v) { category = v; return this; }
        Row gender(String v) { gender = v; return this; }
        Row ages(String v) { ages = v; return this; }
        Row discount(String type, int value) { discountType = type; discountValue = value; return this; }
        Row state(String v) { state = v; return this; }
        Row soldOut() { soldOutAt = LocalDateTime.of(2026, 10, 1, 9, 0); return this; }
        Row on(LocalDate v) { businessDate = v; return this; }

        void insert() {
            jdbcTemplate.update("""
                    INSERT INTO ad_candidate (business_date, campaign_id, store_id, store_name, category_code,
                        latitude, longitude, target_radius, target_gender, target_age_groups,
                        discount_target_type, discount_type, discount_value, usable_start_time, usable_end_time,
                        issue_quantity, campaign_created_at, new_priority_until, campaign_state, sold_out_at,
                        reserved_amount, unit_price, created_at, updated_at)
                    VALUES (?, ?, ?, '점심식당', ?, ?, ?, ?, ?, ?, 'ALL', ?, ?, '12:00', '14:00', 30,
                        '2026-09-01 00:00:00', '2026-10-03', ?, ?, 100000, 10, NOW(6), NOW(6))
                    """, businessDate, campaignId, campaignId + 1000, category, latitude, LNG, radius, gender, ages,
                    discountType, discountValue, state, soldOutAt);
        }
    }

    @Test
    void 캠페인의_노출_반경_밖에_있는_가게는_읽지_않는다() {
        north(1, 400).radius(500).insert();
        north(2, 800).radius(500).insert();
        north(3, 2900).insert();
        north(4, 3100).insert();

        assertThat(ids(adCandidateRepository.findAllScored(query()))).containsExactlyInAnyOrder(1L, 3L);
    }

    @Test
    void 제외_목록과_업종과_노출_대상과_서빙_상태로_거른다() {
        north(1, 100).insert();
        north(2, 100).insert();
        north(3, 100).category("JAPANESE").insert();
        north(4, 100).gender("MALE").insert();
        north(5, 100).gender("FEMALE").insert();
        north(6, 100).ages("AGE_40S").insert();
        north(7, 100).state("PAUSED").insert();
        north(8, 100).soldOut().insert();
        north(9, 100).on(TODAY.minusDays(1)).insert();
        CandidateQuery query = new CandidateQuery(TODAY, LAT, LNG, Set.of(2L), Set.of("KOREAN"), "FEMALE", "AGE_30S",
                Map.of());

        assertThat(ids(adCandidateRepository.findAllScored(query))).containsExactlyInAnyOrder(1L, 5L);
    }

    @Test
    void 성별과_연령대가_없는_사용자는_전체_성별_캠페인도_연령대가_맞지_않아_읽지_않는다() {
        north(1, 100).insert();

        CandidateQuery query = new CandidateQuery(TODAY, LAT, LNG, Set.of(), Set.of(), null, null, Map.of());

        assertThat(adCandidateRepository.findAllScored(query)).isEmpty();
    }

    @Test
    void 거리_45_업종_선호도_35_할인_20_점수가_높은_순으로_limit_행까지_읽는다() {
        // 거리만 다르다. 가까울수록 높다
        north(1, 300).insert();
        north(2, 1500).insert();
        // 멀어도 선호 업종이라 0.35 x 0.8 을 더 받는다
        north(3, 2800).category("JAPANESE").insert();
        // 할인이 최댓값의 절반이라 0.20 x 0.5 만 받는다
        north(4, 300).discount("PERCENT", 10).insert();
        CandidateQuery query = new CandidateQuery(TODAY, LAT, LNG, Set.of(), Set.of(), "FEMALE", "AGE_30S",
                Map.of("JAPANESE", 0.8));

        // 1: 0.45 x 0.9 + 0.20 = 0.605, 3: 0.45 x 0.067 + 0.28 + 0.20 = 0.51, 4: 0.405 + 0.10 = 0.505, 2: 0.225 + 0.20 = 0.425
        assertThat(ids(adCandidateRepository.findAllScored(query))).containsExactly(1L, 3L, 4L, 2L);
        assertThat(ids(adCandidateRepository.findTopScored(query, 2))).containsExactly(1L, 3L);
    }

    @Test
    void 점수가_같으면_캠페인_번호_순이다() {
        north(2, 500).insert();
        north(1, 500).insert();

        assertThat(ids(adCandidateRepository.findAllScored(query()))).containsExactly(1L, 2L);
    }

    @Test
    void 할인_최댓값은_받은_행이_아니라_거른_범위_전체에서_종류마다_구한다() {
        north(1, 100).discount("PERCENT", 20).insert();
        north(2, 2900).discount("PERCENT", 40).insert();
        north(3, 200).discount("AMOUNT", 1000).insert();
        // 거른 행은 최댓값에 넣지 않는다
        north(4, 100).discount("PERCENT", 90).category("JAPANESE").insert();
        CandidateQuery query = new CandidateQuery(TODAY, LAT, LNG, Set.of(), Set.of("KOREAN"), "FEMALE", "AGE_30S",
                Map.of());

        List<ScoredCandidate> top = adCandidateRepository.findTopScored(query, 1);

        assertThat(ids(top)).containsExactly(3L);
        assertThat(adCandidateRepository.findAllScored(query)).extracting(r -> r.candidate().campaignId(),
                ScoredCandidate::maxDiscountOfType).contains(
                org.assertj.core.groups.Tuple.tuple(1L, 40), org.assertj.core.groups.Tuple.tuple(3L, 1000));
    }

    @Test
    void 카드와_진행률에_쓰는_칸을_모두_옮겨_담는다() {
        north(1, 0).gender("FEMALE").insert();

        ScoredCandidate row = adCandidateRepository.findAllScored(query()).getFirst();

        FeedCandidate c = row.candidate();
        assertThat(c.storeId()).isEqualTo(1001L);
        assertThat(c.storeName()).isEqualTo("점심식당");
        assertThat(c.categoryCode()).isEqualTo("KOREAN");
        assertThat(c.latitude()).isEqualTo(LAT);
        assertThat(c.longitude()).isEqualTo(LNG);
        assertThat(c.targetRadiusM()).isEqualTo(3000);
        assertThat(c.targetGender()).isEqualTo(TargetGender.FEMALE);
        assertThat(c.targetAgeGroups()).containsExactlyInAnyOrder("AGE_20S", "AGE_30S");
        assertThat(c.discountTarget()).isEqualTo(DiscountTarget.ALL);
        assertThat(c.discountType()).isEqualTo(DiscountType.PERCENT);
        assertThat(c.discountValue()).isEqualTo(20);
        assertThat(c.usableStartTime()).isEqualTo(LocalTime.of(12, 0));
        assertThat(c.usableEndTime()).isEqualTo(LocalTime.of(14, 0));
        assertThat(c.issueQuantity()).isEqualTo(30);
        assertThat(c.campaignCreatedAt()).isEqualTo(LocalDateTime.of(2026, 9, 1, 0, 0));
        assertThat(c.newPriorityUntil()).isEqualTo(LocalDate.of(2026, 10, 3));
        assertThat(row.reservedAmount()).isEqualTo(100_000L);
        assertThat(row.unitPrice()).isEqualTo(10L);
        assertThat(row.maxDiscountOfType()).isEqualTo(20);
    }
}
