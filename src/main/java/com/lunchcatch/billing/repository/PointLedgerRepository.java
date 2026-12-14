package com.lunchcatch.billing.repository;

import com.lunchcatch.billing.dto.CampaignSpend;
import com.lunchcatch.billing.entity.EntryType;
import com.lunchcatch.billing.entity.PointLedger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/*
 * 원장 저장소다. 합계는 모두 부호가 있는 저장값을 그대로 더한 값이고, 행이 없으면 0 이다.
 * 잔액 계산에서 DEDUCT 를 빼는 규칙은 쿼리가 안고 있어서 호출하는 쪽이 같은 규칙을 다시 적지 않는다.
 */
public interface PointLedgerRepository extends JpaRepository<PointLedger, Long>, PointLedgerRepositoryCustom {

    // 잔액이다. 예약 단계에서 이미 빠진 금액이라 DEDUCT 는 더하지 않는다
    @Query("""
            select coalesce(sum(l.amount), 0L)
              from PointLedger l
             where l.ownerId = :ownerId
               and l.entryType <> com.lunchcatch.billing.entity.EntryType.DEDUCT
            """)
    long sumBalance(@Param("ownerId") Long ownerId);

    // 여러 점주의 잔액을 한 번에 구하며 원장이 없는 점주는 결과에 없다
    @Query("""
            select new com.lunchcatch.billing.repository.OwnerBalanceRow(l.ownerId, sum(l.amount))
              from PointLedger l
             where l.ownerId in :ownerIds
               and l.entryType <> com.lunchcatch.billing.entity.EntryType.DEDUCT
             group by l.ownerId
            """)
    List<OwnerBalanceRow> sumBalanceByOwnerIds(@Param("ownerIds") Collection<Long> ownerIds);

    // 같은 점주가 같은 멱등 키로 남긴 조정이다(uk_point_ledger_adjust_idem)
    Optional<PointLedger> findByOwnerIdAndIdempotencyKey(Long ownerId, String idempotencyKey);

    // PG_VS_CHARGE 대사(13번)가 묻는다. 결제당 CHARGE 는 많아야 한 줄이다(uk_point_ledger_payment_entry)
    Optional<PointLedger> findByPaymentIdAndEntryType(Long paymentId, EntryType entryType);

    // 예약 크기에서 해제 크기를 뺀 값이다. 예약 중 포인트의 원장 몫이고 소진 몫은 판정이 갖는다(#1287)
    @Query("""
            select coalesce(-sum(l.amount), 0L)
              from PointLedger l
             where l.ownerId = :ownerId
               and l.entryType in (com.lunchcatch.billing.entity.EntryType.RESERVE,
                                   com.lunchcatch.billing.entity.EntryType.RELEASE)
            """)
    long sumReservedNotReleased(@Param("ownerId") Long ownerId);

    // 기간 시작 전의 잔액이다. 변동 전후 잔액 누적의 출발점이 된다
    @Query("""
            select coalesce(sum(l.amount), 0L)
              from PointLedger l
             where l.ownerId = :ownerId
               and l.entryType <> com.lunchcatch.billing.entity.EntryType.DEDUCT
               and l.createdAt < :before
            """)
    long sumBalanceBefore(@Param("ownerId") Long ownerId, @Param("before") LocalDateTime before);

    // 그 영업일에 캠페인 여러 개가 돌려받은 RELEASE 합이다. RELEASE 가 없는 캠페인은 결과에 없다
    @Query("""
            select new com.lunchcatch.billing.dto.CampaignSpend(l.campaignId, sum(l.amount))
              from PointLedger l
             where l.entryType = com.lunchcatch.billing.entity.EntryType.RELEASE
               and l.campaignId in :campaignIds
               and l.businessDate = :businessDate
             group by l.campaignId
            """)
    List<CampaignSpend> sumReleaseForCampaignsOn(@Param("campaignIds") Collection<Long> campaignIds,
                                                 @Param("businessDate") LocalDate businessDate);

    /*
     * 집계 조회가 쓰는 점주와 캠페인과 유형별 합이다. 양수 행과 음수 행을 나눠 더해 ADJUST 의 방향을 살린다.
     * RESERVE 와 RELEASE 는 원장의 영업일로 묻는다.
     */
    @Query("""
            select new com.lunchcatch.billing.repository.LedgerSumRow(l.ownerId, l.campaignId, l.entryType,
                       sum(case when l.amount > 0 then l.amount else 0L end),
                       sum(case when l.amount < 0 then l.amount else 0L end))
              from PointLedger l
             where l.businessDate = :businessDate
               and l.entryType in (com.lunchcatch.billing.entity.EntryType.RESERVE,
                                   com.lunchcatch.billing.entity.EntryType.RELEASE)
             group by l.ownerId, l.campaignId, l.entryType
            """)
    List<LedgerSumRow> sumReserveReleaseOn(@Param("businessDate") LocalDate businessDate);

    // CHARGE, REFUND 는 영업일 컬럼이 없어 기록 시각 [from, to) 로 묻는다
    @Query("""
            select new com.lunchcatch.billing.repository.LedgerSumRow(l.ownerId, l.campaignId, l.entryType,
                       sum(case when l.amount > 0 then l.amount else 0L end),
                       sum(case when l.amount < 0 then l.amount else 0L end))
              from PointLedger l
             where l.createdAt >= :from
               and l.createdAt < :to
               and l.entryType in (com.lunchcatch.billing.entity.EntryType.CHARGE,
                                   com.lunchcatch.billing.entity.EntryType.REFUND)
             group by l.ownerId, l.campaignId, l.entryType
            """)
    List<LedgerSumRow> sumChargeRefundBetween(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /*
     * ADJUST 는 정정 대상 영업일에 붙인다. 대상 영업일이 없는 ADJUST(캠페인 없는 조정과 컬럼을 두기 전 행)는
     * 기록 시각이 [from, to) 인 날에 붙인다.
     */
    @Query("""
            select new com.lunchcatch.billing.repository.LedgerSumRow(l.ownerId, l.campaignId, l.entryType,
                       sum(case when l.amount > 0 then l.amount else 0L end),
                       sum(case when l.amount < 0 then l.amount else 0L end))
              from PointLedger l
             where l.entryType = com.lunchcatch.billing.entity.EntryType.ADJUST
               and (l.adjustTargetDate = :businessDate
                    or (l.adjustTargetDate is null and l.createdAt >= :from and l.createdAt < :to))
             group by l.ownerId, l.campaignId, l.entryType
            """)
    List<LedgerSumRow> sumAdjustOn(@Param("businessDate") LocalDate businessDate,
                                   @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    // 기록 시각이 [from, to) 인 양수 ADJUST 가 가리키는 정정 대상 영업일이다. 날짜 오름차순이고 중복이 없다
    @Query("""
            select distinct l.adjustTargetDate
              from PointLedger l
             where l.entryType = com.lunchcatch.billing.entity.EntryType.ADJUST
               and l.amount > 0
               and l.adjustTargetDate is not null
               and l.createdAt >= :from
               and l.createdAt < :to
             order by l.adjustTargetDate
            """)
    List<LocalDate> findCorrectionTargetDates(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /*
     * 전 점주의 미소진 포인트 가운데 원장 몫이다. before 이전에 기록된 CHARGE, REFUND, ADJUST 의 합이다.
     * 소진 몫(BILLED 단가 합)은 판정이 갖고 호출하는 쪽이 뺀다(#1287). RESERVE 와 RELEASE 는 잔액과 예약 중 포인트 사이에서 상쇄되어 세지 않는다.
     */
    @Query("""
            select coalesce(sum(l.amount), 0L)
              from PointLedger l
             where l.entryType in (com.lunchcatch.billing.entity.EntryType.CHARGE,
                                   com.lunchcatch.billing.entity.EntryType.REFUND,
                                   com.lunchcatch.billing.entity.EntryType.ADJUST)
               and l.createdAt < :before
            """)
    long sumUnspentLedgerBefore(@Param("before") LocalDateTime before);

    // 기록 시각이 [from, to) 인 미소진 포인트 변동 가운데 원장 몫이다. 위와 같은 세 유형을 센다
    @Query("""
            select coalesce(sum(l.amount), 0L)
              from PointLedger l
             where l.entryType in (com.lunchcatch.billing.entity.EntryType.CHARGE,
                                   com.lunchcatch.billing.entity.EntryType.REFUND,
                                   com.lunchcatch.billing.entity.EntryType.ADJUST)
               and l.createdAt >= :from
               and l.createdAt < :to
            """)
    long sumUnspentLedgerBetween(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    // 그 영업일에 RELEASE 가 이미 있는 캠페인이다. 점주 ID 와 종류로 걸러 idx_point_ledger_owner_type_created 를 탄다(#1241)
    @Query("""
            select distinct l.campaignId
              from PointLedger l
             where l.ownerId in :ownerIds
               and l.businessDate = :businessDate
               and l.entryType = com.lunchcatch.billing.entity.EntryType.RELEASE
            """)
    List<Long> findReleasedCampaignIds(@Param("ownerIds") Collection<Long> ownerIds,
                                       @Param("businessDate") LocalDate businessDate);

    /*
     * 캠페인 하나의 그 영업일 RESERVE 를 없을 때만 넣는다. 같은 캠페인과 영업일의 RESERVE 가 이미 있으면 그대로 둔다
     * (day_reserve_dedup_key UNIQUE). 00:00 예약은 점주 계정 행을 잠근 뒤 계획이 없는 캠페인만 쓰지만, 잠금 밖에서 같은 행을
     * 쓰는 경로가 생겨도 UNIQUE 위반으로 단계가 멈추지 않게 중복을 값을 바꾸지 않는 갱신으로 흡수한다.
     * 금액은 음수로 받는다(chk_point_ledger_amount_sign). 배치가 쓰므로 source 는 RECONCILIATION 이다.
     */
    @Modifying
    @Query(value = """
            INSERT INTO point_ledger
                (owner_id, campaign_id, business_date, entry_type, source, amount, created_at, updated_at)
            VALUES
                (:ownerId, :campaignId, :businessDate, 'RESERVE', 'RECONCILIATION', :amount, :now, :now)
            ON DUPLICATE KEY UPDATE point_ledger_id = point_ledger_id
            """, nativeQuery = true)
    int insertReserveIfAbsent(@Param("ownerId") Long ownerId,
                              @Param("campaignId") Long campaignId,
                              @Param("businessDate") LocalDate businessDate,
                              @Param("amount") long amount,
                              @Param("now") LocalDateTime now);

    /*
     * 캠페인 하나의 그 영업일 RELEASE 를 없을 때만 넣는다. 같은 캠페인과 영업일의 RELEASE 가 이미 있으면 그대로 둔다
     * (day_reserve_dedup_key UNIQUE). 이어받기로 두 실행이 겹쳐도 한쪽이 UNIQUE 위반으로 실패하지 않는다.
     * 중복은 값을 바꾸지 않는 갱신으로 흡수하고 INSERT IGNORE 는 쓰지 않는다.
     * 금액은 양수다(chk_point_ledger_amount_sign). 배치가 쓰므로 source 는 RECONCILIATION 이다.
     */
    @Modifying
    @Query(value = """
            INSERT INTO point_ledger
                (owner_id, campaign_id, business_date, entry_type, source, amount, created_at, updated_at)
            VALUES
                (:ownerId, :campaignId, :businessDate, 'RELEASE', 'RECONCILIATION', :amount, :now, :now)
            ON DUPLICATE KEY UPDATE point_ledger_id = point_ledger_id
            """, nativeQuery = true)
    int insertReleaseIfAbsent(@Param("ownerId") Long ownerId,
                              @Param("campaignId") Long campaignId,
                              @Param("businessDate") LocalDate businessDate,
                              @Param("amount") long amount,
                              @Param("now") LocalDateTime now);

    /*
     * 충전 직후 재예약 한 건을 없을 때만 넣는다(I-03). 같은 결제와 캠페인의 재예약이 이미 있으면 그대로 둔다
     * (uk_point_ledger_recharge_reserve_dedup). 중복은 값을 바꾸지 않는 갱신으로 흡수하고 INSERT IGNORE 는
     * 쓰지 않는다. 금액은 음수로 받는다(chk_point_ledger_amount_sign).
     */
    @Modifying
    @Query(value = """
            INSERT INTO point_ledger
                (owner_id, payment_id, campaign_id, business_date, entry_type, source, amount, created_at, updated_at)
            VALUES
                (:ownerId, :paymentId, :campaignId, :businessDate, 'RESERVE', 'RECONCILIATION', :amount, :now, :now)
            ON DUPLICATE KEY UPDATE point_ledger_id = point_ledger_id
            """, nativeQuery = true)
    int insertRechargeReserveIfAbsent(@Param("ownerId") Long ownerId,
                                      @Param("paymentId") Long paymentId,
                                      @Param("campaignId") Long campaignId,
                                      @Param("businessDate") LocalDate businessDate,
                                      @Param("amount") long amount,
                                      @Param("now") LocalDateTime now);
}
