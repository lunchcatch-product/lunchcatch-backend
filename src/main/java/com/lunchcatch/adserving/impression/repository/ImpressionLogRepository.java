package com.lunchcatch.adserving.impression.repository;

import com.lunchcatch.adserving.impression.entity.ImpressionLog;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ImpressionLogRepository extends JpaRepository<ImpressionLog, Long>, ImpressionLogInsert {

    // 같은 노출(serveId, 요청 사용자)이 이미 저장됐는지 본다. uk_impression_log_serve_member 로 찾는다(#156).
    Optional<ImpressionLog> findByServeIdAndMemberId(UUID serveId, Long memberId);

    /*
     * 잠금 읽기(FOR SHARE)로 읽는다. 트랜잭션의 스냅샷이 아니라 최신 커밋을 본다.
     * 같은 노출이 동시에 와서 INSERT IGNORE 가 0행일 때, 스냅샷을 잡은 뒤 커밋된 먼저 넣은 쪽의 행을 읽으려는 것이다(#781).
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select l from ImpressionLog l where l.serveId = :serveId and l.memberId = :memberId")
    Optional<ImpressionLog> findForShare(@Param("serveId") UUID serveId, @Param("memberId") Long memberId);

    /*
     * 하루 노출을 캠페인별로 한 번 훑어 판정과 사유를 함께 센다. 같은 행들에서 세어 축끼리의 합이 맞는다.
     * 시간대(24칸)는 countValidByCampaignAndHourOn 이, 수가 정해지지 않은 슬롯 이름표는 countValidByCampaignAndSlotOn 이 따로 센다.
     * 집계 조회가 한 읽기 전용 트랜잭션에서 셋을 불러 같은 스냅샷을 본다.
     * idx_imp_date_reason 의 앞 열로 그날 행만 읽는다.
     */
    @Query(value = """
            SELECT campaign_id AS campaignId,
                   SUM(CASE WHEN validity = 'VALID' THEN 1 ELSE 0 END) AS validCount,
                   SUM(CASE WHEN validity = 'VALID' AND sold_out THEN 1 ELSE 0 END) AS soldOutCount,
                   SUM(CASE WHEN invalid_reason = 'EXPIRED_OR_UNKNOWN' THEN 1 ELSE 0 END) AS expiredOrUnknownCount,
                   SUM(CASE WHEN invalid_reason = 'NOT_OWNER' THEN 1 ELSE 0 END) AS notOwnerCount
              FROM impression_log
             WHERE business_date = :businessDate
             GROUP BY campaign_id
             ORDER BY campaign_id
            """, nativeQuery = true)
    List<CampaignCounts> countByCampaignOn(@Param("businessDate") LocalDate businessDate);

    /*
     * 그날 유효 노출을 캠페인과 슬롯 이름표로 묶어 센다. 이름표를 알지 않고 남은 값 그대로 센다(#978).
     * 유효 노출은 serve 기록에서 슬롯을 옮겨 적어 이름표가 비지 않는다.
     */
    @Query(value = """
            SELECT campaign_id AS campaignId,
                   slot_type AS slotType,
                   COUNT(*) AS validCount
              FROM impression_log
             WHERE business_date = :businessDate
               AND validity = 'VALID'
             GROUP BY campaign_id, slot_type
            """, nativeQuery = true)
    List<SlotCounts> countValidByCampaignAndSlotOn(@Param("businessDate") LocalDate businessDate);

    /*
     * 그날 유효 노출을 캠페인과 받은 시각(created_at)의 시로 묶어 센다. 노출이 없는 시는 행이 없다.
     * created_at 은 엔티티에 매핑하지 않아 네이티브 쿼리로 쓴다.
     */
    @Query(value = """
            SELECT campaign_id AS campaignId,
                   HOUR(created_at) AS hour,
                   COUNT(*) AS validCount
              FROM impression_log
             WHERE business_date = :businessDate
               AND validity = 'VALID'
             GROUP BY campaign_id, HOUR(created_at)
            """, nativeQuery = true)
    List<HourlyCounts> countValidByCampaignAndHourOn(@Param("businessDate") LocalDate businessDate);

    // idx_imp_date_reason 의 두 열로 그날 무효 노출만 읽는다.
    @Query(value = """
            SELECT campaign_id AS campaignId,
                   member_id AS memberId,
                   SUM(CASE WHEN invalid_reason = 'EXPIRED_OR_UNKNOWN' THEN 1 ELSE 0 END) AS expiredOrUnknownCount,
                   SUM(CASE WHEN invalid_reason = 'NOT_OWNER' THEN 1 ELSE 0 END) AS notOwnerCount
              FROM impression_log
             WHERE business_date = :businessDate
               AND invalid_reason IS NOT NULL
             GROUP BY campaign_id, member_id
             ORDER BY campaign_id, member_id
            """, nativeQuery = true)
    List<MemberInvalidCounts> countInvalidByMemberOn(@Param("businessDate") LocalDate businessDate);

    /*
     * 캠페인 안에서 회원을 유효 노출이 많은 순으로 매겨 상위 topMembers 명의 합을 낸다.
     * 같은 건수의 회원끼리 순서가 갈려도 상위 합은 같다. 순서를 고정하려고 회원 ID 를 둘째 기준으로 둔다.
     */
    @Query(value = """
            SELECT ranked.campaign_id AS campaignId,
                   COUNT(*) AS distinctMemberCount,
                   SUM(CASE WHEN ranked.rn <= :topMembers THEN ranked.cnt ELSE 0 END) AS topMembersValidCount
              FROM (
                    SELECT campaign_id,
                           COUNT(*) AS cnt,
                           ROW_NUMBER() OVER (PARTITION BY campaign_id ORDER BY COUNT(*) DESC, member_id) AS rn
                      FROM impression_log
                     WHERE business_date = :businessDate
                       AND validity = 'VALID'
                     GROUP BY campaign_id, member_id
                   ) ranked
             GROUP BY ranked.campaign_id
             ORDER BY ranked.campaign_id
            """, nativeQuery = true)
    List<MemberConcentration> concentrationByCampaignOn(@Param("businessDate") LocalDate businessDate,
                                                        @Param("topMembers") int topMembers);

    interface CampaignCounts {
        long getCampaignId();
        long getValidCount();
        long getSoldOutCount();
        long getExpiredOrUnknownCount();
        long getNotOwnerCount();
    }

    interface SlotCounts {
        long getCampaignId();
        String getSlotType();
        long getValidCount();
    }

    interface HourlyCounts {
        long getCampaignId();
        int getHour();
        long getValidCount();
    }

    interface MemberInvalidCounts {
        long getCampaignId();
        long getMemberId();
        long getExpiredOrUnknownCount();
        long getNotOwnerCount();
    }

    interface MemberConcentration {
        long getCampaignId();
        long getDistinctMemberCount();
        long getTopMembersValidCount();
    }

    /*
     * 보관 기간이 지난 영업일의 행을 limit 개까지 지운다.
     * 문장마다 따로 커밋한다(#610).
     */
    @Transactional
    @Modifying
    @Query(value = "DELETE FROM impression_log WHERE business_date < :before LIMIT :limit", nativeQuery = true)
    int deleteBusinessDateBefore(@Param("before") LocalDate before, @Param("limit") int limit);

    @Query(value = """
            SELECT DISTINCT member_id
              FROM impression_log
             WHERE business_date = :businessDate
               AND invalid_reason IS NULL
            """, nativeQuery = true)
    List<Long> findValidMemberIdsOn(@Param("businessDate") LocalDate businessDate);
}
