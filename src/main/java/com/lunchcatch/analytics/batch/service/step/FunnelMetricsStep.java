package com.lunchcatch.analytics.batch.service.step;

import com.lunchcatch.adserving.contract.CampaignImpressionStats;
import com.lunchcatch.analytics.batch.FunnelMetrics;
import com.lunchcatch.analytics.batch.repository.FunnelAnalyticsRepository;
import com.lunchcatch.analytics.batch.service.AggregationSources;
import com.lunchcatch.analytics.batch.service.AggregationStep;
import com.lunchcatch.coupon.contract.DailyCampaignCouponStats;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/*
 * 퍼널(A-03)의 일별 값을 모아 daily_funnel_analytics 의 그날 한 행으로 교체한다.
 *
 * 노출은 AdservingStatsQueryService, 발급과 사용은 CouponStatsQueryService 가 캠페인별로 세어 주고
 * 분석은 캠페인 전체를 더한다. 유효 노출은 쿠폰 소진 뒤 노출을 포함한다.
 *
 * 찜은 계약의 wishCount 를 캠페인 전체로 더한다. 원천인 swipe_log 가 재집계 한계와 같은 13개월을 보관해서
 * 지난 날짜를 다시 집계해도 찜 수가 0 으로 덮이지 않는다(#33).
 */
@Component
@Order(400)
public class FunnelMetricsStep implements AggregationStep<FunnelMetrics> {

    private final AggregationSources sources;
    private final FunnelAnalyticsRepository repository;
    private final Clock clock;

    public FunnelMetricsStep(
            AggregationSources sources,
            FunnelAnalyticsRepository repository,
            Clock clock) {
        this.sources = sources;
        this.repository = repository;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "FunnelMetricsStep";
    }

    @Override
    public FunnelMetrics collect(LocalDate businessDate) {
        long valid = 0;
        long invalid = 0;
        long wished = 0;
        for (CampaignImpressionStats stats : sources.campaignStats(businessDate)) {
            valid += stats.validCount();
            invalid += stats.expiredOrUnknownCount() + stats.notOwnerCount();
            wished += stats.wishCount();
        }
        long issued = 0;
        long redeemed = 0;
        for (DailyCampaignCouponStats stats : sources.dailyCampaignStats(businessDate)) {
            issued += stats.issuedCount();
            redeemed += stats.usedCount();
        }
        return new FunnelMetrics(valid, invalid, wished, issued, redeemed);
    }

    @Override
    public int publish(LocalDate businessDate, FunnelMetrics collected) {
        repository.replace(businessDate, collected, LocalDateTime.now(clock));
        return 1;
    }
}
