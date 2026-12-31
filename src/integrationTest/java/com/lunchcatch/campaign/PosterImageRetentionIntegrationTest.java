package com.lunchcatch.campaign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.campaign.contract.AgeGroup;
import com.lunchcatch.campaign.contract.DiscountTargetType;
import com.lunchcatch.campaign.contract.DiscountType;
import com.lunchcatch.campaign.contract.TargetGender;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.poster.entity.Poster;
import com.lunchcatch.campaign.poster.job.PosterImageRetentionJob;
import com.lunchcatch.campaign.poster.repository.PosterRepository;
import com.lunchcatch.campaign.poster.service.PosterImageRetentionService;
import com.lunchcatch.global.config.ClockConfig;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/*
 * 채택되지 않은 생성 이미지의 정리(#105)를 실제 MySQL 로 확인한다. 찾는 쿼리(채택된 이미지와 보관 기간 안의 이미지를 거르는 것)와
 * 객체를 지운 뒤 키를 비우는 갱신이 서비스 단위 테스트가 닿지 못하는 자리라 여기서 본다. S3 는 목으로 바꾼다.
 * 시각 입구이고 정리는 요청마다 자기 트랜잭션으로 커밋하므로 클래스 단위 @Transactional 을 NOT_SUPPORTED 로 덮는다.
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PosterImageRetentionIntegrationTest extends AbstractCampaignIntegrationTest {

    private static final LocalDate DATE = LocalDate.now(ClockConfig.ZONE).plusDays(10);

    @MockitoBean private S3Client s3Client;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PosterRepository posterRepository;
    @Autowired private PosterImageRetentionService retention;
    @Autowired private PosterImageRetentionJob job;

    private final List<Long> createdStoreIds = new ArrayList<>();
    private final List<Long> createdOwnerIds = new ArrayList<>();
    private long sequence;

    @BeforeEach
    void resetS3() {
        reset(s3Client);
        jdbc.update("delete from batch_execution_log where job_name = ?", PosterImageRetentionJob.JOB_NAME);
    }

    @AfterEach
    void tearDown() {
        String campaignIds = "(select campaign_id from campaign where store_id = ?)";
        createdStoreIds.forEach(storeId -> {
            jdbc.update("delete from poster_generation where campaign_id in " + campaignIds, storeId);
            jdbc.update("delete from poster where campaign_id in " + campaignIds, storeId);
            jdbc.update("delete from campaign where store_id = ?", storeId);
            jdbc.update("delete from store where store_id = ?", storeId);
        });
        createdOwnerIds.forEach(ownerId -> jdbc.update("delete from owner where owner_id = ?", ownerId));
        jdbc.update("delete from batch_execution_log where job_name = ?", PosterImageRetentionJob.JOB_NAME);
    }

    @Test
    void 뒤_요청이_성공한_지_7일이_지난_옛_이미지만_지우고_채택된_이미지와_기간_안의_이미지는_남긴다() {
        Long campaignId = createCampaign();
        Long oldest = succeeded(campaignId, 20);
        Long superseded = succeeded(campaignId, 10);
        Long recent = succeeded(campaignId, 1);
        savePoster(campaignId, keyOf(campaignId, recent));

        int deleted = retention.purge();

        assertThat(deleted).isEqualTo(1);
        assertThat(deletedKeys()).containsExactly(keyOf(campaignId, oldest));
        assertThat(resultImageKey(oldest)).isNull();
        // 뒤 요청이 7일 안에 성공했으니 보관 기간 안이다
        assertThat(resultImageKey(superseded)).isEqualTo(keyOf(campaignId, superseded));
        assertThat(resultImageKey(recent)).isEqualTo(keyOf(campaignId, recent));
    }

    @Test
    void 오래돼도_포스터가_지금_가리키는_이미지와_뒤_요청이_없는_이미지는_지우지_않는다() {
        Long onlyCampaign = createCampaign();
        Long onlySuccess = succeeded(onlyCampaign, 30);
        savePoster(onlyCampaign, keyOf(onlyCampaign, onlySuccess));
        Long pointedCampaign = createCampaign();
        Long pointed = succeeded(pointedCampaign, 30);
        succeeded(pointedCampaign, 20);
        savePoster(pointedCampaign, keyOf(pointedCampaign, pointed));

        assertThat(retention.purge()).isZero();

        verify(s3Client, org.mockito.Mockito.never()).deleteObject(any(DeleteObjectRequest.class));
        assertThat(resultImageKey(onlySuccess)).isNotNull();
        assertThat(resultImageKey(pointed)).isNotNull();
    }

    @Test
    void 실패한_요청과_결과_키가_없는_과거_요청은_찾지_않는다() {
        Long campaignId = createCampaign();
        insertGeneration(campaignId, "FAILED", "POSTER-035", null, 30);
        insertGeneration(campaignId, "SUCCEEDED", null, null, 25);
        succeeded(campaignId, 20);

        assertThat(retention.purge()).isZero();

        verify(s3Client, org.mockito.Mockito.never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void 삭제가_실패하면_키를_남겨_다음_실행이_다시_지운다() {
        Long campaignId = createCampaign();
        Long oldest = succeeded(campaignId, 20);
        Long latest = succeeded(campaignId, 10);
        savePoster(campaignId, keyOf(campaignId, latest));
        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(500).build());

        assertThat(retention.purge()).isZero();
        assertThat(resultImageKey(oldest)).isEqualTo(keyOf(campaignId, oldest));

        reset(s3Client);
        assertThat(retention.purge()).isEqualTo(1);
        assertThat(resultImageKey(oldest)).isNull();
        assertThat(deletedKeys()).containsExactly(keyOf(campaignId, oldest));
    }

    @Test
    void 정리_작업은_점유하고_지운_건수를_실행_기록에_남긴다() {
        Long campaignId = createCampaign();
        succeeded(campaignId, 20);
        Long latest = succeeded(campaignId, 10);
        savePoster(campaignId, keyOf(campaignId, latest));

        job.purgeDiscardedImages();

        assertThat(jdbc.queryForObject("select processed_count from batch_execution_log where job_name = ?",
                Integer.class, PosterImageRetentionJob.JOB_NAME)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from batch_execution_log where job_name = ?",
                String.class, PosterImageRetentionJob.JOB_NAME)).isEqualTo("SUCCESS");
    }

    private List<String> deletedKeys() {
        ArgumentCaptor<DeleteObjectRequest> delete = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3Client, org.mockito.Mockito.atLeast(0)).deleteObject(delete.capture());
        return delete.getAllValues().stream().map(DeleteObjectRequest::key).toList();
    }

    private String resultImageKey(Long generationId) {
        return jdbc.queryForObject(
                "select result_image_key from poster_generation where poster_generation_id = ?",
                String.class, generationId);
    }

    private String keyOf(Long campaignId, Long generationId) {
        return "campaigns/" + campaignId + "/poster/generated/" + generationId + "-1.png";
    }

    // 지금부터 daysAgo 일 전에 끝난 성공 요청이다. 결과 이미지 키는 요청 번호를 알아야 만들 수 있어 넣은 뒤에 채운다
    private Long succeeded(Long campaignId, int daysAgo) {
        Long id = insertGeneration(campaignId, "SUCCEEDED", null, "pending", daysAgo);
        jdbc.update("update poster_generation set result_image_key = ? where poster_generation_id = ?",
                keyOf(campaignId, id), id);
        return id;
    }

    private Long insertGeneration(Long campaignId, String status, String errorCode, String resultImageKey,
            int daysAgo) {
        LocalDateTime finishedAt = LocalDateTime.now().minusDays(daysAgo);
        jdbc.update("insert into poster_generation (campaign_id, request_id, status, food_image_keys, "
                        + "venue_image_keys, error_code, result_image_key, started_at, finished_at, created_at, updated_at) "
                        + "values (?, ?, ?, '[\"a\"]', '[\"b\"]', ?, ?, ?, ?, ?, ?)",
                campaignId, "req-" + (++sequence) + "-" + System.nanoTime(), status, errorCode, resultImageKey,
                finishedAt, finishedAt, finishedAt, finishedAt);
        return jdbc.queryForObject("select max(poster_generation_id) from poster_generation where campaign_id = ?",
                Long.class, campaignId);
    }

    private void savePoster(Long campaignId, String imageObjectKey) {
        posterRepository.saveAndFlush(Poster.create(campaignId, "제목", "{}", "<p>poster</p>", imageObjectKey));
    }

    private Long createCampaign() {
        String email = "poster-retention-test-" + System.nanoTime() + "@example.com";
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into owner (email, password_hash, status, created_at, updated_at) "
                + "values (?, 'test-hash', 'ACTIVE', ?, ?)", email, now, now);
        Long ownerId = jdbc.queryForObject("select owner_id from owner where email = ?", Long.class, email);
        createdOwnerIds.add(ownerId);
        jdbc.update("insert into store (owner_id, name, category_code, representative_name, created_at, updated_at) "
                        + "values (?, ?, 'KOREAN', ?, ?, ?)",
                ownerId, "poster-retention-test-store-" + System.nanoTime(), "대표자", now, now);
        Long storeId = jdbc.queryForObject("select store_id from store where owner_id = ?", Long.class, ownerId);
        createdStoreIds.add(storeId);
        Campaign campaign = Campaign.create(
                ownerId, storeId,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                50, LocalTime.of(12, 0), LocalTime.of(13, 30), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10_000L, DATE, DATE.plusDays(3),
                now);
        return campaignRepository.saveAndFlush(campaign).getId();
    }
}
