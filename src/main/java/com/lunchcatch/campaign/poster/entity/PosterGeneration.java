package com.lunchcatch.campaign.poster.entity;

import com.lunchcatch.global.entity.BaseTimeEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

// 점주의 포스터 생성 요청 한 건이고, 상태는 PENDING 에서 RUNNING 을 거쳐 SUCCEEDED 나 FAILED 로만 간다.
@Entity
@Table(name = "poster_generation")
@AttributeOverride(name = "id", column = @Column(name = "poster_generation_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PosterGeneration extends BaseTimeEntity {

    public static final int REQUEST_ID_MAX_LENGTH = 64;
    public static final int MAX_FOOD_PHOTOS = 3;
    public static final int MAX_VENUE_PHOTOS = 2;
    public static final int RESULT_IMAGE_KEY_MAX_LENGTH = 255;

    @Column(name = "campaign_id", nullable = false)
    private Long campaignId;

    @Column(name = "request_id", nullable = false, length = REQUEST_ID_MAX_LENGTH)
    private String requestId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PosterGenerationStatus status;

    @Convert(converter = StringListJsonConverter.class)
    @Column(name = "food_image_keys", columnDefinition = "json", nullable = false)
    private List<String> foodImageKeys;

    @Convert(converter = StringListJsonConverter.class)
    @Column(name = "venue_image_keys", columnDefinition = "json", nullable = false)
    private List<String> venueImageKeys;

    @Column(columnDefinition = "TEXT")
    private String prompt;

    @Column(name = "error_code", length = 20)
    private String errorCode;

    /*
     * 성공한 요청이 만든 이미지의 S3 키다. 실패한 요청과 이 열이 생기기 전의 요청은 NULL 이다.
     * 보관 기간이 지나 정리 작업이 그 객체를 지우면 이 열도 비운다.
     */
    @Column(name = "result_image_key", length = RESULT_IMAGE_KEY_MAX_LENGTH)
    private String resultImageKey;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    private PosterGeneration(Long campaignId, String requestId, List<String> foodImageKeys,
            List<String> venueImageKeys, String prompt) {
        this.campaignId = Objects.requireNonNull(campaignId, "campaignId");
        this.requestId = requireRequestId(requestId);
        this.foodImageKeys = requirePhotos(foodImageKeys, MAX_FOOD_PHOTOS, "foodImageKeys");
        this.venueImageKeys = requirePhotos(venueImageKeys, MAX_VENUE_PHOTOS, "venueImageKeys");
        this.prompt = prompt;
        this.status = PosterGenerationStatus.PENDING;
    }

    public static PosterGeneration request(Long campaignId, String requestId, List<String> foodImageKeys,
            List<String> venueImageKeys, String prompt) {
        return new PosterGeneration(campaignId, requestId, foodImageKeys, venueImageKeys, prompt);
    }

    private static String requireRequestId(String requestId) {
        if (requestId == null || requestId.isBlank() || requestId.length() > REQUEST_ID_MAX_LENGTH) {
            throw new IllegalArgumentException("requestId must be 1 to " + REQUEST_ID_MAX_LENGTH + " characters");
        }
        return requestId;
    }

    private static String requireResultImageKey(String resultImageKey) {
        if (resultImageKey == null || resultImageKey.isBlank() || resultImageKey.length() > RESULT_IMAGE_KEY_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "resultImageKey must be 1 to " + RESULT_IMAGE_KEY_MAX_LENGTH + " characters");
        }
        return resultImageKey;
    }

    private static List<String> requirePhotos(List<String> objectKeys, int max, String name) {
        if (objectKeys == null || objectKeys.isEmpty() || objectKeys.size() > max) {
            throw new IllegalArgumentException(name + " must have 1 to " + max + " photos");
        }
        return List.copyOf(objectKeys);
    }

    public void start(LocalDateTime now) {
        if (status != PosterGenerationStatus.PENDING) {
            throw new IllegalStateException("poster generation is not pending: " + status);
        }
        this.status = PosterGenerationStatus.RUNNING;
        this.startedAt = now;
    }

    // 처리하지 않고 접수 단계에서 끝낸다. started_at 은 비워 둔다
    public void reject(PosterGenerationFailure failure, LocalDateTime now) {
        if (status != PosterGenerationStatus.PENDING) {
            throw new IllegalStateException("poster generation is not pending: " + status);
        }
        this.status = PosterGenerationStatus.FAILED;
        this.errorCode = failure.code();
        this.finishedAt = now;
    }

    public void succeed(String resultImageKey, LocalDateTime now) {
        requireRunning();
        this.resultImageKey = requireResultImageKey(resultImageKey);
        this.status = PosterGenerationStatus.SUCCEEDED;
        this.finishedAt = now;
    }

    public void fail(PosterGenerationFailure failure, LocalDateTime now) {
        requireRunning();
        this.status = PosterGenerationStatus.FAILED;
        this.errorCode = failure.code();
        this.finishedAt = now;
    }

    private void requireRunning() {
        if (status != PosterGenerationStatus.RUNNING) {
            throw new IllegalStateException("poster generation is not running: " + status);
        }
    }
}
