package com.lunchcatch.coupon.entity;

import com.lunchcatch.coupon.exception.CouponErrorCode;
import com.lunchcatch.coupon.exception.CouponException;
import com.lunchcatch.global.entity.BaseTimeEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "member_coupon")
@AttributeOverride(name = "id", column = @Column(name = "member_coupon_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberCoupon extends BaseTimeEntity {

    @Column(name = "coupon_event_id", nullable = false, updatable = false)
    private Long couponEventId;

    @Column(name = "member_id", nullable = false, updatable = false)
    private Long memberId;

    @JdbcTypeCode(SqlTypes.BINARY)
    @Column(name = "coupon_code", nullable = false, updatable = false, columnDefinition = "BINARY(16)")
    private UUID couponCode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private MemberCouponStatus status;

    @Column(name = "usable_start_at", nullable = false, updatable = false)
    private LocalDateTime usableStartAt;

    @Column(name = "usable_end_at", nullable = false, updatable = false)
    private LocalDateTime usableEndAt;

    private MemberCoupon(Long memberId, Long eventId, UUID couponCode,
            LocalDateTime usableStartAt, LocalDateTime usableEndAt) {
        if (memberId == null || memberId <= 0 || eventId == null || eventId <= 0) {
            throw new IllegalArgumentException("회원과 이벤트 ID는 양수여야 한다.");
        }
        Objects.requireNonNull(couponCode);
        Objects.requireNonNull(usableStartAt);
        Objects.requireNonNull(usableEndAt);
        if (!usableEndAt.isAfter(usableStartAt)) {
            throw new IllegalArgumentException("쿠폰 사용 종료 시각은 시작 시각보다 늦어야 한다.");
        }
        this.memberId = memberId;
        this.couponEventId = eventId;
        this.couponCode = couponCode;
        this.usableStartAt = usableStartAt;
        this.usableEndAt = usableEndAt;
        this.status = MemberCouponStatus.ISSUED;
    }

    public static MemberCoupon issue(Long memberId, Long eventId, UUID couponCode,
            LocalDateTime usableStartAt, LocalDateTime usableEndAt) {
        return new MemberCoupon(memberId, eventId, couponCode, usableStartAt, usableEndAt);
    }

    // 미사용이고 사용 시간 안인 쿠폰인지 확인한다.
    public void validateUsable(LocalDateTime now) {
        Objects.requireNonNull(now);
        if (status == MemberCouponStatus.USED) {
            throw new CouponException(CouponErrorCode.COUPON_ALREADY_USED);
        }
        if (status != MemberCouponStatus.ISSUED
                || now.isBefore(usableStartAt) || !now.isBefore(usableEndAt)) {
            throw new CouponException(CouponErrorCode.COUPON_NOT_AVAILABLE);
        }
    }

    // 핀을 확인한 호출자가 행 잠금 아래에서 사용 처리한다.
    public void redeem(LocalDateTime now) {
        validateUsable(now);
        status = MemberCouponStatus.USED;
    }

    /**
     * 미사용 쿠폰의 사용 종료 시각에 도달했으면 만료 상태로 변경한다.
     *
     * @param now 한국 시간 기준 현재 시각
     */
    public void changeToExpired(LocalDateTime now) {
        if (status == MemberCouponStatus.ISSUED && !now.isBefore(usableEndAt)) {
            status = MemberCouponStatus.EXPIRED;
        }
    }

    /**
     * 미사용 쿠폰을 삭제 상태로 바꾼다.
     * 사용 완료 쿠폰은 거절하며 이미 삭제된 쿠폰은 추가로 변경하지 않는다.
     *
     * @return 이번 호출에서 처음 삭제했으면 true이며 이미 삭제된 쿠폰이면 false
     */
    public boolean remove() {
        if (status == MemberCouponStatus.USED) {
            throw new CouponException(CouponErrorCode.COUPON_ALREADY_USED);
        }
        if (status == MemberCouponStatus.REMOVED) {
            return false;
        }
        status = MemberCouponStatus.REMOVED;
        return true;
    }
}
