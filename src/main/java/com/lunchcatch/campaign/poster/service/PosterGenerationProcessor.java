package com.lunchcatch.campaign.poster.service;

import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.poster.PosterGenerationMetrics;
import com.lunchcatch.campaign.poster.PosterGenerationMetrics.RetryReason;
import com.lunchcatch.campaign.poster.PosterPromptTopicFilter;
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
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/*
 * 생성 요청 한 건을 처리한다(#46). 요청을 받은 API 서버가 커밋 뒤에 dispatch 로 넘긴다.
 * 세마포어 자리를 얻은 스레드만 Codex 를 띄우고, 자리를 기다리는 동안 요청은 PENDING 이다.
 * 외부 호출(S3, Codex, Rekognition)은 트랜잭션 밖에서 하고, 시작과 끝만 짧은 트랜잭션에서 행을 잠가 상태를 바꾼다.
 */
@Slf4j
@Service
public class PosterGenerationProcessor {

    private static final String PNG = "image/png";

    private final PosterGenerationRepository generationRepository;
    private final CampaignRepository campaignRepository;
    private final PosterUploadService posterUploadService;
    private final PosterImageGenerator imageGenerator;
    private final PosterImageInspector imageInspector;
    private final PosterImageSafetyChecker imageSafetyChecker;
    private final PosterPromptTopicFilter topicFilter;
    private final S3Client s3Client;
    private final TransactionTemplate transactionTemplate;
    private final ExecutorService executor;
    private final Clock clock;
    private final PosterGenerationMetrics metrics;
    private final Semaphore slots;
    private final int textRetries;
    private final String mediaBucket;

    public PosterGenerationProcessor(
            PosterGenerationRepository generationRepository, CampaignRepository campaignRepository,
            PosterUploadService posterUploadService, PosterImageGenerator imageGenerator,
            PosterImageInspector imageInspector, PosterImageSafetyChecker imageSafetyChecker,
            PosterPromptTopicFilter topicFilter, S3Client s3Client,
            TransactionTemplate transactionTemplate,
            @Qualifier("posterGenerationExecutor") ExecutorService executor, Clock clock,
            PosterGenerationProperties properties, PosterGenerationMetrics metrics,
            @Value("${s3.media-bucket}") String mediaBucket) {
        this.generationRepository = generationRepository;
        this.campaignRepository = campaignRepository;
        this.posterUploadService = posterUploadService;
        this.imageGenerator = imageGenerator;
        this.imageInspector = imageInspector;
        this.imageSafetyChecker = imageSafetyChecker;
        this.topicFilter = topicFilter;
        this.s3Client = s3Client;
        this.transactionTemplate = transactionTemplate;
        this.executor = executor;
        this.clock = clock;
        this.metrics = metrics;
        this.slots = new Semaphore(properties.concurrency());
        this.textRetries = properties.textRetries();
        this.mediaBucket = mediaBucket;
    }

    // 넘기지 못하면 요청은 PENDING 으로 남고 배치 서버의 정리 작업이 실패로 끝낸다.
    public void dispatch(Long generationId) {
        try {
            executor.execute(() -> process(generationId));
        } catch (RejectedExecutionException e) {
            log.warn("event=POSTER_GENERATION_DISPATCH_REJECTED generationId={}", generationId, e);
        }
    }

    void process(Long generationId) {
        try {
            slots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            run(generationId);
        } finally {
            slots.release();
        }
    }

    // 세마포어 자리를 얻은 뒤의 처리이고, 테스트가 자리 없이 부를 수 있게 나눴다.
    public void run(Long generationId) {
        PosterGeneration generation = transactionTemplate.execute(status -> start(generationId));
        if (generation == null) {
            return;
        }
        long startedNanos = System.nanoTime();
        Path workDir = null;
        PosterGenerationFailure failure;
        List<String> uploadedKeys = new ArrayList<>();
        String keptKey = null;
        boolean succeeded = false;
        try {
            workDir = Files.createTempDirectory("poster-generation-");
            List<Path> foodPhotos = download(workDir, "food", generation.getFoodImageKeys());
            List<Path> venuePhotos = download(workDir, "venue", generation.getVenueImageKeys());
            Generated generated = generateWithoutText(generation, workDir, foodPhotos, venuePhotos, uploadedKeys);
            failure = generated.failure();
            if (failure == null) {
                // 만드는 동안 쿠폰 조건이 바뀌어도 바뀐 문구가 들어가게 이미지를 만든 뒤에 읽는다.
                PosterTexts texts = posterUploadService.textsFor(generation.getCampaignId());
                // 저장 트랜잭션이 예외로 끝나면 커밋됐는지 알 수 없어, 포스터가 그 이미지를 가리킬 수 있다고 보고 지우지 않는다
                keptKey = generated.objectKey();
                Boolean saved = transactionTemplate.execute(status -> save(generation, texts, generated.objectKey()));
                succeeded = Boolean.TRUE.equals(saved);
                if (!succeeded) {
                    keptKey = null;
                }
            }
        } catch (IOException | RuntimeException e) {
            log.error("event=POSTER_GENERATION_FAILED generationId={}", generationId, e);
            failure = PosterGenerationFailure.GENERATION_FAILED;
        } finally {
            deleteQuietly(workDir);
            deleteUnusedImages(generationId, uploadedKeys, keptKey);
        }
        if (failure != null) {
            PosterGenerationFailure finalFailure = failure;
            transactionTemplate.executeWithoutResult(status -> fail(generationId, finalFailure));
        }
        metrics.recordDuration(Duration.ofNanos(System.nanoTime() - startedNanos), succeeded);
    }

    private PosterGeneration start(Long generationId) {
        PosterGeneration generation = generationRepository.findByIdForUpdate(generationId).orElse(null);
        if (generation == null || generation.getStatus() != PosterGenerationStatus.PENDING) {
            return null;
        }
        generation.start(LocalDateTime.now(clock));
        return generation;
    }

    private List<Path> download(Path workDir, String role, List<String> objectKeys) {
        List<Path> paths = new ArrayList<>();
        for (int index = 0; index < objectKeys.size(); index++) {
            String objectKey = objectKeys.get(index);
            Path path = workDir.resolve(role + "-" + index + extensionOf(objectKey));
            s3Client.getObject(GetObjectRequest.builder().bucket(mediaBucket).key(objectKey).build(), path);
            paths.add(path);
        }
        return paths;
    }

    /*
     * 글자가 없고 안전 검사에 걸리지 않는 이미지가 나올 때까지 정한 횟수만큼 다시 만든다. 만든 이미지는 매번 S3 에 올려 Rekognition 이 읽게 한다.
     * 두 검사는 다시 만드는 횟수(textRetries)를 함께 쓴다. 따로 세면 Codex 를 최대 두 배로 띄워 정리 작업의 제한 시간을 넘길 수 있다.
     * 모든 시도에서 걸리면 마지막 시도에서 걸린 쪽이 실패 사유다. 글자가 검출된 이미지는 안전 검사를 부르지 않는다.
     * 글자 검사 도구가 실패하면 그 검사를 건너뛴다. 활성화 때 자동 검수가 글자 비율을 다시 보기 때문이다.
     * 안전 검사 호출이 실패하면 건너뛰지 않고 POSTER-032 로 끝낸다. 안전 검사를 다시 보는 곳이 없고 사람도 검수하지 않아 검사받지 않은 이미지를 포스터로 쓰지 않는다.
     * 호출 실패는 이미지의 문제가 아니라 다시 만들어도 같이 실패할 가능성이 높고 Codex 를 한 번 더 띄우는 비용만 든다. 그래서 다시 만들지 않고 바로 끝내며 점주가 새 요청으로 다시 하는 것이 재시도 역할을 한다.
     */
    private Generated generateWithoutText(PosterGeneration generation, Path workDir, List<Path> foodPhotos,
            List<Path> venuePhotos, List<String> uploadedKeys) {
        // 전단지와 상관없는 문구는 버리고 기본 구도로 만든다. 저장한 요청의 문구는 바꾸지 않는다
        String prompt = topicFilter.designRequestOrNull(generation.getPrompt());
        PosterGenerationFailure lastFailure = PosterGenerationFailure.TEXT_NOT_REMOVED;
        for (int attempt = 1; attempt <= textRetries + 1; attempt++) {
            Optional<Path> image = imageGenerator.generate(workDir, foodPhotos, venuePhotos, prompt);
            if (image.isEmpty()) {
                return Generated.failed(PosterGenerationFailure.GENERATION_FAILED);
            }
            String objectKey = generatedObjectKey(generation, attempt);
            // S3 가 저장한 뒤 응답이 유실돼 putObject 가 예외로 끝나도 그 객체를 지울 수 있게 올리기 전에 적어 둔다
            uploadedKeys.add(objectKey);
            s3Client.putObject(PutObjectRequest.builder().bucket(mediaBucket).key(objectKey).contentType(PNG).build(),
                    RequestBody.fromFile(image.get()));
            PosterImageInspection inspection = imageInspector.inspect(objectKey);
            switch (inspection.status()) {
                case UNREADABLE -> {
                    return Generated.failed(PosterGenerationFailure.GENERATION_FAILED);
                }
                case TOOL_FAILURE ->
                    log.warn("event=POSTER_GENERATION_TEXT_CHECK_SKIPPED generationId={}", generation.getId());
                case READ -> {
                    if (!inspection.detectedTexts().isEmpty()) {
                        log.info("event=POSTER_GENERATION_TEXT_DETECTED generationId={} attempt={} lines={}",
                                generation.getId(), attempt, inspection.detectedTexts().size());
                        lastFailure = PosterGenerationFailure.TEXT_NOT_REMOVED;
                        countRetry(attempt, RetryReason.TEXT);
                        continue;
                    }
                }
            }
            PosterImageSafety safety = imageSafetyChecker.check(objectKey);
            if (safety == PosterImageSafety.BLOCKED) {
                log.info("event=POSTER_GENERATION_IMAGE_UNSAFE generationId={} attempt={}",
                        generation.getId(), attempt);
                lastFailure = PosterGenerationFailure.IMAGE_UNSAFE;
                metrics.imageUnsafe();
                countRetry(attempt, RetryReason.UNSAFE);
                continue;
            }
            if (safety == PosterImageSafety.TOOL_FAILURE) {
                log.warn("event=POSTER_GENERATION_SAFETY_CHECK_FAILED generationId={}", generation.getId());
                return Generated.failed(PosterGenerationFailure.GENERATION_FAILED);
            }
            return Generated.of(objectKey);
        }
        return Generated.failed(lastFailure);
    }

    // 마지막 시도에서 걸린 것은 다시 만들지 않으므로 재시도로 세지 않는다
    private void countRetry(int attempt, RetryReason reason) {
        if (attempt <= textRetries) {
            metrics.retried(reason);
        }
    }

    /*
     * 캠페인을 먼저 잠가 요청 접수, 텍스트 수정, 활성화와 같은 순서로 잠근다.
     * 정리 작업이 이미 끝낸 요청이면 포스터를 쓰지 않는다. DRAFT 가 아니면 검수받지 않은 포스터가 공개되지 않게 실패로 끝낸다.
     * 문구를 읽은 뒤 잠그기 전에 쿠폰 조건이 바뀌었으면 옛 할인과 시간이 붙지 않게 실패로 끝낸다.
     */
    private boolean save(PosterGeneration generation, PosterTexts texts, String imageObjectKey) {
        Campaign campaign = campaignRepository.findByIdForUpdate(generation.getCampaignId()).orElseThrow();
        PosterGeneration locked = generationRepository.findByIdForUpdate(generation.getId()).orElseThrow();
        if (locked.getStatus() != PosterGenerationStatus.RUNNING) {
            log.warn("event=POSTER_GENERATION_ALREADY_FINISHED generationId={} status={}",
                    locked.getId(), locked.getStatus());
            return false;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (campaign.getStatus() != CampaignStatus.DRAFT) {
            locked.fail(PosterGenerationFailure.CAMPAIGN_NOT_DRAFT, now);
            metrics.failed(PosterGenerationFailure.CAMPAIGN_NOT_DRAFT);
            return false;
        }
        if (!texts.madeFrom(campaign)) {
            log.warn("event=POSTER_GENERATION_COUPON_CHANGED generationId={}", locked.getId());
            locked.fail(PosterGenerationFailure.GENERATION_FAILED, now);
            metrics.failed(PosterGenerationFailure.GENERATION_FAILED);
            return false;
        }
        /*
         * 덮어써서 밀려난 이전 이미지는 여기서 지우지 않는다. 채택되지 않은 이미지는 보관 기간(image-retention) 동안 두고
         * PosterImageRetentionJob 이 그 뒤에 지운다. 건수는 커밋 전에 세므로 커밋이 실패하면 한 건을 더 센다.
         */
        posterUploadService.saveGeneratedPoster(campaign.getId(), texts, imageObjectKey);
        locked.succeed(imageObjectKey, now);
        metrics.succeeded();
        return true;
    }

    /*
     * 포스터가 가리키지 않는 생성 이미지를 바로 지운다(#58). 글자가 나와 다시 만든 앞 시도와 실패로 끝난 요청의 이미지다.
     * 지우지 못해도 요청의 결과는 바꾸지 않는다. 남은 이미지는 공개되지 않고 다음 생성의 사진으로도 받지 않는다(#57).
     */
    private void deleteUnusedImages(Long generationId, List<String> uploadedKeys, String keptKey) {
        for (String objectKey : uploadedKeys) {
            if (objectKey.equals(keptKey)) {
                continue;
            }
            try {
                s3Client.deleteObject(DeleteObjectRequest.builder().bucket(mediaBucket).key(objectKey).build());
            } catch (RuntimeException e) {
                log.warn("event=POSTER_GENERATION_IMAGE_CLEANUP_FAILED generationId={} objectKey={}",
                        generationId, objectKey, e);
            }
        }
    }

    private void fail(Long generationId, PosterGenerationFailure failure) {
        generationRepository.findByIdForUpdate(generationId)
                .filter(generation -> generation.getStatus() == PosterGenerationStatus.RUNNING)
                .ifPresent(generation -> {
                    generation.fail(failure, LocalDateTime.now(clock));
                    metrics.failed(failure);
                });
    }

    private String generatedObjectKey(PosterGeneration generation, int attempt) {
        return "campaigns/" + generation.getCampaignId() + "/poster/generated/" + generation.getId() + "-" + attempt
                + ".png";
    }

    private String extensionOf(String objectKey) {
        int dot = objectKey.lastIndexOf('.');
        return dot < 0 ? "" : objectKey.substring(dot);
    }

    private void deleteQuietly(Path workDir) {
        if (workDir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(workDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException | UncheckedIOException e) {
            log.warn("event=POSTER_GENERATION_WORKDIR_DELETE_FAILED workDir={}", workDir, e);
        }
    }

    private record Generated(String objectKey, PosterGenerationFailure failure) {

        static Generated of(String objectKey) {
            return new Generated(objectKey, null);
        }

        static Generated failed(PosterGenerationFailure failure) {
            return new Generated(null, failure);
        }
    }
}
