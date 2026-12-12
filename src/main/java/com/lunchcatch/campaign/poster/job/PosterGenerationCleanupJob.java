package com.lunchcatch.campaign.poster.job;

import com.lunchcatch.campaign.poster.service.PosterGenerationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/*
 * 서버가 내려가 끝나지 않은 채 남은 포스터 생성 요청을 실패로 끝낸다(#46).
 * @EnableScheduling 은 SchedulingConfig 에만 있고 lunchcatch.scheduler.enabled=true 인 배치 서버에서만 돈다.
 * 한 번의 UPDATE 로 끝나 배치 서버 두 대가 함께 돌아도 같은 행을 두 번 바꾸지 않는다. 앞 실행이 끝난 뒤 간격을 센다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PosterGenerationCleanupJob {

    private final PosterGenerationService posterGenerationService;

    @Scheduled(fixedDelayString = "${campaign.poster-generation.cleanup-interval}")
    public void failUnfinished() {
        int failed = posterGenerationService.failUnfinished();
        if (failed > 0) {
            log.warn("event=POSTER_GENERATION_UNFINISHED_FAILED count={}", failed);
        }
    }
}
