package com.lunchcatch.campaign.poster.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * 포스터 생성(#46)의 설정이다. 키는 {@code campaign.poster-generation.*} 이다.
 *
 * @param enabled            꺼져 있으면 접수 단계에서 모델을 부르지 않고 요청을 POSTER-032 로 끝낸다(#106). 장애나 계정 정지 때 끄는 용도다
 * @param rateLimitPerMinute 점주 한 명이 1분에 보낼 수 있는 생성 요청 수
 * @param rateLimitPerDay    점주 한 명이 하루(한국 시간 자정에 초기화)에 보낼 수 있는 생성 요청 수
 * @param concurrency        서버 한 대가 동시에 띄우는 Codex 수. 넘는 요청은 PENDING 으로 기다린다
 * @param codexCommand       Codex CLI 실행 파일. 비어 있으면 CodexPosterImageGenerator 대신 FakePosterImageGenerator 가 뜬다(#106)
 * @param codexTimeout       Codex 실행 한 번의 시간 제한
 * @param textRetries        생성 이미지에서 글자가 검출되거나 안전 검사에 걸렸을 때 다시 생성하는 횟수. 두 검사가 함께 쓴다
 * @param safetyMinConfidence 안전 검사가 라벨을 받아들이는 최소 신뢰도(0 이상 100 이하). Rekognition 의 MinConfidence 로 넘긴다. 높을수록 더 많이 통과시킨다
 * @param unfinishedTimeout  요청 시각부터 이만큼 지나도 끝나지 않은 요청을 정리 작업이 실패로 끝낸다
 * @param cleanupInterval    정리 작업이 앞 실행이 끝난 뒤 다시 도는 간격
 * @param imageRetention     채택되지 않은 생성 이미지를 지우기 전에 두는 기간. 뒤 요청이 성공해 포스터가 새 이미지를 가리킨 때부터 센다. 0 이하면 시작을 거부한다
 * @param imageCleanupBatchSize 04:00 이미지 정리가 한 번에 읽어 지우는 요청 수
 */
@Validated
@ConfigurationProperties(prefix = "campaign.poster-generation")
public record PosterGenerationProperties(
        boolean enabled,
        @Positive int rateLimitPerMinute,
        @Positive int rateLimitPerDay,
        @Positive int concurrency,
        String codexCommand,
        @NotNull Duration codexTimeout,
        @PositiveOrZero int textRetries,
        @DecimalMin("0") @DecimalMax("100") float safetyMinConfidence,
        @NotNull Duration unfinishedTimeout,
        @NotNull Duration cleanupInterval,
        @NotNull Duration imageRetention,
        @Positive int imageCleanupBatchSize
) {

    public PosterGenerationProperties {
        if (imageRetention != null && (imageRetention.isZero() || imageRetention.isNegative())) {
            throw new IllegalArgumentException(
                    "campaign.poster-generation.image-retention 은 0 보다 길어야 한다: " + imageRetention);
        }
    }
}
