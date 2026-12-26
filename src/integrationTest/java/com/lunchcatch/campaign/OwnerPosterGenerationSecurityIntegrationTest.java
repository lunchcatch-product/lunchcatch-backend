package com.lunchcatch.campaign;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.auth.Role;
import com.lunchcatch.auth.jwt.JwtTokenProvider;
import com.lunchcatch.campaign.contract.AgeGroup;
import com.lunchcatch.campaign.contract.DiscountTargetType;
import com.lunchcatch.campaign.contract.DiscountType;
import com.lunchcatch.campaign.contract.TargetGender;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.repository.PosterGenerationRepository;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/*
 * 포스터 생성 요청과 상태 조회(#46)의 권한을 실제 입구부터 확인한다. OwnerPosterSecurityIntegrationTest 와 같은 이유로
 * 실제 점주와 관리자 행을 준비하고 클래스 단위 @Transactional 을 NOT_SUPPORTED 로 덮는다.
 * 요청이 S3 와 Codex 까지 가는 성공 경로는 PosterGenerationServiceTest 와 PosterGenerationProcessorTest(단위)가 덮는다.
 * 여기서 다루는 생성 요청의 실패는 모두 S3 를 부르기 전에 걸린다.
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OwnerPosterGenerationSecurityIntegrationTest extends AbstractCampaignIntegrationTest {

    private static final String BODY = """
            {
              "requestId": "req-security-1",
              "foodImageKeys": ["campaigns/1/poster/food.jpg"],
              "venueImageKeys": ["campaigns/1/poster/venue.png"],
              "prompt": "따뜻한 가을 느낌"
            }
            """;

    @Autowired private MockMvc mvc;
    @Autowired private JwtTokenProvider jwt;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PosterGenerationRepository generationRepository;

    private final List<Long> createdStoreIds = new ArrayList<>();
    private final List<Long> createdOwnerIds = new ArrayList<>();
    private final List<Long> createdAdminIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        // poster_generation 이 campaign 을 FK 로 참조해 campaign 보다 먼저 지운다.
        createdStoreIds.forEach(storeId -> jdbc.update("delete from poster_generation where campaign_id in "
                + "(select campaign_id from campaign where store_id = ?)", storeId));
        createdStoreIds.forEach(storeId -> jdbc.update("delete from campaign where store_id = ?", storeId));
        createdOwnerIds.forEach(ownerId -> jdbc.update("delete from owner where owner_id = ?", ownerId));
        createdAdminIds.forEach(adminId -> jdbc.update("delete from admin where admin_id = ?", adminId));
    }

    @Test
    void 토큰이_없으면_생성_요청과_상태_조회가_401이다() throws Exception {
        mvc.perform(post(requestPath(1L)).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH-005"));
        mvc.perform(get(statusPath(1L, 1L)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH-005"));
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"MEMBER", "ADMIN", "SUPER_ADMIN"})
    void 점주가_아닌_토큰은_403이다(Role role) throws Exception {
        Cookie token = nonOwnerToken(role);

        mvc.perform(post(requestPath(1L)).cookie(token).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUTH-006"));
        mvc.perform(get(statusPath(1L, 1L)).cookie(token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUTH-006"));
    }

    @Test
    void 남의_캠페인에는_생성을_요청하지_못하고_저장되지_않는다() throws Exception {
        Long ownerId = createActiveOwner();
        Campaign campaign = campaignRepository.saveAndFlush(draft(createActiveOwner()));

        mvc.perform(post(requestPath(campaign.getId())).cookie(ownerToken(ownerId))
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CAMPAIGN-005"));
        org.assertj.core.api.Assertions.assertThat(
                generationRepository.findByCampaignIdAndRequestId(campaign.getId(), "req-security-1")).isEmpty();
    }

    @Test
    void DRAFT가_아닌_캠페인에는_생성을_요청하지_못한다() throws Exception {
        Long ownerId = createActiveOwner();
        Campaign campaign = campaignRepository.saveAndFlush(draft(ownerId));
        campaign.schedule(LocalDateTime.now());
        campaignRepository.saveAndFlush(campaign);

        mvc.perform(post(requestPath(campaign.getId())).cookie(ownerToken(ownerId))
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CAMPAIGN-006"));
    }

    @Test
    void 본인_캠페인의_생성_요청은_상태를_조회한다() throws Exception {
        Long ownerId = createActiveOwner();
        Campaign campaign = campaignRepository.saveAndFlush(draft(ownerId));
        PosterGeneration generation = generationRepository.saveAndFlush(PosterGeneration.request(campaign.getId(),
                "req-1", List.of("campaigns/1/poster/food.jpg"), List.of("campaigns/1/poster/venue.png"), null));

        mvc.perform(get(statusPath(campaign.getId(), generation.getId())).cookie(ownerToken(ownerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.generationId").value(generation.getId()))
                .andExpect(jsonPath("$.data.campaignId").value(campaign.getId()))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.errorCode").doesNotExist())
                .andExpect(jsonPath("$.data.requestedAt").value(org.hamcrest.Matchers.endsWith("+09:00")));
    }

    @Test
    void 남의_캠페인의_생성_요청은_조회하지_못한다() throws Exception {
        Long ownerId = createActiveOwner();
        Campaign others = campaignRepository.saveAndFlush(draft(createActiveOwner()));
        PosterGeneration generation = generationRepository.saveAndFlush(PosterGeneration.request(others.getId(),
                "req-1", List.of("a"), List.of("b"), null));

        mvc.perform(get(statusPath(others.getId(), generation.getId())).cookie(ownerToken(ownerId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CAMPAIGN-005"));
    }

    @Test
    void 본인_캠페인_경로로_남의_생성_요청_ID를_조회하면_404다() throws Exception {
        Long ownerId = createActiveOwner();
        Campaign mine = campaignRepository.saveAndFlush(draft(ownerId));
        Campaign others = campaignRepository.saveAndFlush(draft(createActiveOwner()));
        PosterGeneration generation = generationRepository.saveAndFlush(PosterGeneration.request(others.getId(),
                "req-1", List.of("a"), List.of("b"), null));

        mvc.perform(get(statusPath(mine.getId(), generation.getId())).cookie(ownerToken(ownerId)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("POSTER-031"));
    }

    private String requestPath(long campaignId) {
        return "/v1/owner/campaigns/" + campaignId + "/poster/generations";
    }

    private String statusPath(long campaignId, long generationId) {
        return requestPath(campaignId) + "/" + generationId;
    }

    private Cookie ownerToken(Long ownerId) {
        return new Cookie("ownerAccessToken", jwt.createAccessToken(ownerId, Role.OWNER, Map.of("issuanceVersion", "0")));
    }

    // 사용자 역할은 계정 존재를 확인하지 않아 임의의 식별자로 충분하다(owner 도메인과 같은 이유).
    private Cookie nonOwnerToken(Role role) {
        if (role == Role.MEMBER) {
            return new Cookie("ownerAccessToken", jwt.createAccessToken(1L, role));
        }
        String loginId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into admin (login_id, password_hash, name, role, status, created_at, updated_at) "
                        + "values (?, ?, ?, ?, 'ACTIVE', ?, ?)",
                loginId, "test-hash", "poster-generation-test-admin", role.name(), now, now);
        Long adminId = jdbc.queryForObject("select admin_id from admin where login_id = ?", Long.class, loginId);
        createdAdminIds.add(adminId);
        return new Cookie("ownerAccessToken", jwt.createAccessToken(adminId, role));
    }

    private Long createActiveOwner() {
        String email = "poster-generation-test-" + System.nanoTime() + "@example.com";
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into owner (email, password_hash, status, created_at, updated_at) "
                + "values (?, 'test-hash', 'ACTIVE', ?, ?)", email, now, now);
        Long ownerId = jdbc.queryForObject("select owner_id from owner where email = ?", Long.class, email);
        createdOwnerIds.add(ownerId);
        return ownerId;
    }

    private Campaign draft(Long ownerId) {
        long storeId = System.nanoTime();
        createdStoreIds.add(storeId);
        return Campaign.create(
                ownerId, storeId,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                50, LocalTime.of(12, 0), LocalTime.of(13, 30), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                null, null, null,
                LocalDateTime.now());
    }
}
