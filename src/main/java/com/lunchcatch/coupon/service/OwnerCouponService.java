package com.lunchcatch.coupon.service;

import com.lunchcatch.auth.exception.AuthErrorCode;
import com.lunchcatch.campaign.contract.CampaignQueryService;
import com.lunchcatch.coupon.CouponQueryLimits;
import com.lunchcatch.coupon.dto.CouponUsageHistoryResponse;
import com.lunchcatch.coupon.dto.OwnerCouponDailyUsageResponse;
import com.lunchcatch.coupon.dto.OwnerCouponSummaryResponse;
import com.lunchcatch.coupon.entity.CouponUsageHistory;
import com.lunchcatch.coupon.exception.CouponErrorCode;
import com.lunchcatch.coupon.exception.CouponException;
import com.lunchcatch.coupon.repository.CouponEventRepository;
import com.lunchcatch.coupon.repository.CouponUsageHistoryRepository;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.global.exception.CommonErrorCode;
import com.lunchcatch.global.response.CursorPageResponse;
import com.lunchcatch.global.response.PageCursor;
import com.lunchcatch.global.response.PageTokens;
import com.lunchcatch.owner.contract.OwnerAccountStatus;
import com.lunchcatch.owner.contract.OwnerStatusQuery;
import com.lunchcatch.store.contract.StoreQueryService;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OwnerCouponService {

    private final OwnerStatusQuery ownerStatusQuery;
    private final CampaignQueryService campaignQueryService;
    private final CouponEventRepository couponEventRepository;
    private final CouponUsageHistoryRepository couponUsageHistoryRepository;
    private final StoreQueryService storeQueryService;

    public OwnerCouponSummaryResponse summary(Long ownerId, long campaignId, LocalDate from, LocalDate to) {
        if (campaignId <= 0 || from == null || to == null || from.isAfter(to)
                || ChronoUnit.DAYS.between(from, to) >= CouponQueryLimits.MAX_SUMMARY_DAYS || to.equals(LocalDate.MAX)) {
            throw new IllegalArgumentException("campaignId must be positive and the inclusive date range must be 1 to "
                    + CouponQueryLimits.MAX_SUMMARY_DAYS + " days");
        }
        validateActiveOwner(ownerId);
        boolean owned = campaignQueryService.findAllById(List.of(campaignId)).stream()
                .anyMatch(campaign -> ownerId.equals(campaign.ownerId()));
        if (!owned) {
            log.info("event=OWNER_COUPON_SUMMARY_FAILED reason=CAMPAIGN_ACCESS_DENIED ownerId={} campaignId={} errorCode={}",
                    ownerId, campaignId, CouponErrorCode.COUPON_ACCESS_DENIED.getCode());
            throw new CouponException(CouponErrorCode.COUPON_ACCESS_DENIED);
        }

        var counts = couponEventRepository.findOwnerSummary(campaignId, from, to, from.atStartOfDay(), to.plusDays(1).atStartOfDay());
        return new OwnerCouponSummaryResponse(campaignId, from, to,
                counts.getTotalQuantity(), counts.getIssuedCount(), counts.getUsedCount(), counts.getRemainingQuantity());
    }

    // 매장 관리 권한을 확인한 뒤 실제 사용일의 건수를 조회하고 사용이 없는 날짜를 채운다.
    public OwnerCouponDailyUsageResponse getDailyUsages(Long ownerId, long storeId, LocalDate from, LocalDate to) {
        if (storeId <= 0 || from == null || to == null || from.isAfter(to)
                || ChronoUnit.DAYS.between(from, to) >= CouponQueryLimits.MAX_SUMMARY_DAYS || to.equals(LocalDate.MAX)) {
            throw new IllegalArgumentException("storeId must be positive and the inclusive date range must be 1 to "
                    + CouponQueryLimits.MAX_SUMMARY_DAYS + " days");
        }
        validateActiveOwner(ownerId);
        if (!storeQueryService.canManageStore(ownerId, storeId)) {
            throw new CouponException(CouponErrorCode.COUPON_ACCESS_DENIED);
        }

        var counts = couponUsageHistoryRepository.findDailyUsageCounts(
                        storeId, from.atStartOfDay(), to.plusDays(1).atStartOfDay()).stream()
                .collect(Collectors.toMap(CouponUsageHistoryRepository.DailyUsageCount::getBusinessDate,
                        CouponUsageHistoryRepository.DailyUsageCount::getUsedCount));
        var items = from.datesUntil(to.plusDays(1))
                .map(day -> new OwnerCouponDailyUsageResponse.Item(day, counts.getOrDefault(day, 0L)))
                .toList();
        long totalUsedCount = items.stream().mapToLong(OwnerCouponDailyUsageResponse.Item::usedCount).sum();
        return new OwnerCouponDailyUsageResponse(storeId, from, to, totalUsedCount, items);
    }

    /**
     * ACTIVE 점주의 매장 사용 이력을 한국 날짜 범위와 커서로 조회한다.
     *
     * @param ownerId 인증된 점주의 ID
     * @param storeId 조회할 매장 ID
     * @param from 조회 시작일이며, 해당 날짜 00:00을 포함한다
     * @param to 조회 종료일이며, 다음 날짜 00:00은 제외한다
     * @param pageSize 조회 항목 수이며, 1 이상 100 이하이다
     * @param pageToken 같은 매장과 날짜 범위에서 받은 다음 페이지 토큰이며, null이면 첫 페이지이다
     * @return 확정 사용 결과 목록과 다음 페이지 토큰
     */
    public CursorPageResponse<CouponUsageHistoryResponse> getUsages(
            Long ownerId, Long storeId, LocalDate from, LocalDate to, int pageSize, String pageToken) {
        validateActiveOwner(ownerId);
        if (!storeQueryService.canManageStore(ownerId, storeId)) {
            log.info("event=COUPON_USAGE_HISTORY_FAILED ownerId={} storeId={} reason=STORE_NOT_MANAGEABLE errorCode={}",
                    ownerId, storeId, AuthErrorCode.ROLE_NOT_ALLOWED.getCode());
            throw new CouponException(AuthErrorCode.ROLE_NOT_ALLOWED);
        }
        validateDateRange(from, to);
        DateRange dateRange = parseDateRange(from, to);
        UsageCursor cursor = parsePageToken(pageToken, storeId, from, to);

        List<CouponUsageHistory> histories = findUsageHistories(storeId, dateRange, cursor, pageSize);
        boolean hasNext = histories.size() > pageSize;
        List<CouponUsageHistory> page = hasNext ? histories.subList(0, pageSize) : histories;
        if (page.isEmpty()) {
            return CursorPageResponse.of(List.of(), null);
        }

        List<CouponUsageHistoryResponse> items = createUsageHistoryResponses(page);
        String nextPageToken = createNextPageToken(page, storeId, from, to, hasNext);

        return CursorPageResponse.of(items, nextPageToken);
    }

    private void validateActiveOwner(Long ownerId) {
        if (ownerStatusQuery.findCurrentStatus(ownerId).orElse(null) != OwnerAccountStatus.ACTIVE) {
            log.info("event=OWNER_COUPON_QUERY_FAILED reason=OWNER_NOT_ACTIVE errorCode={} ownerId={}",
                    AuthErrorCode.ROLE_NOT_ALLOWED.getCode(), ownerId);
            throw new CouponException(AuthErrorCode.ROLE_NOT_ALLOWED);
        }
    }

    // 조회 범위 검증하며 조회 기간의 길이는 제한하지 않는다.
    private void validateDateRange(LocalDate from, LocalDate to) {
        if (from.isAfter(to) || to.equals(LocalDate.MAX)) {
            throw new CouponException(CommonErrorCode.INVALID_INPUT);
        }
    }

    // 시작일 00:00 이상부터 종료일 다음 날 00:00 미만까지의 조회 범위로 변환한다.
    private DateRange parseDateRange(LocalDate from, LocalDate to) {
        return new DateRange(from.atStartOfDay(), to.plusDays(1).atStartOfDay());
    }

    // 커서의 형식과 매장 및 조회 기간이 이번 요청과 일치하는지 검증한다.
    private UsageCursor parsePageToken(String pageToken, Long storeId, LocalDate from, LocalDate to) {
        if (pageToken == null) {
            return new UsageCursor(null, null);
        }
        PageCursor cursor = PageTokens.decode(pageToken);
        if (cursor == null || cursor.id() <= 0 || cursor.sortValue() == null) {
            throw new CouponException(CommonErrorCode.INVALID_INPUT);
        }
        String[] values = cursor.sortValue().split("\\|", -1);
        if (values.length != 4 || !values[1].equals(storeId.toString())
                || !values[2].equals(from.toString()) || !values[3].equals(to.toString())) {
            throw new CouponException(CommonErrorCode.INVALID_INPUT);
        }
        try {
            LocalDateTime useTime = LocalDateTime.parse(values[0]);
            if (useTime.toLocalDate().isBefore(from) || useTime.toLocalDate().isAfter(to)) {
                throw new CouponException(CommonErrorCode.INVALID_INPUT);
            }
            return new UsageCursor(useTime, cursor.id());
        } catch (DateTimeException e) {
            throw new CouponException(CommonErrorCode.INVALID_INPUT, e);
        }
    }

    // 다음 페이지의 존재를 확인할 수 있도록 요청한 크기보다 한 건 더 조회한다.
    private List<CouponUsageHistory> findUsageHistories(
            Long storeId, DateRange dateRange, UsageCursor cursor, int pageSize) {
        return couponUsageHistoryRepository.findPage(storeId, dateRange.fromInclusive(), dateRange.toExclusive(),
                cursor.useTime(), cursor.id(), pageSize + 1);
    }

    // 저장된 확정 할인액과 사용 시각으로 응답 목록을 구성한다.
    private List<CouponUsageHistoryResponse> createUsageHistoryResponses(List<CouponUsageHistory> page) {
        return page.stream()
                .map(history -> new CouponUsageHistoryResponse(history.getId(), history.getMemberCouponId(),
                        history.getDiscountAmount(), history.getCreatedAt().atZone(ClockConfig.ZONE).toOffsetDateTime()))
                .toList();
    }

    // 다음 페이지가 있을 때만 마지막 사용 이력과 조회 조건으로 토큰을 만든다.
    private String createNextPageToken(
            List<CouponUsageHistory> page, Long storeId, LocalDate from, LocalDate to, boolean hasNext) {
        if (!hasNext) {
            return null;
        }
        CouponUsageHistory last = page.getLast();
        return PageTokens.encode(new PageCursor(last.getId(),
                last.getCreatedAt() + "|" + storeId + "|" + from + "|" + to));
    }

    private record DateRange(LocalDateTime fromInclusive, LocalDateTime toExclusive) {
    }

    private record UsageCursor(LocalDateTime useTime, Long id) {
    }
}
