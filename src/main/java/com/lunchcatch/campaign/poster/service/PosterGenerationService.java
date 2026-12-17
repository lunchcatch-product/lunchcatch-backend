package com.lunchcatch.campaign.poster.service;

import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.exception.CampaignErrorCode;
import com.lunchcatch.campaign.exception.CampaignException;
import com.lunchcatch.campaign.exception.PosterErrorCode;
import com.lunchcatch.campaign.poster.PosterGenerationMetrics;
import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.campaign.poster.dto.PosterGenerationRequest;
import com.lunchcatch.campaign.poster.dto.PosterGenerationResponse;
import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.entity.PosterGenerationFailure;
import com.lunchcatch.campaign.poster.entity.PosterGenerationStatus;
import com.lunchcatch.campaign.poster.repository.PosterGenerationRepository;
import com.lunchcatch.campaign.repository.CampaignRepository;
import com.lunchcatch.campaign.poster.PosterPromptValidator;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.owner.contract.OwnerAccountStatus;
import com.lunchcatch.owner.contract.OwnerStatusQuery;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/*
 * 포스터 생성 요청의 접수와 상태 조회다(#46). 처리 순서와 정한 이유는 poster-api-design.md 의 두 절이 갖는다.
 * 요청은 행 하나를 PENDING 으로 저장하고 커밋한 뒤 PosterGenerationProcessor 에 넘기고 바로 돌아간다.
 */
@Slf4j
@Service
public class PosterGenerationService {

    private static final List<PosterGenerationStatus> UNFINISHED =
            List.of(PosterGenerationStatus.PENDING, PosterGenerationStatus.RUNNING);

    private final PosterGenerationRepository generationRepository;
    private final CampaignRepository campaignRepository;
    private final OwnerStatusQuery ownerStatusQuery;
    private final PosterGenerationRateLimiter rateLimiter;
    private final PosterPromptValidator promptValidator;
    private final PosterUploadService posterUploadService;
    private final PosterGenerationProcessor processor;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final Duration unfinishedTimeout;
    private final boolean enabled;
    private final PosterGenerationMetrics metrics;

    public PosterGenerationService(
            PosterGenerationRepository generationRepository, CampaignRepository campaignRepository,
            OwnerStatusQuery ownerStatusQuery, PosterGenerationRateLimiter rateLimiter,
            PosterPromptValidator promptValidator, PosterUploadService posterUploadService,
            PosterGenerationProcessor processor, TransactionTemplate transactionTemplate, Clock clock,
            PosterGenerationProperties properties, PosterGenerationMetrics metrics) {
        this.generationRepository = generationRepository;
        this.campaignRepository = campaignRepository;
        this.ownerStatusQuery = ownerStatusQuery;
        this.rateLimiter = rateLimiter;
        this.promptValidator = promptValidator;
        this.posterUploadService = posterUploadService;
        this.processor = processor;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.unfinishedTimeout = properties.unfinishedTimeout();
        this.enabled = properties.enabled();
        this.metrics = metrics;
    }

    public PosterGenerationResponse request(Long ownerId, Long campaignId, PosterGenerationRequest request) {
        // 같은 requestId 의 재요청도 남의 캠페인이면 처음 요청을 돌려주지 않게 소유부터 확인한다.
        Campaign campaign = findOwned(ownerId, campaignId);
        Optional<PosterGeneration> replay =
                generationRepository.findByCampaignIdAndRequestId(campaignId, request.requestId());
        if (replay.isPresent()) {
            return toResponse(replay.get());
        }

        requireActiveOwner(ownerId);
        requireDraft(campaign);
        rateLimiter.checkLimit(ownerId);
        validatePhotoCount(request);
        /*
         * 꺼져 있어도 요청 문구와 사진 키의 범위는 검사한다. 검사하지 않은 값이 실패 기록에 남지 않게 하려는 것이다.
         * S3 확인(HeadObject)만 건너뛰어 S3 가 멈춰도 POSTER-032 로 끝낼 수 있다. 사진 개수는 저장하는 행의 불변식이라 먼저 본다.
         */
        if (request.prompt() != null) {
            promptValidator.validate(request.prompt());
        }
        if (enabled) {
            request.foodImageKeys().forEach(key -> posterUploadService.verifyUploadedPhoto(campaignId, key));
            request.venueImageKeys().forEach(key -> posterUploadService.verifyUploadedPhoto(campaignId, key));
        } else {
            request.foodImageKeys().forEach(key -> posterUploadService.validatePhotoKey(campaignId, key));
            request.venueImageKeys().forEach(key -> posterUploadService.validatePhotoKey(campaignId, key));
        }

        Saved saved = transactionTemplate.execute(status -> save(ownerId, campaignId, request));
        if (saved.created()) {
            processor.dispatch(saved.generation().getId());
        }
        return toResponse(saved.generation());
    }

    @Transactional(readOnly = true)
    public PosterGenerationResponse find(Long ownerId, Long campaignId, Long generationId) {
        findOwned(ownerId, campaignId);
        return generationRepository.findByIdAndCampaignId(generationId, campaignId)
                .map(this::toResponse)
                .orElseThrow(() -> new CampaignException(PosterErrorCode.GENERATION_NOT_FOUND));
    }

    /*
     * 서버가 내려가 끝나지 않은 채 남은 요청을 POSTER-032 로 끝낸다. 배치 서버의 PosterGenerationCleanupJob 이 부른다.
     * 그 요청을 맡았던 서버만 generationId 를 알아 다른 서버가 이어서 처리할 수 없다. 점주는 새 requestId 로 다시 요청한다.
     */
    @Transactional
    public int failUnfinished() {
        LocalDateTime now = LocalDateTime.now(clock);
        int failed = generationRepository.failUnfinishedBefore(
                now.minus(unfinishedTimeout), PosterGenerationFailure.GENERATION_FAILED.code(), now);
        if (failed > 0) {
            metrics.failed(PosterGenerationFailure.GENERATION_FAILED, failed);
        }
        return failed;
    }

    /*
     * 캠페인을 잠가 같은 캠페인의 요청 둘이 동시에 와도 하나만 저장되게 한다.
     * 잠금을 기다리는 사이 같은 requestId 가 먼저 저장됐을 수 있어 다시 본다.
     * 이미 접수된 요청은 실행 순서와 상관없이 같은 응답을 받게 DRAFT 보다 먼저 본다.
     */
    private Saved save(Long ownerId, Long campaignId, PosterGenerationRequest request) {
        Campaign campaign = campaignRepository.findByIdForUpdate(campaignId)
                .filter(found -> found.getOwnerId().equals(ownerId))
                .orElseThrow(() -> new CampaignException(CampaignErrorCode.CAMPAIGN_NOT_OWNED));
        Optional<PosterGeneration> replay =
                generationRepository.findByCampaignIdAndRequestId(campaignId, request.requestId());
        if (replay.isPresent()) {
            return new Saved(replay.get(), false);
        }
        requireDraft(campaign);
        if (generationRepository.existsByCampaignIdAndStatusIn(campaignId, UNFINISHED)) {
            throw new CampaignException(PosterErrorCode.GENERATION_IN_PROGRESS);
        }
        PosterGeneration generation = generationRepository.save(PosterGeneration.request(campaignId,
                request.requestId(), request.foodImageKeys(), request.venueImageKeys(), request.prompt()));
        if (!enabled) {
            // 끈 동안 온 요청이다. POSTER-032 는 요청이 끝난 뒤의 실패 코드라 HTTP 오류로 보내지 않고 FAILED 로 접수한다.
            generation.reject(PosterGenerationFailure.GENERATION_FAILED, LocalDateTime.now(clock));
            metrics.failed(PosterGenerationFailure.GENERATION_FAILED);
            log.warn("event=POSTER_GENERATION_DISABLED generationId={} campaignId={}", generation.getId(), campaignId);
            return new Saved(generation, false);
        }
        return new Saved(generation, true);
    }

    private void validatePhotoCount(PosterGenerationRequest request) {
        int food = request.foodImageKeys().size();
        int venue = request.venueImageKeys().size();
        if (food < 1 || food > PosterGeneration.MAX_FOOD_PHOTOS
                || venue < 1 || venue > PosterGeneration.MAX_VENUE_PHOTOS) {
            throw new CampaignException(PosterErrorCode.POSTER_PHOTO_COUNT_INVALID);
        }
    }

    private Campaign findOwned(Long ownerId, Long campaignId) {
        return campaignRepository.findById(campaignId)
                .filter(found -> found.getOwnerId().equals(ownerId))
                .orElseThrow(() -> new CampaignException(CampaignErrorCode.CAMPAIGN_NOT_OWNED));
    }

    private void requireDraft(Campaign campaign) {
        if (campaign.getStatus() != CampaignStatus.DRAFT) {
            throw new CampaignException(CampaignErrorCode.CAMPAIGN_STATE_NOT_ALLOWED);
        }
    }

    private void requireActiveOwner(Long ownerId) {
        if (ownerStatusQuery.findCurrentStatus(ownerId).orElse(null) != OwnerAccountStatus.ACTIVE) {
            throw new CampaignException(CampaignErrorCode.OWNER_NOT_ACTIVE);
        }
    }

    private PosterGenerationResponse toResponse(PosterGeneration generation) {
        return PosterGenerationResponse.from(generation, ClockConfig.ZONE);
    }

    private record Saved(PosterGeneration generation, boolean created) {
    }
}
