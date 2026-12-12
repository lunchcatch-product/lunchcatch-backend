package com.lunchcatch.campaign.poster.repository;

import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.entity.PosterGenerationStatus;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PosterGenerationRepository extends JpaRepository<PosterGeneration, Long> {

    Optional<PosterGeneration> findByCampaignIdAndRequestId(Long campaignId, String requestId);

    Optional<PosterGeneration> findByIdAndCampaignId(Long id, Long campaignId);

    boolean existsByCampaignIdAndStatusIn(Long campaignId, Collection<PosterGenerationStatus> statuses);

    /*
     * 생성을 시작하고 끝낼 때 행을 잠가 상태를 다시 본다.
     * 배치 서버의 정리 작업이 같은 행을 FAILED 로 끝내는 것과 겹쳐도 한쪽이 끝난 뒤의 상태를 보게 한다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from PosterGeneration g where g.id = :id")
    Optional<PosterGeneration> findByIdForUpdate(@Param("id") Long id);

    /*
     * 서버가 내려가 끝나지 않은 채 남은 요청을 끝낸다.
     * 그 요청을 맡은 서버만 generationId 를 알고 있어 다른 서버가 이어받을 수 없다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update PosterGeneration g
            set g.status = com.lunchcatch.campaign.poster.entity.PosterGenerationStatus.FAILED,
                g.errorCode = :errorCode,
                g.finishedAt = :now,
                g.updatedAt = :now
            where g.status in (com.lunchcatch.campaign.poster.entity.PosterGenerationStatus.PENDING,
                               com.lunchcatch.campaign.poster.entity.PosterGenerationStatus.RUNNING)
              and g.createdAt < :createdBefore
            """)
    int failUnfinishedBefore(@Param("createdBefore") LocalDateTime createdBefore,
            @Param("errorCode") String errorCode, @Param("now") LocalDateTime now);
}
