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

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    private PosterGeneration(Long campaignId, String requestId, List<String> foodImageKeys,
            List<String> venueImageKeys, String prompt) {
        this.campaignId = Objects.requireNonNull(campaignId, "campaignId");
        this.requestId = Objects.requireNonNull(requestId, "requestId");
        this.foodImageKeys = List.copyOf(foodImageKeys);
        this.venueImageKeys = List.copyOf(venueImageKeys);
        this.prompt = prompt;
        this.status = PosterGenerationStatus.PENDING;
    }

    public static PosterGeneration request(Long campaignId, String requestId, List<String> foodImageKeys,
            List<String> venueImageKeys, String prompt) {
        return new PosterGeneration(campaignId, requestId, foodImageKeys, venueImageKeys, prompt);
    }

    public void start(LocalDateTime now) {
        if (status != PosterGenerationStatus.PENDING) {
            throw new IllegalStateException("poster generation is not pending: " + status);
        }
        this.status = PosterGenerationStatus.RUNNING;
        this.startedAt = now;
    }

    public void succeed(LocalDateTime now) {
        requireRunning();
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
