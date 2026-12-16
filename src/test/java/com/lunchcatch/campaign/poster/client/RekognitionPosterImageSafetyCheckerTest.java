package com.lunchcatch.campaign.poster.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.services.rekognition.RekognitionClient;
import software.amazon.awssdk.services.rekognition.model.DetectModerationLabelsRequest;
import software.amazon.awssdk.services.rekognition.model.DetectModerationLabelsResponse;
import software.amazon.awssdk.services.rekognition.model.InvalidImageFormatException;
import software.amazon.awssdk.services.rekognition.model.ModerationLabel;
import software.amazon.awssdk.services.rekognition.model.RekognitionException;

@ExtendWith(MockitoExtension.class)
class RekognitionPosterImageSafetyCheckerTest {

    private static final String OBJECT_KEY = "campaigns/1/poster/generated/1-1.png";

    @Mock
    private RekognitionClient rekognitionClient;

    @TempDir
    Path tempDir;

    private RekognitionPosterImageSafetyChecker checker;

    @BeforeEach
    void setUp() throws IOException {
        Path terms = Files.writeString(tempDir.resolve("blocked.txt"), """
                # 주석이다
                Explicit

                Graphic Violence
                Pills
                """);
        checker = new RekognitionPosterImageSafetyChecker(rekognitionClient, "media-bucket", 80f, terms.toUri().toString());
    }

    @Test
    @DisplayName("막을 라벨이 나오면 BLOCKED 이다")
    void 막을_라벨이_나오면_막는다() {
        givenLabels(label("Explicit", null, 95f));

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.BLOCKED);
    }

    @Test
    @DisplayName("라벨 이름은 목록에 없고 바로 위 범주 이름만 목록에 있어도 BLOCKED 이다")
    void 부모_라벨만_목록에_있어도_막는다() {
        givenLabels(label("Explicit Nudity", "Explicit", 95f));

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.BLOCKED);
    }

    @Test
    @DisplayName("라벨 이름은 대소문자와 앞뒤 공백을 가리지 않고 맞춘다")
    void 라벨_이름은_대소문자를_가리지_않는다() {
        givenLabels(label("graphic violence", null, 90f));

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.BLOCKED);
    }

    @Test
    @DisplayName("설정에 없는 라벨만 나오면 SAFE 이다. 술과 흡연은 막지 않는다")
    void 설정에_없는_라벨은_통과한다() {
        givenLabels(label("Alcohol", null, 99f), label("Alcoholic Beverages", "Alcohol", 99f),
                label("Drugs & Tobacco", null, 99f), label("Smoking", "Drugs & Tobacco Paraphernalia & Use", 99f));

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.SAFE);
    }

    @Test
    @DisplayName("라벨이 하나도 없으면 SAFE 이다")
    void 라벨이_없으면_통과한다() {
        givenLabels();

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.SAFE);
    }

    @Test
    @DisplayName("신뢰도 기준을 MinConfidence 로 넘기고 올린 이미지의 S3 위치를 읽게 한다")
    void 신뢰도_기준과_이미지_위치를_넘긴다() {
        givenLabels();

        checker.check(OBJECT_KEY);

        ArgumentCaptor<DetectModerationLabelsRequest> request =
                ArgumentCaptor.forClass(DetectModerationLabelsRequest.class);
        verify(rekognitionClient).detectModerationLabels(request.capture());
        assertThat(request.getValue().minConfidence()).isEqualTo(80f);
        assertThat(request.getValue().image().s3Object().bucket()).isEqualTo("media-bucket");
        assertThat(request.getValue().image().s3Object().name()).isEqualTo(OBJECT_KEY);
    }

    @Test
    @DisplayName("설정한 신뢰도 기준이 그대로 MinConfidence 가 된다")
    void 설정한_신뢰도_기준을_따른다() {
        RekognitionPosterImageSafetyChecker strict = new RekognitionPosterImageSafetyChecker(
                rekognitionClient, "media-bucket", 95.5f, tempDir.resolve("blocked.txt").toUri().toString());
        givenLabels();

        strict.check(OBJECT_KEY);

        ArgumentCaptor<DetectModerationLabelsRequest> request =
                ArgumentCaptor.forClass(DetectModerationLabelsRequest.class);
        verify(rekognitionClient).detectModerationLabels(request.capture());
        assertThat(request.getValue().minConfidence()).isEqualTo(95.5f);
    }

    @Test
    @DisplayName("막을 라벨 목록은 파일에서 읽어 코드 변경 없이 바뀐다")
    void 막을_라벨_목록은_파일을_따른다() throws IOException {
        Path other = Files.writeString(tempDir.resolve("other.txt"), "Gambling\n");
        RekognitionPosterImageSafetyChecker gambling =
                new RekognitionPosterImageSafetyChecker(rekognitionClient, "media-bucket", 80f, other.toUri().toString());
        givenLabels(label("Pills", null, 99f));
        assertThat(gambling.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.SAFE);

        givenLabels(label("Gambling", null, 99f));
        assertThat(gambling.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.BLOCKED);
    }

    @Test
    @DisplayName("Rekognition 호출이 실패하면 예외를 올리지 않고 TOOL_FAILURE 이다")
    void 호출이_실패하면_도구_실패다() {
        when(rekognitionClient.detectModerationLabels(any(DetectModerationLabelsRequest.class)))
                .thenThrow(RekognitionException.builder().statusCode(500).build());

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.TOOL_FAILURE);
    }

    @Test
    @DisplayName("시간 초과도 TOOL_FAILURE 이다")
    void 시간_초과도_도구_실패다() {
        when(rekognitionClient.detectModerationLabels(any(DetectModerationLabelsRequest.class)))
                .thenThrow(ApiCallTimeoutException.builder().message("timeout").build());

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.TOOL_FAILURE);
    }

    @Test
    @DisplayName("Rekognition 이 이미지 형식을 거부해도 TOOL_FAILURE 이다")
    void 형식을_거부해도_도구_실패다() {
        when(rekognitionClient.detectModerationLabels(any(DetectModerationLabelsRequest.class)))
                .thenThrow(InvalidImageFormatException.builder().message("bad").build());

        assertThat(checker.check(OBJECT_KEY)).isEqualTo(PosterImageSafety.TOOL_FAILURE);
    }

    @Test
    @DisplayName("막을 라벨 파일이 없으면 시작을 거부한다")
    void 파일이_없으면_시작을_거부한다() {
        assertThatThrownBy(() -> new RekognitionPosterImageSafetyChecker(
                rekognitionClient, "media-bucket", 80f, tempDir.resolve("none.txt").toUri().toString()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("막을 라벨 파일이 비어 있으면 시작을 거부한다")
    void 파일이_비어_있으면_시작을_거부한다() throws IOException {
        Path empty = Files.writeString(tempDir.resolve("empty.txt"), "# 주석뿐\n");

        assertThatThrownBy(() -> new RekognitionPosterImageSafetyChecker(
                rekognitionClient, "media-bucket", 80f, empty.toUri().toString()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("저장소가 싣는 막을 라벨 파일은 범주별 라벨을 담고 술과 흡연은 담지 않는다")
    void 싣는_파일의_내용() {
        RekognitionPosterImageSafetyChecker shipped = new RekognitionPosterImageSafetyChecker(
                rekognitionClient, "media-bucket", 80f, RekognitionPosterImageSafetyChecker.BLOCKED_LABELS_PATH);

        assertThat(shipped.blockedLabels()).contains(
                        "explicit", "graphic violence", "pills", "hate symbols", "gambling")
                .doesNotContain("alcohol", "alcoholic beverages", "alcohol use", "drinking", "smoking",
                        "drugs & tobacco", "drugs & tobacco paraphernalia & use");
    }

    private void givenLabels(ModerationLabel... labels) {
        when(rekognitionClient.detectModerationLabels(any(DetectModerationLabelsRequest.class)))
                .thenReturn(DetectModerationLabelsResponse.builder().moderationLabels(List.of(labels)).build());
    }

    private ModerationLabel label(String name, String parent, float confidence) {
        return ModerationLabel.builder().name(name).parentName(parent).confidence(confidence).build();
    }
}
