package com.lunchcatch.coupon.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.coupon.contract.CouponRedeemedEvent;
import com.lunchcatch.coupon.dto.CouponUseResponse;
import com.lunchcatch.coupon.entity.CouponEvent;
import com.lunchcatch.coupon.entity.CouponUsageHistory;
import com.lunchcatch.coupon.entity.MemberCoupon;
import com.lunchcatch.coupon.repository.CouponUsageHistoryRepository;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("쿠폰 사용 이력 기록")
class CouponUsageRecorderTest {

    private static final LocalDateTime AUDITED_AT = LocalDateTime.of(2026, 10, 10, 12, 0, 0, 123_456_789);

    private final CouponUsageHistoryRepository histories = mock(CouponUsageHistoryRepository.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);

    @Test
    void 할인액을_저장하고_이력의_생성_시각으로_응답과_이벤트를_만든다() {
        CouponEvent event = BeanUtils.instantiateClass(CouponEvent.class);
        ReflectionTestUtils.setField(event, "id", 21L);
        ReflectionTestUtils.setField(event, "campaignId", 91L);
        ReflectionTestUtils.setField(event, "storeId", 10L);
        MemberCoupon coupon = MemberCoupon.issue(17L, 21L, UUID.randomUUID(),
                AUDITED_AT.minusHours(1), AUDITED_AT.plusHours(1));
        ReflectionTestUtils.setField(coupon, "id", 1001L);
        when(histories.saveAndFlush(any())).thenAnswer(invocation -> {
            CouponUsageHistory history = invocation.getArgument(0);
            assertThat(history.getDiscountAmount()).isEqualTo(680);
            ReflectionTestUtils.setField(history, "id", 55L);
            ReflectionTestUtils.setField(history, "createdAt", AUDITED_AT);
            return history;
        });

        CouponUseResponse response = new CouponUsageRecorder(histories, eventPublisher).record(coupon, event, 680);

        assertThat(response).isEqualTo(new CouponUseResponse(1001L, 55L, 680,
                OffsetDateTime.parse("2026-10-10T12:00:00.123457+09:00")));
        verify(eventPublisher).publishEvent(new CouponRedeemedEvent(
                "coupon-redeemed:1001", AUDITED_AT, 17, 91, 10, 21, 1001));
    }
}
