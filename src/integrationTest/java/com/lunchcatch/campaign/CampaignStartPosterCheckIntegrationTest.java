package com.lunchcatch.campaign;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.campaign.contract.AgeGroup;
import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.contract.DiscountTargetType;
import com.lunchcatch.campaign.contract.DiscountType;
import com.lunchcatch.campaign.contract.TargetGender;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.job.CampaignStartJob;
import com.lunchcatch.campaign.poster.entity.ModerationFailReason;
import com.lunchcatch.campaign.poster.entity.Poster;
import com.lunchcatch.campaign.poster.entity.PosterModerationResult;
import com.lunchcatch.campaign.poster.repository.PosterModerationResultRepository;
import com.lunchcatch.campaign.poster.repository.PosterRepository;
import com.lunchcatch.global.config.ClockConfig;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/*
 * 00:00 시작 배치(CampaignStartJob)가 포스터와 그 포스터의 검수 PASS 를 확인하는지 실제 입구부터 DB 재조회까지 확인한다(#102).
 *
 * 배치는 캠페인마다 자기 트랜잭션으로 커밋하므로 클래스 단위 @Transactional 을 NOT_SUPPORTED 로 덮는다. 시각 입구라 권한은
 * 보지 않는다. 같은 영업일에 두 번 불러도 결과가 같은지는 CampaignStatusService 의 멱등 규칙이고 여기서 다시 보지 않는다.
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CampaignStartPosterCheckIntegrationTest extends AbstractCampaignIntegrationTest {

    private static final LocalDate BUSINESS_DATE = LocalDate.now(ClockConfig.ZONE).plusDays(1);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private CampaignStartJob startJob;
    @Autowired private PosterRepository posterRepository;
    @Autowired private PosterModerationResultRepository moderationResultRepository;

    private final List<Long> createdStoreIds = new ArrayList<>();
    private final List<Long> createdOwnerIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        String campaignIds = "(select campaign_id from campaign where store_id = ?)";
        createdStoreIds.forEach(storeId -> {
            jdbc.update("delete from poster_moderation_result where poster_id in"
                    + " (select poster_id from poster where campaign_id in " + campaignIds + ")", storeId);
            jdbc.update("delete from poster where campaign_id in " + campaignIds, storeId);
            jdbc.update("delete from campaign_status_log where campaign_id in " + campaignIds, storeId);
            jdbc.update("delete from store_campaign_summary where store_id = ?", storeId);
            jdbc.update("delete from campaign where store_id = ?", storeId);
            jdbc.update("delete from store where store_id = ?", storeId);
        });
        createdOwnerIds.forEach(ownerId -> jdbc.update("delete from owner where owner_id = ?", ownerId));
    }

    @Test
    void 포스터가_없는_SCHEDULED는_시작하지_않고_기존_ACTIVE도_종료하지_않고_DRAFT로_되돌린다() {
        Long ownerId = createActiveOwner();
        Long storeId = createStore(ownerId);
        Long existingActiveId = saveActive(ownerId, storeId);
        Long scheduledId = saveScheduled(ownerId, storeId);

        startJob.run(BUSINESS_DATE);

        assertThat(statusOf(scheduledId)).isEqualTo(CampaignStatus.DRAFT);
        assertThat(statusOf(existingActiveId)).isEqualTo(CampaignStatus.ACTIVE);
        Map<String, Object> log = jdbc.queryForMap(
                "select from_status, to_status, actor_type, reason from campaign_status_log where campaign_id = ?",
                scheduledId);
        assertThat(log).containsEntry("from_status", "SCHEDULED")
                .containsEntry("to_status", "DRAFT")
                .containsEntry("actor_type", "SYSTEM");
        assertThat((String) log.get("reason")).contains("포스터가 없");
    }

    @Test
    void 포스터는_있지만_검수_결과가_없으면_시작하지_않고_기존_ACTIVE도_종료하지_않는다() {
        Long ownerId = createActiveOwner();
        Long storeId = createStore(ownerId);
        Long existingActiveId = saveActive(ownerId, storeId);
        Long scheduledId = saveScheduled(ownerId, storeId);
        savePoster(scheduledId);

        startJob.run(BUSINESS_DATE);

        assertThat(statusOf(scheduledId)).isEqualTo(CampaignStatus.DRAFT);
        assertThat(statusOf(existingActiveId)).isEqualTo(CampaignStatus.ACTIVE);
    }

    @Test
    void 마지막_검수_결과가_FAIL이면_앞선_PASS가_있어도_시작하지_않는다() {
        Long ownerId = createActiveOwner();
        Long storeId = createStore(ownerId);
        Long existingActiveId = saveActive(ownerId, storeId);
        Long scheduledId = saveScheduled(ownerId, storeId);
        Long posterId = savePoster(scheduledId);
        moderationResultRepository.saveAndFlush(PosterModerationResult.pass(posterId));
        moderationResultRepository.saveAndFlush(
                PosterModerationResult.fail(posterId, List.of(ModerationFailReason.TEXT_RATIO_EXCEEDED)));

        startJob.run(BUSINESS_DATE);

        assertThat(statusOf(scheduledId)).isEqualTo(CampaignStatus.DRAFT);
        assertThat(statusOf(existingActiveId)).isEqualTo(CampaignStatus.ACTIVE);
    }

    @Test
    void 마지막_검수_결과가_PASS면_시작하고_기존_ACTIVE를_종료한다() {
        Long ownerId = createActiveOwner();
        Long storeId = createStore(ownerId);
        Long existingActiveId = saveActive(ownerId, storeId);
        Long scheduledId = saveScheduled(ownerId, storeId);
        Long posterId = savePoster(scheduledId);
        moderationResultRepository.saveAndFlush(
                PosterModerationResult.fail(posterId, List.of(ModerationFailReason.TEXT_RATIO_EXCEEDED)));
        moderationResultRepository.saveAndFlush(PosterModerationResult.pass(posterId));

        startJob.run(BUSINESS_DATE);

        assertThat(statusOf(scheduledId)).isEqualTo(CampaignStatus.ACTIVE);
        assertThat(statusOf(existingActiveId)).isEqualTo(CampaignStatus.ENDED);
    }

    private CampaignStatus statusOf(Long campaignId) {
        return campaignRepository.findById(campaignId).orElseThrow().getStatus();
    }

    private Long savePoster(Long campaignId) {
        return posterRepository.saveAndFlush(
                Poster.create(campaignId, "제목", "{}", "<p>poster</p>", "poster/" + campaignId + ".png")).getId();
    }

    private Long createActiveOwner() {
        String email = "campaign-start-poster-test-" + System.nanoTime() + "@example.com";
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into owner (email, password_hash, status, created_at, updated_at) "
                + "values (?, 'test-hash', 'ACTIVE', ?, ?)", email, now, now);
        Long ownerId = jdbc.queryForObject("select owner_id from owner where email = ?", Long.class, email);
        createdOwnerIds.add(ownerId);
        return ownerId;
    }

    private Long createStore(Long ownerId) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into store (owner_id, name, category_code, representative_name, created_at, updated_at) "
                        + "values (?, ?, 'KOREAN', ?, ?, ?)",
                ownerId, "campaign-start-poster-test-store-" + System.nanoTime(), "대표자", now, now);
        Long storeId = jdbc.queryForObject("select store_id from store where owner_id = ?", Long.class, ownerId);
        createdStoreIds.add(storeId);
        return storeId;
    }

    private Campaign draft(Long ownerId, Long storeId) {
        return Campaign.create(
                ownerId, storeId,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                50, LocalTime.of(12, 0), LocalTime.of(13, 30), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10_000L, BUSINESS_DATE, BUSINESS_DATE.plusDays(3),
                LocalDateTime.now());
    }

    private Long saveScheduled(Long ownerId, Long storeId) {
        Campaign campaign = draft(ownerId, storeId);
        campaign.schedule(LocalDateTime.now());
        return campaignRepository.saveAndFlush(campaign).getId();
    }

    private Long saveActive(Long ownerId, Long storeId) {
        Campaign campaign = draft(ownerId, storeId);
        campaign.schedule(LocalDateTime.now());
        campaign.activate(LocalDateTime.now());
        return campaignRepository.saveAndFlush(campaign).getId();
    }
}
