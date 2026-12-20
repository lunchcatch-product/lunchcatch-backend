package com.lunchcatch.campaign.poster.service;

import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.repository.PosterGenerationRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;

/*
 * 채택되지 않은 생성 이미지를 보관 기간(campaign.poster-generation.image-retention)이 지난 뒤 S3 에서 지운다.
 * 이미지는 만든 요청의 result_image_key 로만 찾는다. 점주가 올린 사진은 이 열에 들어오지 않고, 키가 그 캠페인의 generated/ 아래가 아니면 지우지 않는다.
 * 포스터가 지금 가리키는 이미지는 찾는 쿼리가 거른다.
 *
 * 이 메서드는 트랜잭션을 걸지 않는다. 외부 호출(S3)을 트랜잭션 안에서 하지 않고, 객체를 지운 뒤 그 요청의 키 하나만 자기 트랜잭션으로 비운다.
 * 장애 처리는 기본에서 벗어난다. 한 건이 실패해도 나머지를 계속하고, 실패한 건은 키를 남겨 다음 날 실행이 다시 찾는다.
 * 한 쪽이 모두 실패하면 S3 가 멈춘 것으로 보고 이번 실행을 멈춘다. 건마다 제한 시간을 기다리며 헛돌지 않게 하려는 것이다.
 * 객체는 지웠는데 키를 비우지 못하면 다음 날 같은 객체를 다시 지운다. S3 의 삭제는 없는 키에도 성공해서 결과가 같다.
 */
@Slf4j
@Service
public class PosterImageRetentionService {

    private final PosterGenerationRepository generationRepository;
    private final S3Client s3Client;
    private final Clock clock;
    private final Duration retention;
    private final int batchSize;
    private final String mediaBucket;

    public PosterImageRetentionService(PosterGenerationRepository generationRepository, S3Client s3Client,
            Clock clock, PosterGenerationProperties properties, @Value("${s3.media-bucket}") String mediaBucket) {
        this.generationRepository = generationRepository;
        this.s3Client = s3Client;
        this.clock = clock;
        this.retention = properties.imageRetention();
        this.batchSize = properties.imageCleanupBatchSize();
        this.mediaBucket = mediaBucket;
    }

    // 지운 이미지 수를 돌려준다
    public int purge() {
        LocalDateTime supersededBefore = LocalDateTime.now(clock).minus(retention);
        long afterId = 0L;
        int deleted = 0;
        int failed = 0;
        while (true) {
            List<PosterGeneration> page = generationRepository.findDiscardedImages(
                    supersededBefore, afterId, PageRequest.of(0, batchSize));
            int pageDeleted = 0;
            int pageFailed = 0;
            for (PosterGeneration generation : page) {
                afterId = generation.getId();
                Result result = delete(generation);
                if (result == Result.DELETED) {
                    pageDeleted++;
                } else if (result == Result.FAILED) {
                    pageFailed++;
                }
            }
            deleted += pageDeleted;
            failed += pageFailed;
            if (page.size() < batchSize) {
                break;
            }
            if (pageDeleted == 0 && pageFailed > 0) {
                log.warn("event=POSTER_IMAGE_RETENTION_STOPPED reason=PAGE_ALL_FAILED afterId={}", afterId);
                break;
            }
        }
        log.info("event=POSTER_IMAGE_RETENTION_DONE supersededBefore={} deletedCount={} failedCount={}",
                supersededBefore, deleted, failed);
        return deleted;
    }

    private Result delete(PosterGeneration generation) {
        String objectKey = generation.getResultImageKey();
        if (!isGeneratedImage(generation.getCampaignId(), objectKey)) {
            log.warn("event=POSTER_IMAGE_RETENTION_SKIPPED reason=NOT_GENERATED_IMAGE generationId={} objectKey={}",
                    generation.getId(), objectKey);
            return Result.SKIPPED;
        }
        try {
            s3Client.deleteObject(DeleteObjectRequest.builder().bucket(mediaBucket).key(objectKey).build());
            generationRepository.clearResultImageKey(generation.getId(), objectKey);
            return Result.DELETED;
        } catch (RuntimeException e) {
            log.warn("event=POSTER_IMAGE_RETENTION_FAILED generationId={} objectKey={}", generation.getId(), objectKey, e);
            return Result.FAILED;
        }
    }

    // 그 캠페인의 generated/ 바로 아래 파일만 지운다. 점주 사진은 그 위 폴더에 있고 경로를 벗어나는 키도 받지 않는다
    private boolean isGeneratedImage(Long campaignId, String objectKey) {
        String prefix = "campaigns/" + campaignId + "/poster/generated/";
        return objectKey != null && objectKey.length() > prefix.length() && objectKey.startsWith(prefix)
                && objectKey.indexOf('/', prefix.length()) < 0 && !objectKey.contains("..");
    }

    private enum Result {
        DELETED, FAILED, SKIPPED
    }
}
