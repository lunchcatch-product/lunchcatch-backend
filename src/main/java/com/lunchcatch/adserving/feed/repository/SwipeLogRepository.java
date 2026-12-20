package com.lunchcatch.adserving.feed.repository;

import com.lunchcatch.adserving.contract.SwipeAction;
import com.lunchcatch.adserving.feed.entity.SwipeLog;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface SwipeLogRepository extends JpaRepository<SwipeLog, Long>, SwipeLogInsert {

    // uk_swipe_log_serve_member 로 그 카드를 이미 넘겼는지 본다
    boolean existsByServeIdAndMemberId(UUID serveId, Long memberId);

    // idx_swipe_member_date 로 그 사용자의 기간 안 찜만 업종별로 센다.
    default List<CategoryWishCount> countWishesByCategory(Long memberId, LocalDate from, LocalDate to) {
        return countByCategory(memberId, from, to, SwipeAction.WISH);
    }

    @Query("""
            select new com.lunchcatch.adserving.feed.repository.CategoryWishCount(s.categoryCode, count(s))
            from SwipeLog s
            where s.memberId = :memberId
              and s.businessDate between :from and :to
              and s.action = :action
            group by s.categoryCode
            """)
    List<CategoryWishCount> countByCategory(@Param("memberId") Long memberId,
                                            @Param("from") LocalDate from,
                                            @Param("to") LocalDate to,
                                            @Param("action") SwipeAction action);

    // idx_swipe_date 로 그날 찜만 캠페인별로 센다.
    default List<CampaignSwipeCount> countWishesByCampaign(LocalDate businessDate) {
        return countByCampaign(businessDate, SwipeAction.WISH);
    }

    // idx_swipe_date 로 그날 패스만 캠페인별로 센다.
    default List<CampaignSwipeCount> countPassesByCampaign(LocalDate businessDate) {
        return countByCampaign(businessDate, SwipeAction.PASS);
    }

    @Query("""
            select new com.lunchcatch.adserving.feed.repository.CampaignSwipeCount(s.campaignId, count(s))
            from SwipeLog s
            where s.businessDate = :businessDate
              and s.action = :action
            group by s.campaignId
            """)
    List<CampaignSwipeCount> countByCampaign(@Param("businessDate") LocalDate businessDate,
                                            @Param("action") SwipeAction action);

    // idx_swipe_date 로 그날 찜만 회원별로 세어 회원 ID 오름차순으로 돌려준다.
    default List<MemberSwipeCount> countWishesByMember(LocalDate businessDate) {
        return countByMember(businessDate, SwipeAction.WISH);
    }

    @Query("""
            select new com.lunchcatch.adserving.feed.repository.MemberSwipeCount(s.memberId, count(s))
            from SwipeLog s
            where s.businessDate = :businessDate
              and s.action = :action
            group by s.memberId
            order by s.memberId
            """)
    List<MemberSwipeCount> countByMember(@Param("businessDate") LocalDate businessDate,
                                         @Param("action") SwipeAction action);

    // idx_swipe_date(business_date, member_id) 만 읽고 회원 ID 를 조회한다(#156).
    @Query("select distinct s.memberId from SwipeLog s where s.businessDate = :businessDate")
    List<Long> findSwipedMemberIds(@Param("businessDate") LocalDate businessDate);

    /*
     * 보관 기간이 지난 영업일의 행을 limit 개까지 지운다.
     * 문장마다 따로 커밋한다(#610).
     */
    @Transactional
    @Modifying
    @Query(value = "DELETE FROM swipe_log WHERE business_date < :before LIMIT :limit", nativeQuery = true)
    int deleteBusinessDateBefore(@Param("before") LocalDate before, @Param("limit") int limit);
}
