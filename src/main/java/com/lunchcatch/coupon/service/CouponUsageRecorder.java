package com.lunchcatch.coupon.service;

import com.lunchcatch.coupon.contract.CouponRedeemedEvent;
import com.lunchcatch.coupon.dto.CouponUseResponse;
import com.lunchcatch.coupon.entity.CouponEvent;
import com.lunchcatch.coupon.entity.CouponUsageHistory;
import com.lunchcatch.coupon.entity.MemberCoupon;
import com.lunchcatch.coupon.repository.CouponUsageHistoryRepository;
import com.lunchcatch.global.config.ClockConfig;
import java.time.temporal.ChronoUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/*
 * 사용 처리한 쿠폰의 이력을 저장하고 사용 이벤트를 발행한다.
 * 핀 사용과 QR 사용이 함께 쓰며 쿠폰을 USED 로 바꾼 호출자의 트랜잭션 안에서 부른다.
 */
@Component
@RequiredArgsConstructor
public class CouponUsageRecorder {

    private static final String REDEEMED_EVENT_ID_PREFIX = "coupon-redeemed:";
    private static final int HALF_MICROSECOND_NANOS = 500;

    private final CouponUsageHistoryRepository couponUsageHistoryRepository;
    private final ApplicationEventPublisher eventPublisher;

    // 사용 이력을 쿠폰 상태와 함께 DB 에 반영하고 확정한 사용 결과를 돌려준다.
    public CouponUseResponse record(MemberCoupon coupon, CouponEvent event, int discount) {
        CouponUsageHistory history = couponUsageHistoryRepository.saveAndFlush(
                CouponUsageHistory.record(coupon.getId(), event.getStoreId(), discount));
        eventPublisher.publishEvent(new CouponRedeemedEvent(
                REDEEMED_EVENT_ID_PREFIX + coupon.getId(),
                history.getCreatedAt(),
                coupon.getMemberId(),
                event.getCampaignId(),
                event.getStoreId(),
                event.getId(),
                coupon.getId()));
        // MySQL DATETIME(6)과 같은 정밀도로 auditing 시각을 반올림한다.
        return new CouponUseResponse(coupon.getId(), history.getId(), discount,
                history.getCreatedAt().plusNanos(HALF_MICROSECOND_NANOS).truncatedTo(ChronoUnit.MICROS)
                        .atZone(ClockConfig.ZONE).toOffsetDateTime());
    }
}
