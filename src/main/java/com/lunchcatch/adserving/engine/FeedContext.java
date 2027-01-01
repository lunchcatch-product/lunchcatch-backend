package com.lunchcatch.adserving.engine;

import com.lunchcatch.adserving.engine.FeedAssembler.Viewer;
import com.lunchcatch.adserving.engine.entity.DiscountType;
import com.lunchcatch.adserving.engine.filter.FrequencyFilter;
import java.util.HashSet;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;

/*
 * 한 사용자에게 카드를 고를 때 후보 말고 필요한 값이다. service 가 저장소와 다른 도메인에서 읽어 넘긴다.
 * pacing 이 null 이면 정산에서 예산을 읽지 못한 것이다. 그때는 예산 규칙을 건너뛰고 배분 슬롯도 관련성으로 채운다(#307).
 * maxDiscount 는 후보를 읽은 범위 전체에서 할인 종류마다의 최댓값이다. 점수 상위 행만 받아도 DB 의 순위와 같은 점수를 매기려고 DB 에서 받는다(#230).
 */
public record FeedContext(
        LocalDate businessDate,
        Viewer viewer,
        Set<Long> excludedCampaignIds,
        Set<String> categories,
        FeedSort sort,
        Map<String, Double> categoryPreference,
        Map<Long, Integer> dailyServedCounts,
        Set<Long> sessionServedCampaignIds,
        Map<Long, CampaignPacing> pacing,
        Map<DiscountType, Integer> maxDiscount
) {

    public boolean pacingAvailable() {
        return pacing != null;
    }

    // 후보를 읽기 전에 뺄 수 있는 캠페인이다. 그날 찜하거나 패스한 것, 하루 횟수를 채운 것, 이번 세션에 내려준 것이다(#230)
    public Set<Long> campaignIdsToSkip() {
        Set<Long> skip = new HashSet<>(excludedCampaignIds);
        dailyServedCounts.forEach((id, count) -> {
            if (count >= FrequencyFilter.DAILY_SERVE_LIMIT) {
                skip.add(id);
            }
        });
        skip.addAll(sessionServedCampaignIds);
        return skip;
    }

    // 읽은 후보로 정해지는 진행률과 할인 최댓값만 바꾼 문맥이다
    public FeedContext withCandidates(Map<Long, CampaignPacing> pacing, Map<DiscountType, Integer> maxDiscount) {
        return new FeedContext(businessDate, viewer, excludedCampaignIds, categories, sort, categoryPreference,
                dailyServedCounts, sessionServedCampaignIds, pacing, maxDiscount);
    }
}
