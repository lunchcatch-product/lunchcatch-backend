package com.lunchcatch.adserving.engine;

import com.lunchcatch.adserving.engine.entity.DiscountType;
import com.lunchcatch.adserving.engine.filter.AudienceFilter;
import com.lunchcatch.adserving.engine.filter.BudgetFilter;
import com.lunchcatch.adserving.engine.filter.CandidateFilter;
import com.lunchcatch.adserving.engine.filter.CategoryFilter;
import com.lunchcatch.adserving.engine.filter.ExclusionFilter;
import com.lunchcatch.adserving.engine.filter.FrequencyFilter;
import com.lunchcatch.adserving.engine.score.CategorySignal;
import com.lunchcatch.adserving.engine.score.DiscountSignal;
import com.lunchcatch.adserving.engine.score.DistanceSignal;
import com.lunchcatch.adserving.engine.score.RelevanceSignal;
import com.lunchcatch.adserving.engine.score.ScoringPool;
import com.lunchcatch.global.geo.GeoDistance;
import com.lunchcatch.member.contract.AgeGroup;
import com.lunchcatch.member.contract.Gender;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/*
 * 그날 후보에서 한 사용자에게 내려줄 카드 10장을 고른다. DB 와 HTTP 를 모르는 계산이라 계층 밖에 둔다.
 * 배분 3장(1, 4, 7번)은 예산 소진 진행률 오름차순, 나머지는 관련성 점수 순이다(FR-093, FR-094, FR-096).
 * 점수 식과 빈 자리 처리는 #307 에서 정했고 설계서 4장에 있다.
 *
 * 피드 배정의 진입점은 assemble 하나다. 거르기 조건은 FILTERS, 관련성 점수 항목은 SIGNALS, 배분 순서는 AllocationOrder 가 갖는다.
 * 규칙을 더하려면 그 목록에 구현을 하나 더한다. 엔진을 통째로 바꿀 때는 FeedService 가 부르는 이 호출 하나를 인터페이스로 바꾼다(#978).
 */
public final class FeedAssembler {

    public static final int FEED_SIZE = 10;

    // 응답의 radiusM 으로 내는 단계다(FR-064). 낸 카드를 모두 덮는 가장 작은 값이고 카드가 없으면 마지막 값이다(#230)
    static final List<Integer> RESPONSE_RADII_M = List.of(1000, 2000, 3000, 5000);

    // 후보를 읽는 범위이자 거리 점수의 분모다. 캠페인이 고를 수 있는 노출 반경의 최댓값이다(#230)
    public static final int READ_RADIUS_M = 3000;

    // 배분 슬롯의 자리다. 1부터 센다.
    static final Set<Integer> ALLOCATION_POSITIONS = Set.of(1, 4, 7);

    // 후보 하나를 이 사용자에게 내보내려면 모두 통과해야 하는 조건들이다
    private static final List<CandidateFilter> FILTERS = List.of(new ExclusionFilter(), new CategoryFilter(),
            new AudienceFilter(), new FrequencyFilter(), new BudgetFilter());

    // 관련성 점수 = 거리 0.45 + 카테고리 선호도 0.35 + 할인 0.20 이다
    private static final List<RelevanceSignal> SIGNALS = List.of(new DistanceSignal(), new CategorySignal(),
            new DiscountSignal());

    // 배정 규칙의 버전이다. 거르기, 점수, 순서, 자리 배치를 바꾸는 PR 이 올린다(#977)
    public static final String ENGINE_VERSION = "3";

    private static final Comparator<Placed> NEAREST_FIRST =
            Comparator.comparingDouble(Placed::exactDistanceM).thenComparing(p -> p.candidate().campaignId());

    private FeedAssembler() {
    }

    /*
     * 거른 후보 전체에서 배분과 관련성 슬롯을 채운다. 반경을 단계로 넓혀 가지 않는다(#230).
     * 10장이 안 되면 있는 만큼이고, 0장이면 cards 가 비고 radiusM 은 가장 큰 단계다.
     */
    public static Selection assemble(List<FeedCandidate> candidates, FeedContext context) {
        List<Placed> eligible = candidates.stream()
                .filter(c -> FILTERS.stream().allMatch(filter -> filter.accepts(c, context)))
                .map(c -> new Placed(c, distanceM(c, context.viewer()), SlotLabels.RELEVANCE))
                .filter(p -> p.exactDistanceM() <= p.candidate().targetRadiusM())
                .sorted(NEAREST_FIRST)
                .toList();
        List<Placed> cards = layout(eligible, context);
        double farthest = cards.stream().mapToDouble(Placed::exactDistanceM).max().orElse(Double.MAX_VALUE);
        int radius = RESPONSE_RADII_M.stream().filter(r -> farthest <= r).findFirst().orElse(RESPONSE_RADII_M.getLast());
        return new Selection(radius, cards);
    }

    /*
     * 배분 후보가 3장보다 적으면 빈 자리를 관련성으로 채우고, 전체가 10장보다 적으면 빈 자리 없이 앞으로 당긴다.
     * 정산에서 예산을 읽지 못했으면 진행률이 없어 10장 모두 관련성이다.
     */
    private static List<Placed> layout(List<Placed> pool, FeedContext context) {
        List<Placed> allocation = context.pacingAvailable()
                ? pool.stream()
                        .sorted(AllocationOrder.of(context))
                        .limit(ALLOCATION_POSITIONS.size())
                        .map(p -> p.in(SlotLabels.ALLOCATION))
                        .toList()
                : List.of();
        Set<Long> allocated = allocation.stream().map(p -> p.candidate().campaignId()).collect(Collectors.toSet());

        Map<DiscountType, Integer> maxDiscount = context.maxDiscount();
        List<Placed> relevance = pool.stream()
                .filter(p -> !allocated.contains(p.candidate().campaignId()))
                .sorted(Comparator.<Placed>comparingDouble(p -> -relevanceScore(p, context, maxDiscount))
                        .thenComparing(p -> p.candidate().campaignId()))
                .limit(FEED_SIZE - allocation.size())
                .sorted(displayOrder(context.sort(), maxDiscount))
                .toList();

        int total = allocation.size() + relevance.size();
        Iterator<Placed> allocationIt = allocation.iterator();
        Iterator<Placed> relevanceIt = relevance.iterator();
        List<Placed> cards = new ArrayList<>(total);
        for (int position = 1; position <= total; position++) {
            boolean allocationSlot = ALLOCATION_POSITIONS.contains(position);
            if (allocationSlot && allocationIt.hasNext()) {
                cards.add(allocationIt.next());
            } else if (relevanceIt.hasNext()) {
                cards.add(relevanceIt.next());
            } else {
                cards.add(allocationIt.next());
            }
        }
        return cards.stream().map(p -> withReasons(p, context, maxDiscount)).toList();
    }

    // 신규 우선 보정 전 진행률(예산을 읽지 못했으면 비움)과 관련성 점수를 배정 근거로 붙인다
    private static Placed withReasons(Placed p, FeedContext context, Map<DiscountType, Integer> maxDiscount) {
        Double progress = context.pacingAvailable()
                ? context.pacing().get(p.candidate().campaignId()).progressRate()
                : null;
        return new Placed(p.candidate(), p.exactDistanceM(), p.slotType(), progress,
                relevanceScore(p, context, maxDiscount));
    }

    // 관련성 점수는 항목마다 0~1 의 값에 가중치를 곱해 더한 값이다. CandidateRanking 의 SQL 이 같은 식으로 줄 세운다
    static double relevanceScore(Placed p, FeedContext context, Map<DiscountType, Integer> maxDiscount) {
        ScoringPool pool = new ScoringPool(READ_RADIUS_M, maxDiscount);
        return SIGNALS.stream().mapToDouble(signal -> signal.weight() * signal.score(p, context, pool)).sum();
    }

    static double discountScore(FeedCandidate c, Map<DiscountType, Integer> maxDiscount) {
        return DiscountSignal.of(c, maxDiscount);
    }

    // 관련성 슬롯에 고른 카드를 사용자의 필터 정렬로 줄 세운다(FR-067).
    private static Comparator<Placed> displayOrder(FeedSort sort, Map<DiscountType, Integer> maxDiscount) {
        if (sort == FeedSort.DISCOUNT_RATE) {
            return Comparator.<Placed>comparingDouble(p -> -discountScore(p.candidate(), maxDiscount))
                    .thenComparing(p -> p.candidate().campaignId());
        }
        return NEAREST_FIRST;
    }

    private static double distanceM(FeedCandidate candidate, Viewer viewer) {
        return GeoDistance.meters(viewer.latitude(), viewer.longitude(),
                candidate.latitude(), candidate.longitude());
    }

    // 카드를 받는 사용자의 위치와 노출 대상 판정 값이다.
    public record Viewer(double latitude, double longitude, Gender gender, AgeGroup ageGroup) {
    }

    public record Selection(int radiusM, List<Placed> cards) {
    }

    /*
     * 고른 카드 한 장이다. progressRate 와 relevanceScore 는 배정 근거라 serve_log 에 남긴다(#977).
     * progressRate 는 신규 우선 보정 전 진행률이고 예산을 읽지 못했으면 null 이다.
     */
    public record Placed(FeedCandidate candidate, double exactDistanceM, String slotType, Double progressRate,
                         double relevanceScore) {

        // 아직 근거를 붙이지 않은 후보다
        public Placed(FeedCandidate candidate, double exactDistanceM, String slotType) {
            this(candidate, exactDistanceM, slotType, null, 0);
        }

        public int distanceM() {
            return (int) Math.round(exactDistanceM);
        }

        Placed in(String slot) {
            return new Placed(candidate, exactDistanceM, slot, progressRate, relevanceScore);
        }
    }
}
