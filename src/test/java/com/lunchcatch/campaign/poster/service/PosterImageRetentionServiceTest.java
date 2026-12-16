package com.lunchcatch.campaign.poster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.repository.PosterGenerationRepository;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.global.entity.BaseTimeEntity;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

@ExtendWith(MockitoExtension.class)
class PosterImageRetentionServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 20, 4, 0);
    private static final Clock CLOCK = Clock.fixed(NOW.atZone(ClockConfig.ZONE).toInstant(), ClockConfig.ZONE);
    private static final int BATCH_SIZE = 2;

    @Mock private PosterGenerationRepository generationRepository;
    @Mock private S3Client s3Client;

    private PosterImageRetentionService service;

    @BeforeEach
    void setUp() {
        PosterGenerationProperties properties = new PosterGenerationProperties(true, 3, 20, 1, "codex",
                Duration.ofSeconds(180), 1, 80f, Duration.ofMinutes(15), Duration.ofMinutes(1),
                Duration.ofDays(7), BATCH_SIZE);
        service = new PosterImageRetentionService(generationRepository, s3Client, CLOCK, properties, "bucket");
    }

    @Test
    @DisplayName("보관 기간(7일) 전의 시각을 기준으로 채택되지 않은 이미지를 찾는다")
    void 보관_기간_전의_시각으로_찾는다() {
        when(generationRepository.findDiscardedImages(any(), anyLong(), any())).thenReturn(List.of());

        assertThat(service.purge()).isZero();

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(generationRepository).findDiscardedImages(eq(NOW.minusDays(7)), eq(0L), page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(BATCH_SIZE);
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    @DisplayName("S3 객체를 지운 뒤에 결과 이미지 키를 비워 다음 실행이 다시 찾지 않게 한다")
    void 객체를_지운_뒤_키를_비운다() {
        PosterGeneration old = generation(11L, 501L, "campaigns/501/poster/generated/11-1.png");
        when(generationRepository.findDiscardedImages(any(), anyLong(), any())).thenReturn(List.of(old));

        assertThat(service.purge()).isEqualTo(1);

        InOrder order = inOrder(s3Client, generationRepository);
        order.verify(s3Client).deleteObject(deleteRequest("campaigns/501/poster/generated/11-1.png"));
        order.verify(generationRepository).clearResultImageKey(11L, "campaigns/501/poster/generated/11-1.png");
    }

    @Test
    @DisplayName("한 건의 삭제가 실패해도 나머지를 계속 지우고, 실패한 건은 키를 남겨 다음 실행이 다시 찾는다")
    void 한_건이_실패해도_나머지를_계속한다() {
        PosterGeneration failing = generation(11L, 501L, "campaigns/501/poster/generated/11-1.png");
        PosterGeneration other = generation(12L, 502L, "campaigns/502/poster/generated/12-1.png");
        when(generationRepository.findDiscardedImages(any(), anyLong(), any())).thenReturn(List.of(failing, other), List.of());
        when(s3Client.deleteObject(deleteRequest("campaigns/501/poster/generated/11-1.png")))
                .thenThrow(S3Exception.builder().statusCode(500).build());

        assertThat(service.purge()).isEqualTo(1);

        verify(generationRepository, never()).clearResultImageKey(eq(11L), anyString());
        verify(generationRepository).clearResultImageKey(12L, "campaigns/502/poster/generated/12-1.png");
    }

    @Test
    @DisplayName("키를 비우다 실패해도 나머지를 계속하고 그 건은 지운 것으로 세지 않는다")
    void 키를_비우다_실패해도_계속한다() {
        PosterGeneration first = generation(11L, 501L, "campaigns/501/poster/generated/11-1.png");
        PosterGeneration second = generation(12L, 502L, "campaigns/502/poster/generated/12-1.png");
        when(generationRepository.findDiscardedImages(any(), anyLong(), any())).thenReturn(List.of(first, second), List.of());
        when(generationRepository.clearResultImageKey(11L, "campaigns/501/poster/generated/11-1.png"))
                .thenThrow(new IllegalStateException("db down"));

        assertThat(service.purge()).isEqualTo(1);

        verify(generationRepository).clearResultImageKey(12L, "campaigns/502/poster/generated/12-1.png");
    }

    @Test
    @DisplayName("점주가 올린 사진 경로나 다른 캠페인의 키는 지우지 않는다")
    void 생성_이미지가_아닌_키는_지우지_않는다() {
        PosterGeneration ownerPhoto = generation(11L, 501L, "campaigns/501/poster/own-photo.jpg");
        PosterGeneration otherCampaign = generation(12L, 501L, "campaigns/999/poster/generated/12-1.png");
        PosterGeneration traversal = generation(13L, 501L, "campaigns/501/poster/generated/../own-photo.jpg");
        when(generationRepository.findDiscardedImages(any(), anyLong(), any()))
                .thenReturn(List.of(ownerPhoto, otherCampaign), List.of(traversal));

        assertThat(service.purge()).isZero();

        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
        verify(generationRepository, never()).clearResultImageKey(anyLong(), anyString());
    }

    @Test
    @DisplayName("한 번에 정한 개수만 읽고, 한 쪽을 가득 채웠으면 마지막 요청 번호 뒤부터 다음 쪽을 읽는다")
    void 쪽을_넘겨_끝까지_지운다() {
        PosterGeneration first = generation(11L, 501L, "campaigns/501/poster/generated/11-1.png");
        PosterGeneration second = generation(12L, 502L, "campaigns/502/poster/generated/12-1.png");
        PosterGeneration third = generation(15L, 503L, "campaigns/503/poster/generated/15-1.png");
        when(generationRepository.findDiscardedImages(any(), eq(0L), any())).thenReturn(List.of(first, second));
        when(generationRepository.findDiscardedImages(any(), eq(12L), any())).thenReturn(List.of(third));

        assertThat(service.purge()).isEqualTo(3);

        verify(generationRepository, times(2)).findDiscardedImages(any(), anyLong(), any());
        verify(generationRepository).findDiscardedImages(any(), eq(12L), any());
    }

    @Test
    @DisplayName("한 쪽이 모두 실패하면 S3 가 멈춘 것으로 보고 이번 실행을 멈춘다. 남은 것은 다음 날 다시 한다")
    void 한_쪽이_모두_실패하면_멈춘다() {
        PosterGeneration first = generation(11L, 501L, "campaigns/501/poster/generated/11-1.png");
        PosterGeneration second = generation(12L, 502L, "campaigns/502/poster/generated/12-1.png");
        when(generationRepository.findDiscardedImages(any(), anyLong(), any())).thenReturn(List.of(first, second));
        when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(503).build());

        assertThat(service.purge()).isZero();

        verify(generationRepository, times(1)).findDiscardedImages(any(), anyLong(), any());
        verify(generationRepository, never()).clearResultImageKey(anyLong(), anyString());
    }

    private DeleteObjectRequest deleteRequest(String key) {
        return DeleteObjectRequest.builder().bucket("bucket").key(key).build();
    }

    private PosterGeneration generation(Long id, Long campaignId, String resultImageKey) {
        PosterGeneration generation = PosterGeneration.request(campaignId, "req-" + id,
                List.of("campaigns/" + campaignId + "/poster/food.jpg"),
                List.of("campaigns/" + campaignId + "/poster/venue.png"), null);
        generation.start(NOW.minusDays(30));
        generation.succeed(resultImageKey, NOW.minusDays(30));
        try {
            Field field = BaseTimeEntity.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(generation, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return generation;
    }
}
