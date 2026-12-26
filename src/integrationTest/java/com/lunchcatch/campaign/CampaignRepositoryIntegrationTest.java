package com.lunchcatch.campaign;

import com.lunchcatch.campaign.repository.CampaignRepository;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lunchcatch.campaign.contract.AgeGroup;
import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.contract.DiscountTargetType;
import com.lunchcatch.campaign.contract.DiscountType;
import com.lunchcatch.campaign.contract.PauseReason;
import com.lunchcatch.campaign.contract.TargetGender;
import com.lunchcatch.campaign.entity.Campaign;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

class CampaignRepositoryIntegrationTest extends com.lunchcatch.campaign.AbstractCampaignIntegrationTest {

    @Autowired
    private CampaignRepository campaignRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    void 예산과_기간이_없는_단계별_저장_중인_DRAFT도_다시_읽힌다() {
        Campaign campaign = Campaign.create(
                10L, 20L,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                100, LocalTime.of(11, 0), LocalTime.of(14, 0), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                null, null, null,
                LocalDateTime.of(2026, 10, 13, 9, 0));
        Long id = campaignRepository.save(campaign).getId();
        entityManager.flush();
        entityManager.clear();

        Campaign reloaded = campaignRepository.findById(id).orElseThrow();

        assertThat(reloaded.getDailyBudget()).isNull();
        assertThat(reloaded.getStartDate()).isNull();
        assertThat(reloaded.getEndDate()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "482", "12a4", "-123"})
    void 숫자_4자리가_아닌_쿠폰_핀은_CHECK_제약이_거부한다(String couponPin) {
        Long id = save(draftWithOwner(10L, 20L)).getId();
        entityManager.flush();

        assertThatThrownBy(() -> entityManager
                .createNativeQuery("update campaign set coupon_pin = :couponPin where campaign_id = :id")
                .setParameter("couponPin", couponPin)
                .setParameter("id", id)
                .executeUpdate())
                .hasStackTraceContaining("chk_campaign_coupon_pin");
    }

    @Test
    void PAUSED_캠페인이_종료되면_paused_reason이_지워져_CHECK_제약을_어기지_않는다() {
        Campaign campaign = Campaign.create(
                10L, 20L,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                100, LocalTime.of(11, 0), LocalTime.of(14, 0), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10_000L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31),
                LocalDateTime.of(2026, 10, 13, 9, 0));
        campaign.schedule(LocalDateTime.of(2026, 10, 13, 9, 0));
        campaign.activate(LocalDateTime.of(2026, 10, 13, 9, 0));
        campaign.pause(PauseReason.ADMIN, LocalDateTime.of(2026, 10, 13, 9, 0));
        Long id = campaignRepository.save(campaign).getId();
        entityManager.flush();
        entityManager.clear();

        Campaign reloaded = campaignRepository.findById(id).orElseThrow();
        reloaded.end(LocalDateTime.of(2026, 10, 13, 10, 0));
        entityManager.flush();

        assertThat(reloaded.getPausedReason()).isNull();
    }

    @Test
    void findEligibleCampaigns는_오늘_기간에_든_SCHEDULED_ACTIVE만_돌려준다() {
        LocalDate today = LocalDate.of(2026, 10, 13);

        Campaign scheduled = save(draftWithPeriod(1L, today, today.plusDays(10)));
        scheduled.schedule(now());

        Campaign active = save(draftWithPeriod(2L, today.minusDays(5), today.plusDays(5)));
        active.schedule(now());
        active.activate(now());

        Campaign draft = save(draftWithPeriod(3L, today, today.plusDays(10)));

        Campaign ended = save(draftWithPeriod(4L, today, today.plusDays(10)));
        ended.schedule(now());
        ended.activate(now());
        ended.end(now());

        Campaign outOfPeriod = save(draftWithPeriod(5L, today.plusDays(1), today.plusDays(10)));
        outOfPeriod.schedule(now());

        entityManager.flush();

        List<Campaign> result = campaignRepository.findEligibleCampaigns(today);

        assertThat(result).extracting(Campaign::getId)
                .containsExactlyInAnyOrder(scheduled.getId(), active.getId());
    }

    @Test
    void existsByOwnerIdAndStatusNotIn_집행중인_상태만_true다() {
        Long ownerId = 100L;
        Campaign draft = save(draftWithOwner(ownerId, 1L));

        entityManager.flush();

        assertThat(campaignRepository.existsByOwnerIdAndStatusNotIn(
                ownerId, List.of(CampaignStatus.DRAFT, CampaignStatus.ENDED))).isFalse();

        Campaign active = save(draftWithOwner(ownerId, 2L));
        active.schedule(now());
        active.activate(now());
        entityManager.flush();

        assertThat(campaignRepository.existsByOwnerIdAndStatusNotIn(
                ownerId, List.of(CampaignStatus.DRAFT, CampaignStatus.ENDED))).isTrue();
    }

    @Test
    void findDistinctOwnerIdsWithLiveCampaign은_집행중인_점주만_돌려준다() {
        Long liveOwnerId = 200L;
        Campaign active = save(draftWithOwner(liveOwnerId, 1L));
        active.schedule(now());
        active.activate(now());

        Long draftOnlyOwnerId = 201L;
        save(draftWithOwner(draftOnlyOwnerId, 2L));

        entityManager.flush();

        List<Long> result = campaignRepository.findDistinctOwnerIdsWithLiveCampaign(
                List.of(liveOwnerId, draftOnlyOwnerId), List.of(CampaignStatus.DRAFT, CampaignStatus.ENDED));

        assertThat(result).containsExactly(liveOwnerId);
    }

    @Test
    void findByStoreIdAndStatus는_그_가게의_그_상태만_돌려준다() {
        Long storeId = 400L;
        Campaign draft = save(draftWithOwner(10L, storeId));

        entityManager.flush();

        Optional<Campaign> found = campaignRepository.findByStoreIdAndStatus(storeId, CampaignStatus.DRAFT);

        assertThat(found).map(Campaign::getId).contains(draft.getId());
        assertThat(campaignRepository.findByStoreIdAndStatus(storeId, CampaignStatus.ACTIVE)).isEmpty();
    }

    @Test
    void 가게당_DRAFT_캠페인은_하나만_저장할_수_있다() {
        Long storeId = 401L;
        save(draftWithOwner(10L, storeId));
        entityManager.flush();

        Campaign secondDraft = draftWithOwner(11L, storeId);

        assertThatThrownBy(() -> {
            campaignRepository.save(secondDraft);
            entityManager.flush();
        }).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void findPageByOwnerId는_그_점주의_캠페인만_최근_생성_순으로_돌려준다() {
        Long ownerId = 500L;
        Campaign older = save(draftWithOwner(ownerId, 1L));
        Campaign newer = save(draftWithOwner(ownerId, 2L));
        save(draftWithOwner(501L, 3L));
        entityManager.flush();

        List<Campaign> result = campaignRepository.findPageByOwnerId(ownerId, null, 10);

        assertThat(result).extracting(Campaign::getId).containsExactly(newer.getId(), older.getId());
        // 네이티브 쿼리라 AgeGroupListConverter(@Convert)가 엔티티 하이드레이션에서 그대로 적용되는지 확인한다.
        assertThat(result.get(0).getTargetAgeGroups()).containsExactly(AgeGroup.AGE_20S);
    }

    @Test
    void findPageByOwnerId는_커서보다_작은_id만_돌려준다() {
        Long ownerId = 502L;
        Campaign first = save(draftWithOwner(ownerId, 1L));
        Campaign second = save(draftWithOwner(ownerId, 2L));
        entityManager.flush();

        List<Campaign> result = campaignRepository.findPageByOwnerId(ownerId, second.getId(), 10);

        assertThat(result).extracting(Campaign::getId).containsExactly(first.getId());
    }

    /*
     * owner_id 단일 인덱스만으로는 campaign_id < ? 커서 조건과 만나 index_merge(owner_id,
     * PRIMARY) + filesort로 빠진다(실측 확인, V13 마이그레이션 주석). 그 substring-포함 검사는
     * "idx_campaign_owner_id"가 index_merge 표기("intersect(idx_campaign_owner_id,PRIMARY)")
     * 안에도 나타나서 index_merge로 빠져도 통과하는 약점이 있었다(#341 자체 리뷰로 찾음).
     * 그래서 실제 선택된 "key"와 filesort 여부를 정확히 짚어 확인한다.
     */
    @Test
    void findPageByOwnerId의_조회가_복합_인덱스를_filesort_없이_탄다() {
        String plan = explainJson(
                "SELECT * FROM campaign FORCE INDEX (idx_campaign_owner_cursor) "
                        + "WHERE owner_id = 1 AND campaign_id < 100 ORDER BY campaign_id DESC LIMIT 21");

        assertThat(plan).contains("\"key\": \"idx_campaign_owner_cursor\"");
        assertThat(plan).doesNotContain("\"using_filesort\": true");
    }

    @Test
    void findByOwnerIdAndStatusIn은_그_점주의_그_상태만_돌려준다() {
        Long ownerId = 300L;
        Campaign paused = save(draftWithOwner(ownerId, 1L));
        paused.schedule(now());
        paused.activate(now());
        paused.pause(PauseReason.OWNER, now());

        Campaign active = save(draftWithOwner(ownerId, 2L));
        active.schedule(now());
        active.activate(now());

        entityManager.flush();

        List<Campaign> result =
                campaignRepository.findByOwnerIdAndStatusIn(ownerId, List.of(CampaignStatus.PAUSED));

        assertThat(result).extracting(Campaign::getId).containsExactly(paused.getId());
    }

    @Test
    void findByStoreIdIn의_조회가_store_id_인덱스를_탄다() {
        String plan = explainJson("SELECT * FROM campaign WHERE store_id IN (1)");

        assertThat(plan).contains("idx_campaign_store_id");
    }

    @Test
    void findServableOn의_조회가_status_기간_인덱스를_탄다() {
        String plan = explainJson(
                "SELECT * FROM campaign WHERE start_date <= '2026-10-13' AND end_date >= '2026-10-13' "
                        + "AND (status = 'ACTIVE' "
                        + "OR (status = 'PAUSED' AND paused_reason IN ('OWNER', 'NO_POINTS')))");

        assertThat(plan).contains("idx_campaign_status_period");
    }

    @Test
    void findEligibleCampaigns의_조회가_status_기간_인덱스를_탄다() {
        String plan = explainJson(
                "SELECT * FROM campaign WHERE status IN ('SCHEDULED', 'ACTIVE') "
                        + "AND start_date <= '2026-10-13' AND end_date >= '2026-10-13'");

        assertThat(plan).contains("idx_campaign_status_period");
    }

    @Test
    void hasLiveCampaign과_findByOwnerIdAndStatusIn의_조회가_owner_id_인덱스를_탄다() {
        String existsPlan = explainJson("SELECT * FROM campaign WHERE owner_id = 1 AND status NOT IN ('DRAFT', 'ENDED')");
        String statusInPlan = explainJson("SELECT * FROM campaign WHERE owner_id = 1 AND status IN ('PAUSED')");
        String ownerIdsPlan = explainJson(
                "SELECT DISTINCT owner_id FROM campaign WHERE owner_id IN (1, 2) AND status NOT IN ('DRAFT', 'ENDED')");

        assertThat(existsPlan).contains("idx_campaign_owner_id");
        assertThat(statusInPlan).contains("idx_campaign_owner_id");
        assertThat(ownerIdsPlan).contains("idx_campaign_owner_id");
    }

    @Test
    void 시작_전에_기간이_지난_SCHEDULED만_종료_대상으로_고른다() {
        LocalDate businessDate = LocalDate.of(2026, 10, 20);
        Campaign expired = scheduled(draftWithPeriod(9201L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 19)));
        Campaign endsToday = scheduled(draftWithPeriod(9202L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 20)));
        Campaign notYet = scheduled(draftWithPeriod(9203L, LocalDate.of(2026, 10, 25), LocalDate.of(2026, 10, 31)));
        Campaign expiredDraft = save(draftWithPeriod(9204L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 19)));
        entityManager.flush();
        entityManager.clear();

        List<Long> ids = campaignRepository.findScheduledIdsToEnd(businessDate);

        assertThat(ids).contains(expired.getId())
                .doesNotContain(endsToday.getId(), notYet.getId(), expiredDraft.getId());
    }

    private Campaign scheduled(Campaign campaign) {
        campaign.schedule(now());
        return save(campaign);
    }

    private String explainJson(String sql) {
        return (String) entityManager.createNativeQuery("EXPLAIN FORMAT=JSON " + sql).getSingleResult();
    }

    private Campaign save(Campaign campaign) {
        return campaignRepository.save(campaign);
    }

    private Campaign draftWithPeriod(Long storeId, LocalDate startDate, LocalDate endDate) {
        return Campaign.create(
                10L, storeId,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                100, LocalTime.of(11, 0), LocalTime.of(14, 0), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10_000L, startDate, endDate,
                now());
    }

    private Campaign draftWithOwner(Long ownerId, Long storeId) {
        return Campaign.create(
                ownerId, storeId,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                100, LocalTime.of(11, 0), LocalTime.of(14, 0), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10_000L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31),
                now());
    }

    private LocalDateTime now() {
        return LocalDateTime.of(2026, 10, 13, 9, 0);
    }
}
