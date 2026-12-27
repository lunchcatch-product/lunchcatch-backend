package com.lunchcatch.campaign.poster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.campaign.contract.AgeGroup;
import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.contract.DiscountTargetType;
import com.lunchcatch.campaign.contract.DiscountType;
import com.lunchcatch.campaign.contract.TargetGender;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.poster.PosterGenerationMetrics;
import com.lunchcatch.campaign.poster.PosterPromptTopicFilter;
import com.lunchcatch.campaign.poster.client.FakePosterImageGenerator;
import com.lunchcatch.campaign.poster.client.PosterImageGenerator;
import com.lunchcatch.campaign.poster.client.PosterImageInspection;
import com.lunchcatch.campaign.poster.client.PosterImageInspector;
import com.lunchcatch.campaign.poster.client.PosterImageSafety;
import com.lunchcatch.campaign.poster.client.PosterImageSafetyChecker;
import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.entity.PosterGenerationFailure;
import com.lunchcatch.campaign.poster.entity.PosterGenerationStatus;
import com.lunchcatch.campaign.poster.repository.PosterGenerationRepository;
import com.lunchcatch.campaign.poster.service.PosterUploadService.PosterTexts;
import com.lunchcatch.campaign.repository.CampaignRepository;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.global.entity.BaseTimeEntity;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

@ExtendWith(MockitoExtension.class)
class PosterGenerationProcessorTest {

    private static final Long CAMPAIGN_ID = 501L;
    private static final Long GENERATION_ID = 31L;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 12, 11, 0);
    private static final Clock CLOCK = Clock.fixed(NOW.atZone(ClockConfig.ZONE).toInstant(), ClockConfig.ZONE);

    @Mock private PosterGenerationRepository generationRepository;
    @Mock private CampaignRepository campaignRepository;
    @Mock private PosterUploadService posterUploadService;
    @Mock private PosterImageGenerator imageGenerator;
    @Mock private PosterImageInspector imageInspector;
    @Mock private PosterImageSafetyChecker imageSafetyChecker;
    @Mock private S3Client s3Client;
    @Mock private TransactionTemplate transactionTemplate;
    @Mock private ExecutorService executor;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private PosterGenerationProcessor processor;
    private PosterGeneration generation;
    private Campaign campaign;
    private PosterTexts texts;
    private Path result;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        // 처리기가 S3 에 올리려고 파일을 연다
        result = Files.write(tempDir.resolve("result.png"), new byte[] {1});
        PosterGenerationProperties properties = new PosterGenerationProperties(true, 3, 20, 1, "codex",
                Duration.ofSeconds(180), 1, 80f, Duration.ofMinutes(15), Duration.ofMinutes(1), Duration.ofDays(7), 100);
        processor = new PosterGenerationProcessor(generationRepository, campaignRepository, posterUploadService,
                imageGenerator, imageInspector, imageSafetyChecker, new PosterPromptTopicFilter(), s3Client, transactionTemplate, executor, CLOCK,
                properties, new PosterGenerationMetrics(registry, properties), "bucket");
        lenient().when(imageSafetyChecker.check(anyString())).thenReturn(PosterImageSafety.SAFE);
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
        lenient().doAnswer(invocation -> {
            Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());

        generation = PosterGeneration.request(CAMPAIGN_ID, "req-1",
                List.of("campaigns/501/poster/food.jpg"), List.of("campaigns/501/poster/venue.png"), "가을 느낌");
        setField(BaseTimeEntity.class, generation, "id", GENERATION_ID);
        campaign = Campaign.create(
                7L, 20L,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 1000, null,
                50, LocalTime.of(11, 30), LocalTime.of(15, 0), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10000L, LocalDate.of(2026, 12, 20), LocalDate.of(2026, 12, 31),
                NOW);
        setField(BaseTimeEntity.class, campaign, "id", CAMPAIGN_ID);
        lenient().when(generationRepository.findByIdForUpdate(GENERATION_ID)).thenReturn(Optional.of(generation));
        lenient().when(campaignRepository.findByIdForUpdate(CAMPAIGN_ID)).thenReturn(Optional.of(campaign));
        texts = new PosterTexts("분식집", "전체 메뉴 1000원 할인", "매일 11:30 ~ 15:00",
                PosterUploadService.CouponCondition.of(campaign));
        lenient().when(posterUploadService.textsFor(CAMPAIGN_ID)).thenReturn(texts);
    }

    @Test
    @DisplayName("글자 없는 이미지를 만들면 생성 이미지로 포스터를 저장하고 SUCCEEDED 로 끝낸다")
    void 생성에_성공하면_포스터를_저장한다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));

        processor.run(GENERATION_ID);

        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
        assertThat(generation.getStartedAt()).isEqualTo(NOW);
        assertThat(generation.getFinishedAt()).isEqualTo(NOW);
        assertThat(generation.getResultImageKey()).isEqualTo("campaigns/501/poster/generated/31-1.png");
        assertThat(generated("success")).isEqualTo(1);
        assertThat(registry.get(PosterGenerationMetrics.DURATION).tag("outcome", "success").timer().count())
                .isEqualTo(1);
        verify(posterUploadService).saveGeneratedPoster(CAMPAIGN_ID, texts, "campaigns/501/poster/generated/31-1.png");
        InOrder order = inOrder(imageGenerator, posterUploadService);
        order.verify(imageGenerator).generate(any(), any(), any(), any());
        order.verify(posterUploadService).textsFor(CAMPAIGN_ID);
        verify(s3Client, times(2)).getObject(any(GetObjectRequest.class), any(Path.class));
        ArgumentCaptor<PutObjectRequest> put = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Client).putObject(put.capture(), any(RequestBody.class));
        assertThat(put.getValue().contentType()).isEqualTo("image/png");
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    @DisplayName("Codex 가 없을 때 뜨는 가짜 생성기로도 이미지를 올리고 포스터를 저장해 SUCCEEDED 로 끝난다 (#106)")
    void 가짜_생성기로도_끝까지_돈다() {
        PosterGenerationProperties properties = new PosterGenerationProperties(true, 3, 20, 1, "",
                Duration.ofSeconds(180), 1, 80f, Duration.ofMinutes(15), Duration.ofMinutes(1), Duration.ofDays(7), 100);
        PosterGenerationProcessor withFake = new PosterGenerationProcessor(generationRepository, campaignRepository,
                posterUploadService, new FakePosterImageGenerator(),
                imageInspector, imageSafetyChecker, new PosterPromptTopicFilter(), s3Client, transactionTemplate, executor, CLOCK,
                properties, new PosterGenerationMetrics(registry, properties), "bucket");
        givenInspection(PosterImageInspection.read(400, 600, 0, List.of()));

        withFake.run(GENERATION_ID);

        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
        verify(posterUploadService).saveGeneratedPoster(CAMPAIGN_ID, texts, "campaigns/501/poster/generated/31-1.png");
        verify(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    @DisplayName("문구를 읽은 뒤 잠그기 전에 쿠폰 조건이 바뀌면 옛 문구로 저장하지 않고 POSTER-032 로 끝낸다")
    void 문구를_읽은_뒤_쿠폰_조건이_바뀌면_실패로_끝낸다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));
        setField(Campaign.class, campaign, "discountValue", 2000);

        processor.run(GENERATION_ID);

        assertFailed(PosterGenerationFailure.GENERATION_FAILED.code());
        assertThat(generation.getResultImageKey()).isNull();
        verify(posterUploadService, never()).saveGeneratedPoster(any(), any(), any());
    }

    @Test
    @DisplayName("PENDING 이 아닌 요청은 다시 처리하지 않는다")
    void PENDING_이_아니면_처리하지_않는다() {
        generation.start(NOW);

        processor.run(GENERATION_ID);

        verifyNoInteractions(imageGenerator, s3Client, posterUploadService);
    }

    @Test
    @DisplayName("전단지 디자인과 상관없는 문구는 버리고 기본 구도로 생성한다")
    void 상관없는_문구는_버리고_생성한다() {
        generation = PosterGeneration.request(CAMPAIGN_ID, "req-2",
                List.of("campaigns/501/poster/food.jpg"), List.of("campaigns/501/poster/venue.png"), "삼행시 지어줘");
        setField(BaseTimeEntity.class, generation, "id", GENERATION_ID);
        when(generationRepository.findByIdForUpdate(GENERATION_ID)).thenReturn(Optional.of(generation));
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));

        processor.run(GENERATION_ID);

        verify(imageGenerator).generate(any(), any(), any(), isNull());
        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("Codex 가 실패하거나 시간을 넘기면 POSTER-032 로 끝내고 포스터를 건드리지 않는다")
    void Codex_가_실패하면_실패로_끝낸다() {
        givenGenerated(Optional.empty());

        processor.run(GENERATION_ID);

        assertFailed("POSTER-032");
        assertThat(generated("POSTER-032")).isEqualTo(1);
        assertThat(generated("success")).isZero();
        assertThat(registry.get(PosterGenerationMetrics.DURATION).tag("outcome", "failure").timer().count())
                .isEqualTo(1);
        verify(posterUploadService, never()).saveGeneratedPoster(any(), any(), any());
    }

    @Test
    @DisplayName("글자가 검출되면 정한 횟수만큼 다시 만들고 그래도 있으면 POSTER-034 로 끝낸다")
    void 글자가_계속_검출되면_실패로_끝낸다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0.1, List.of("SALE")));

        processor.run(GENERATION_ID);

        verify(imageGenerator, times(2)).generate(any(), any(), any(), eq("가을 느낌"));
        assertFailed("POSTER-034");
        assertThat(generated("POSTER-034")).isEqualTo(1);
        // 마지막 시도에서 걸린 것은 다시 만들지 않으므로 재시도로 세지 않는다
        assertThat(retried("text")).isEqualTo(1);
        assertThat(generation.getResultImageKey()).isNull();
    }

    @Test
    @DisplayName("다시 만든 이미지에 글자가 없으면 그 시도의 이미지로 저장한다")
    void 다시_만든_이미지에_글자가_없으면_저장한다() {
        givenGenerated(Optional.of(result));
        when(imageInspector.inspect(anyString())).thenReturn(
                PosterImageInspection.read(1024, 1536, 0.1, List.of("SALE")),
                PosterImageInspection.read(1024, 1536, 0, List.of()));

        processor.run(GENERATION_ID);

        verify(posterUploadService).saveGeneratedPoster(CAMPAIGN_ID, texts, "campaigns/501/poster/generated/31-2.png");
        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("POSTER-034 로 끝나면 시도마다 올린 생성 이미지를 모두 지운다")
    void 글자를_지우지_못하면_올린_이미지를_지운다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0.1, List.of("SALE")));

        processor.run(GENERATION_ID);

        assertThat(deletedKeys()).containsExactly(
                "campaigns/501/poster/generated/31-1.png", "campaigns/501/poster/generated/31-2.png");
    }

    @Test
    @DisplayName("다시 만들어 저장하면 포스터가 쓰지 않는 앞 시도의 이미지만 지운다")
    void 쓰지_않은_시도의_이미지만_지운다() {
        givenGenerated(Optional.of(result));
        when(imageInspector.inspect(anyString())).thenReturn(
                PosterImageInspection.read(1024, 1536, 0.1, List.of("SALE")),
                PosterImageInspection.read(1024, 1536, 0, List.of()));

        processor.run(GENERATION_ID);

        assertThat(deletedKeys()).containsExactly("campaigns/501/poster/generated/31-1.png");
    }

    @Test
    @DisplayName("저장 직전에 실패로 끝나면 포스터에 쓰지 않은 생성 이미지를 지운다")
    void 저장하지_못하면_올린_이미지를_지운다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));
        setField(Campaign.class, campaign, "status", CampaignStatus.SCHEDULED);

        processor.run(GENERATION_ID);

        assertThat(deletedKeys()).containsExactly("campaigns/501/poster/generated/31-1.png");
    }

    @Test
    @DisplayName("생성 이미지를 지우지 못해도 요청의 결과는 그대로다")
    void 이미지를_지우지_못해도_결과는_그대로다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0.1, List.of("SALE")));
        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(500).build());

        processor.run(GENERATION_ID);

        assertFailed("POSTER-034");
    }

    @Test
    @DisplayName("올리다 예외로 끝나도 그 객체를 지우려 시도하고 POSTER-032 로 끝낸다")
    void 올리다_실패해도_그_이미지를_지운다() {
        givenGenerated(Optional.of(result));
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(500).build());

        processor.run(GENERATION_ID);

        assertThat(deletedKeys()).containsExactly("campaigns/501/poster/generated/31-1.png");
        assertFailed("POSTER-032");
    }

    @Test
    @DisplayName("Rekognition 이 실패하면 글자 검사를 건너뛰고 저장한다")
    void 글자_검사_도구가_실패하면_건너뛴다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.toolFailure());

        processor.run(GENERATION_ID);

        verify(imageGenerator, times(1)).generate(any(), any(), any(), any());
        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("안전 검사에 걸리면 다시 만들고 다시 만든 이미지가 통과하면 그 시도의 이미지로 저장한다")
    void 안전_검사에_걸리면_다시_만든다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));
        when(imageSafetyChecker.check(anyString())).thenReturn(PosterImageSafety.BLOCKED, PosterImageSafety.SAFE);

        processor.run(GENERATION_ID);

        verify(imageGenerator, times(2)).generate(any(), any(), any(), any());
        verify(posterUploadService).saveGeneratedPoster(CAMPAIGN_ID, texts, "campaigns/501/poster/generated/31-2.png");
        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.SUCCEEDED);
        assertThat(generation.getResultImageKey()).isEqualTo("campaigns/501/poster/generated/31-2.png");
        assertThat(deletedKeys()).containsExactly("campaigns/501/poster/generated/31-1.png");
        assertThat(registry.counter(PosterGenerationMetrics.IMAGE_UNSAFE).count()).isEqualTo(1);
        assertThat(retried("unsafe")).isEqualTo(1);
        assertThat(generated("success")).isEqualTo(1);
    }

    @Test
    @DisplayName("안전 검사에 계속 걸리면 POSTER-035 로 끝내고 올린 이미지를 모두 지운다")
    void 안전_검사에_계속_걸리면_실패로_끝낸다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));
        when(imageSafetyChecker.check(anyString())).thenReturn(PosterImageSafety.BLOCKED);

        processor.run(GENERATION_ID);

        verify(imageGenerator, times(2)).generate(any(), any(), any(), any());
        assertFailed("POSTER-035");
        assertThat(generated("POSTER-035")).isEqualTo(1);
        assertThat(registry.counter(PosterGenerationMetrics.IMAGE_UNSAFE).count()).isEqualTo(2);
        assertThat(retried("unsafe")).isEqualTo(1);
        verify(posterUploadService, never()).saveGeneratedPoster(any(), any(), any());
        assertThat(deletedKeys()).containsExactly(
                "campaigns/501/poster/generated/31-1.png", "campaigns/501/poster/generated/31-2.png");
    }

    @Test
    @DisplayName("글자 검사와 안전 검사는 다시 만드는 횟수를 함께 쓴다. 마지막 시도에서 걸린 쪽이 실패 사유다")
    void 재시도_횟수를_함께_쓴다() {
        givenGenerated(Optional.of(result));
        when(imageInspector.inspect(anyString())).thenReturn(
                PosterImageInspection.read(1024, 1536, 0, List.of()),
                PosterImageInspection.read(1024, 1536, 0.1, List.of("SALE")));
        when(imageSafetyChecker.check(anyString())).thenReturn(PosterImageSafety.BLOCKED);

        processor.run(GENERATION_ID);

        verify(imageGenerator, times(2)).generate(any(), any(), any(), any());
        assertFailed("POSTER-034");
    }

    @Test
    @DisplayName("글자가 검출된 이미지는 안전 검사를 부르지 않는다")
    void 글자가_있으면_안전_검사를_부르지_않는다() {
        givenGenerated(Optional.of(result));
        when(imageInspector.inspect(anyString())).thenReturn(
                PosterImageInspection.read(1024, 1536, 0.1, List.of("SALE")),
                PosterImageInspection.read(1024, 1536, 0, List.of()));

        processor.run(GENERATION_ID);

        verify(imageSafetyChecker, times(1)).check("campaigns/501/poster/generated/31-2.png");
    }

    @Test
    @DisplayName("글자 검사 도구가 실패해도 안전 검사는 한다")
    void 글자_검사가_실패해도_안전_검사는_한다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.toolFailure());
        when(imageSafetyChecker.check(anyString())).thenReturn(PosterImageSafety.BLOCKED);

        processor.run(GENERATION_ID);

        assertFailed("POSTER-035");
    }

    @Test
    @DisplayName("안전 검사 호출이 실패하면 이미지를 쓰지 않고 다시 만들지도 않고 POSTER-032 로 끝내며 올린 이미지를 지운다")
    void 안전_검사_도구가_실패하면_실패로_끝낸다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));
        when(imageSafetyChecker.check(anyString())).thenReturn(PosterImageSafety.TOOL_FAILURE);

        processor.run(GENERATION_ID);

        verify(imageGenerator, times(1)).generate(any(), any(), any(), any());
        assertFailed("POSTER-032");
        verify(posterUploadService, never()).saveGeneratedPoster(any(), any(), any());
        assertThat(deletedKeys()).containsExactly("campaigns/501/poster/generated/31-1.png");
    }

    @Test
    @DisplayName("POSTER-035 의 실패 사유 코드는 명세서와 같다")
    void 안전_검사_실패_코드() {
        assertThat(PosterGenerationFailure.IMAGE_UNSAFE.code()).isEqualTo("POSTER-035");
    }

    @Test
    @DisplayName("생성 이미지를 읽지 못하면 POSTER-032 로 끝낸다")
    void 생성_이미지를_읽지_못하면_실패로_끝낸다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.unreadable());

        processor.run(GENERATION_ID);

        assertFailed("POSTER-032");
    }

    @Test
    @DisplayName("생성하는 동안 캠페인이 DRAFT 가 아니게 되면 CAMPAIGN-006 으로 끝내고 포스터를 쓰지 않는다")
    void 저장_직전에_DRAFT_가_아니면_실패로_끝낸다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));
        setField(Campaign.class, campaign, "status", CampaignStatus.SCHEDULED);

        processor.run(GENERATION_ID);

        assertFailed("CAMPAIGN-006");
        assertThat(generated("CAMPAIGN-006")).isEqualTo(1);
        assertThat(generation.getResultImageKey()).isNull();
        verify(posterUploadService, never()).saveGeneratedPoster(any(), any(), any());
    }

    @Test
    @DisplayName("정리 작업이 먼저 실패로 끝낸 요청이면 포스터를 쓰지 않고 상태도 바꾸지 않는다")
    void 정리_작업이_먼저_끝냈으면_저장하지_않는다() {
        givenGenerated(Optional.of(result));
        givenInspection(PosterImageInspection.read(1024, 1536, 0, List.of()));
        PosterGeneration cleanedUp = PosterGeneration.request(CAMPAIGN_ID, "req-1", List.of("a"), List.of("b"), null);
        cleanedUp.start(NOW);
        cleanedUp.fail(PosterGenerationFailure.GENERATION_FAILED, NOW);
        when(generationRepository.findByIdForUpdate(GENERATION_ID))
                .thenReturn(Optional.of(generation), Optional.of(cleanedUp), Optional.of(cleanedUp));

        processor.run(GENERATION_ID);

        verify(posterUploadService, never()).saveGeneratedPoster(any(), any(), any());
        assertThat(cleanedUp.getErrorCode()).isEqualTo("POSTER-032");
        // 정리 작업이 이미 센 요청을 처리기가 다시 세지 않는다
        assertThat(generated("POSTER-032")).isZero();
        assertThat(generated("success")).isZero();
    }

    @Test
    @DisplayName("사진을 S3 에서 받지 못하면 POSTER-032 로 끝낸다")
    void 사진을_받지_못하면_실패로_끝낸다() {
        doThrow(S3Exception.builder().statusCode(500).build())
                .when(s3Client).getObject(any(GetObjectRequest.class), any(Path.class));

        processor.run(GENERATION_ID);

        assertFailed("POSTER-032");
        verifyNoInteractions(imageGenerator);
    }

    @Test
    @DisplayName("실행기가 받지 않으면 예외를 올리지 않는다. 요청은 PENDING 으로 남아 정리 작업이 끝낸다")
    void 실행기가_받지_않으면_예외를_올리지_않는다() {
        doThrow(new RejectedExecutionException("shutdown")).when(executor).execute(any(Runnable.class));

        assertThatCode(() -> processor.dispatch(GENERATION_ID)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("넘긴 요청은 실행기에서 처리한다")
    void 넘긴_요청은_실행기에서_처리한다() {
        doAnswer(invocation -> {
            Runnable task = invocation.getArgument(0);
            task.run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        givenGenerated(Optional.empty());

        processor.dispatch(GENERATION_ID);

        verify(executor).execute(any(Runnable.class));
        assertFailed(PosterGenerationFailure.GENERATION_FAILED.code());
    }

    private double generated(String result) {
        return registry.counter(PosterGenerationMetrics.GENERATION, "result", result).count();
    }

    private double retried(String reason) {
        return registry.counter(PosterGenerationMetrics.RETRY, "reason", reason).count();
    }

    private List<String> deletedKeys() {
        ArgumentCaptor<DeleteObjectRequest> delete = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3Client, org.mockito.Mockito.atLeast(0)).deleteObject(delete.capture());
        return delete.getAllValues().stream().map(DeleteObjectRequest::key).toList();
    }

    private void givenGenerated(Optional<Path> result) {
        when(imageGenerator.generate(any(), any(), any(), any())).thenReturn(result);
    }

    private void givenInspection(PosterImageInspection inspection) {
        when(imageInspector.inspect(anyString())).thenReturn(inspection);
    }

    private void assertFailed(String errorCode) {
        assertThat(generation.getStatus()).isEqualTo(PosterGenerationStatus.FAILED);
        assertThat(generation.getErrorCode()).isEqualTo(errorCode);
        assertThat(generation.getFinishedAt()).isEqualTo(NOW);
    }

    private void setField(Class<?> type, Object target, String name, Object value) {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
