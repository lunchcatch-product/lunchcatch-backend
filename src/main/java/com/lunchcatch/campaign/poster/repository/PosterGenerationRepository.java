package com.lunchcatch.campaign.poster.repository;

import com.lunchcatch.campaign.poster.entity.PosterGeneration;
import com.lunchcatch.campaign.poster.entity.PosterGenerationStatus;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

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

    /*
     * 포스터가 더 이상 가리키지 않는 채로 보관 기간이 지난 결과 이미지를 가진 요청을 요청 번호 순으로 찾는다.
     * 채택된 이미지는 그 캠페인의 마지막 성공 요청의 것이라 뒤 성공 요청이 없어 걸리지 않는다. 포스터가 그 키를 가리키면 한 번 더 거른다.
     * 보관 기간은 요청이 성공한 때가 아니라 뒤 요청이 성공해 이 이미지가 채택에서 밀려난 때부터 센다.
     * 한 캠페인에는 끝나지 않은 요청이 하나뿐이라 요청 번호가 큰 성공 요청이 뒤 요청이다.
     */
    @Query("""
            select g from PosterGeneration g
            where g.resultImageKey is not null
              and g.id > :afterId
              and exists (select 1 from PosterGeneration n
                          where n.campaignId = g.campaignId
                            and n.status = com.lunchcatch.campaign.poster.entity.PosterGenerationStatus.SUCCEEDED
                            and n.id > g.id
                            and n.finishedAt < :supersededBefore)
              and not exists (select 1 from Poster p
                              where p.campaignId = g.campaignId
                                and p.imageObjectKey = g.resultImageKey)
            order by g.id
            """)
    List<PosterGeneration> findDiscardedImages(@Param("supersededBefore") LocalDateTime supersededBefore,
            @Param("afterId") Long afterId, Pageable pageable);

    /*
     * S3 객체를 지운 뒤 같은 키일 때만 비운다.
     * 그 사이 값이 바뀌었으면 건드리지 않는다.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update PosterGeneration g set g.resultImageKey = null where g.id = :id and g.resultImageKey = :key")
    int clearResultImageKey(@Param("id") Long id, @Param("key") String key);
}
