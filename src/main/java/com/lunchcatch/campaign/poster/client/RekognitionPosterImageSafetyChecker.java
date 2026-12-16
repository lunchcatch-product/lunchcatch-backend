package com.lunchcatch.campaign.poster.client;

import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.global.logging.FailureLogDetails;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.rekognition.RekognitionClient;
import software.amazon.awssdk.services.rekognition.model.DetectModerationLabelsRequest;
import software.amazon.awssdk.services.rekognition.model.Image;
import software.amazon.awssdk.services.rekognition.model.ModerationLabel;
import software.amazon.awssdk.services.rekognition.model.S3Object;

/*
 * 생성한 이미지에 부적절한 내용이 있는지 Rekognition DetectModerationLabels 로 본다(#104).
 * 설정한 신뢰도 이상으로 나온 라벨 가운데 막을 라벨 목록(blocked-moderation-labels.txt)에 있는 이름(라벨 이름이나 그 바로 위 범주 이름)이 하나라도 있으면 BLOCKED 다.
 * 외부 호출이 실패하거나 시간을 넘기면 예외를 올리지 않고 TOOL_FAILURE 로 돌려준다. 그 결과로 무엇을 할지는 부르는 쪽이 정한다.
 * 막힌 라벨 이름과 신뢰도만 로그에 남기고 점주에게는 알리지 않는다.
 * local 과 test 프로필에서는 뜨지 않고 FakePosterImageSafetyChecker 가 대신한다. 그 밖의 프로필에서는 항상 이 구현이 뜬다.
 */
@Slf4j
@Component
@Profile("!(local | test)")
public class RekognitionPosterImageSafetyChecker implements PosterImageSafetyChecker {

    static final String BLOCKED_LABELS_PATH = "classpath:campaign/safety/blocked-moderation-labels.txt";

    private final RekognitionClient rekognitionClient;
    private final String mediaBucket;
    private final float minConfidence;
    private final Set<String> blockedLabels;

    @Autowired
    public RekognitionPosterImageSafetyChecker(RekognitionClient rekognitionClient,
            @Value("${s3.media-bucket}") String mediaBucket, PosterGenerationProperties properties) {
        this(rekognitionClient, mediaBucket, properties.safetyMinConfidence(), BLOCKED_LABELS_PATH);
    }

    RekognitionPosterImageSafetyChecker(RekognitionClient rekognitionClient, String mediaBucket, float minConfidence,
            String blockedLabelsLocation) {
        this.rekognitionClient = rekognitionClient;
        this.mediaBucket = mediaBucket;
        this.minConfidence = minConfidence;
        this.blockedLabels = loadLabels(blockedLabelsLocation);
    }

    @Override
    public PosterImageSafety check(String objectKey) {
        List<ModerationLabel> blocked;
        try {
            blocked = rekognitionClient.detectModerationLabels(DetectModerationLabelsRequest.builder()
                            .image(Image.builder()
                                    .s3Object(S3Object.builder().bucket(mediaBucket).name(objectKey).build())
                                    .build())
                            .minConfidence(minConfidence)
                            .build())
                    .moderationLabels().stream()
                    .filter(label -> blockedLabels.contains(normalize(label.name()))
                            || blockedLabels.contains(normalize(label.parentName())))
                    .toList();
        } catch (SdkException e) {
            // 권한 누락처럼 매번 실패하는 상황을 로그에서 알아보게 예외 메시지 대신 원인 정보를 남긴다. 지표는 #105 에서 더한다
            log.warn("event=POSTER_IMAGE_SAFETY_CHECK_FAILED objectKey={} details={}", objectKey,
                    FailureLogDetails.from(e));
            return PosterImageSafety.TOOL_FAILURE;
        }
        if (blocked.isEmpty()) {
            return PosterImageSafety.SAFE;
        }
        log.info("event=POSTER_IMAGE_SAFETY_BLOCKED objectKey={} labels={}", objectKey,
                blocked.stream().map(label -> label.name() + ":" + label.confidence()).toList());
        return PosterImageSafety.BLOCKED;
    }

    Set<String> blockedLabels() {
        return blockedLabels;
    }

    private static String normalize(String name) {
        return name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
    }

    private static Set<String> loadLabels(String location) {
        Resource resource = new DefaultResourceLoader().getResource(location);
        if (!resource.exists()) {
            throw new IllegalStateException("blocked moderation labels file not found: " + location);
        }
        try (InputStream in = resource.getInputStream()) {
            Set<String> labels = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .map(RekognitionPosterImageSafetyChecker::normalize)
                    .collect(Collectors.toUnmodifiableSet());
            if (labels.isEmpty()) {
                throw new IllegalStateException("blocked moderation labels file is empty: " + location);
            }
            return labels;
        } catch (IOException e) {
            throw new UncheckedIOException("blocked moderation labels file could not be read: " + location, e);
        }
    }
}
