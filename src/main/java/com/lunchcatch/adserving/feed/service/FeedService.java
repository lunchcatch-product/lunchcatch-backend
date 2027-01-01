package com.lunchcatch.adserving.feed.service;

import com.lunchcatch.adserving.config.PacingProperties;
import com.lunchcatch.adserving.engine.BudgetPacing;
import com.lunchcatch.adserving.engine.CampaignPacing;
import com.lunchcatch.adserving.engine.FeedAssembler;
import com.lunchcatch.adserving.engine.FeedAssembler.Placed;
import com.lunchcatch.adserving.engine.FeedAssembler.Selection;
import com.lunchcatch.adserving.engine.FeedAssembler.Viewer;
import com.lunchcatch.adserving.engine.FeedCandidate;
import com.lunchcatch.adserving.engine.FeedContext;
import com.lunchcatch.adserving.engine.FeedSort;
import com.lunchcatch.adserving.engine.entity.DiscountType;
import com.lunchcatch.adserving.engine.repository.AdCandidateRepository;
import com.lunchcatch.adserving.engine.repository.CandidateQuery;
import com.lunchcatch.adserving.engine.repository.ScoredCandidate;
import com.lunchcatch.adserving.exclusion.repository.ExclusionRepository;
import com.lunchcatch.adserving.feed.dto.FeedCardResponse;
import com.lunchcatch.adserving.feed.dto.FeedRequest;
import com.lunchcatch.adserving.feed.dto.FeedResponse;
import com.lunchcatch.adserving.feed.entity.FeedFilter;
import com.lunchcatch.adserving.feed.exception.FeedErrorCode;
import com.lunchcatch.adserving.feed.exception.FeedException;
import com.lunchcatch.adserving.feed.exception.FeedRateLimitedException;
import com.lunchcatch.adserving.feed.repository.CategoryWishCount;
import com.lunchcatch.adserving.feed.repository.FeedFilterCategoryRepository;
import com.lunchcatch.adserving.feed.repository.FeedFilterRepository;
import com.lunchcatch.adserving.feed.repository.FeedRateLimitRepository;
import com.lunchcatch.adserving.feed.repository.FeedRateLimitRepository.Admission;
import com.lunchcatch.adserving.feed.repository.ImpressionCountRepository;
import com.lunchcatch.adserving.feed.repository.ServeFrequencyRepository;
import com.lunchcatch.adserving.feed.repository.ServeRecord;
import com.lunchcatch.adserving.feed.repository.ServeRecordRepository;
import com.lunchcatch.adserving.feed.repository.ServeFrequencyRepository.ServedHistory;
import com.lunchcatch.adserving.feed.repository.SwipeLogRepository;
import com.lunchcatch.adserving.id.UuidV7;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.member.contract.MemberInfo;
import com.lunchcatch.member.contract.MemberQueryService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class FeedService {

    // 업종 선호도를 세는 기간이다. 오늘을 넣어 30일이다(#307).
    private static final int PREFERENCE_DAYS = 30;

    // 피드 요청 하나가 DB 에서 받는 점수 상위 행 수다. 예산 거르기만 앱에 남아 이 안에서 10장이 대개 찬다(#230)
    static final int TOP_K = 100;

    // 응답으로 내려준 카드 수다. serve_log 건수와 대조해 서빙 로그 유실률을 잰다(feed-api-design.md 유실 목표).
    static final String SERVED_CARDS_METRIC = "adserving_served_cards_total";

    // 점수 상위 행으로 10장이 차지 않아 같은 조건의 행을 모두 한 번 더 받은 피드 요청 수다. TOP_K 를 고칠지 볼 때 쓴다(#230)
    static final String REFETCH_METRIC = "adserving_feed_candidate_refetch_total";

    private final MemberQueryService memberQueryService;
    private final FeedRateLimitRepository feedRateLimitRepository;
    private final AdCandidateRepository adCandidateRepository;
    private final ExclusionRepository exclusionRepository;
    private final FeedFilterCategoryRepository feedFilterCategoryRepository;
    private final FeedFilterRepository feedFilterRepository;
    private final SwipeLogRepository swipeLogRepository;
    private final ServeFrequencyRepository serveFrequencyRepository;
    private final ImpressionCountRepository impressionCountRepository;
    private final PacingProperties pacingProperties;
    private final ServeRecordRepository serveRecordRepository;
    private final ServeLogBuffer serveLogBuffer;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    // 한 번 더 받는 요청이 드물어 0 을 미리 두지 않으면 처음 받은 요청이 증가로 잡히지 않는다
    @PostConstruct
    void registerCounters() {
        meterRegistry.counter(REFETCH_METRIC);
    }

    // 요청 제한은 온보딩과 위치를 확인한 뒤에 센다. 200 으로 끝나는 요청만 횟수에 들어가야 해서 403 과 422 는 세기 전에 거른다.
    public FeedResponse getFeed(Long memberId, FeedRequest request) {
        MemberInfo member = memberQueryService.findById(memberId)
                .filter(MemberInfo::onboardingCompleted)
                .orElseThrow(() -> new FeedException(FeedErrorCode.ONBOARDING_REQUIRED));
        Viewer viewer = viewerAt(member, request);

        Instant now = clock.instant();
        Admission admission = feedRateLimitRepository.tryAdmit(memberId, now);
        if (!admission.admitted()) {
            throw new FeedRateLimitedException(secondsUntil(admission.nextAvailableAt(), now));
        }
        OffsetDateTime nextFeedAvailableAt = admission.nextAvailableAt().atZone(ClockConfig.ZONE).toOffsetDateTime();

        ZonedDateTime servedAt = now.atZone(ClockConfig.ZONE);
        LocalDate businessDate = servedAt.toLocalDate();
        FeedContext context = contextFor(memberId, viewer, businessDate);
        CandidateQuery query = new CandidateQuery(businessDate, viewer.latitude(), viewer.longitude(),
                context.campaignIdsToSkip(), context.categories(), nameOf(viewer.gender()), nameOf(viewer.ageGroup()),
                context.categoryPreference());
        List<ScoredCandidate> rows = adCandidateRepository.findTopScored(query, TOP_K);
        Selection selection = assemble(rows, context, businessDate, servedAt);
        // 상위 행이 예산 거르기에 걸려 10장이 안 되고 범위에 행이 더 있으면 나머지를 한 번에 받는다. 다음 K행을 거듭 읽지 않는다
        if (selection.cards().size() < FeedAssembler.FEED_SIZE && rows.size() == TOP_K) {
            meterRegistry.counter(REFETCH_METRIC).increment();
            rows = adCandidateRepository.findAllScored(query);
            selection = assemble(rows, context, businessDate, servedAt);
        }
        // 카드가 없는 요청도 활동이라 세션을 늘리려고 빈 목록으로도 부른다
        serveFrequencyRepository.recordServed(businessDate, memberId,
                selection.cards().stream().map(p -> p.candidate().campaignId()).toList(), now);
        if (selection.cards().isEmpty()) {
            recordVisit(businessDate, memberId, viewer, servedAt);
            return FeedResponse.noCandidate(selection.radiusM(), nextFeedAvailableAt);
        }

        Instant servedInstant = now.truncatedTo(ChronoUnit.MILLIS);
        List<Placed> placed = selection.cards();
        List<ServeRecord> records = IntStream.range(0, placed.size())
                .mapToObj(i -> new ServeRecord(UuidV7.at(now), memberId, placed.get(i).candidate().campaignId(),
                        placed.get(i).candidate().storeId(), placed.get(i).slotType(), i + 1, servedInstant))
                .toList();
        // 노출이 곧바로 올 수 있어 응답 전에 쓴다. 서빙 로그는 판정에 쓰이지 않아 응답 뒤에 대기열이 쓴다
        serveRecordRepository.saveAll(records);
        meterRegistry.counter(SERVED_CARDS_METRIC).increment(records.size());
        UUID feedId = UuidV7.at(now);
        List<ServedCard> servedCards = IntStream.range(0, placed.size())
                .mapToObj(i -> new ServedCard(records.get(i), placed.get(i).progressRate(), placed.get(i).relevanceScore()))
                .toList();
        serveLogBuffer.offer(new ServedFeed(businessDate, memberId, feedId, viewer.latitude(), viewer.longitude(),
                servedCards, FeedAssembler.ENGINE_VERSION, servedAt.toLocalDateTime()));

        OffsetDateTime servedAtOffset = servedInstant.atZone(ClockConfig.ZONE).toOffsetDateTime();
        List<FeedCardResponse> cards = IntStream.range(0, placed.size())
                .mapToObj(i -> FeedCardResponse.of(records.get(i).serveId(), servedAtOffset,
                        placed.get(i).candidate(), placed.get(i).distanceM()))
                .toList();
        return FeedResponse.serving(feedId, selection.radiusM(), nextFeedAvailableAt, cards);
    }

    // 카드가 없는 요청도 그날 첫 접속 위치는 남긴다(feed_visit_daily).
    private void recordVisit(LocalDate businessDate, Long memberId, Viewer viewer, ZonedDateTime requestedAt) {
        serveLogBuffer.offer(new ServedFeed(businessDate, memberId, null, viewer.latitude(), viewer.longitude(), List.of(),
                FeedAssembler.ENGINE_VERSION, requestedAt.toLocalDateTime()));
    }

    private Selection assemble(List<ScoredCandidate> rows, FeedContext context, LocalDate businessDate,
                               ZonedDateTime servedAt) {
        Map<DiscountType, Integer> maxDiscount = new HashMap<>();
        rows.forEach(r -> maxDiscount.put(r.candidate().discountType(), r.maxDiscountOfType()));
        List<FeedCandidate> candidates = rows.stream().map(ScoredCandidate::candidate).toList();
        return FeedAssembler.assemble(candidates,
                context.withCandidates(pacingFor(rows, businessDate, servedAt), maxDiscount));
    }

    private static String nameOf(Enum<?> value) {
        return value == null ? null : value.name();
    }

    // 후보를 읽기 전에 모으는 값이다. 진행률과 할인 최댓값은 후보를 읽은 뒤 withCandidates 로 채운다
    private FeedContext contextFor(Long memberId, Viewer viewer, LocalDate businessDate) {
        ServedHistory history = serveFrequencyRepository.findHistory(businessDate, memberId);
        FeedSort sort = feedFilterRepository.findById(memberId).map(FeedFilter::getSortType).orElse(FeedSort.DISTANCE);
        List<CategoryWishCount> wishes = swipeLogRepository.countWishesByCategory(
                memberId, businessDate.minusDays(PREFERENCE_DAYS - 1), businessDate);
        return new FeedContext(
                businessDate,
                viewer,
                exclusionRepository.findCampaignIds(businessDate, memberId),
                Set.copyOf(feedFilterCategoryRepository.findCategoryCodes(memberId)),
                sort,
                categoryPreference(wishes),
                history.dailyCounts(),
                history.sessionCampaignIds(),
                null,
                Map.of());
    }

    /*
     * 후보에 적재된 예약액과 단가, 그리고 그날 유효 노출 수로 진행률을 계산해 캠페인별로 묶는다. 요청마다 정산을 부르지 않는다(#837).
     * 소진액은 유효 노출 수 x 단가로 본다. 과금하지 않은 유효 노출(예산 초과, 그날 계획 없음)도 섞이지만 대부분 상한 근처와 자정 직후에만 생긴다.
     * 예약액을 아직 읽지 못한 후보가 있으면 null 을 돌려 예산 규칙을 건너뛴다(#307). 읽지 못한 횟수는 CandidateBudgetService 가 센다.
     */
    private Map<Long, CampaignPacing> pacingFor(List<ScoredCandidate> rows, LocalDate businessDate, ZonedDateTime servedAt) {
        if (rows.stream().anyMatch(row -> row.reservedAmount() == null)) {
            return null;
        }
        Map<Long, Long> validCounts = impressionCountRepository.findValidCounts(businessDate,
                rows.stream().map(row -> row.candidate().campaignId()).toList());
        LocalTime at = servedAt.toLocalTime();
        Map<Long, CampaignPacing> pacing = new HashMap<>();
        for (ScoredCandidate row : rows) {
            Long campaignId = row.candidate().campaignId();
            long valid = validCounts.getOrDefault(campaignId, 0L);
            long planned = BudgetPacing.plannedAmountUntil(row.reservedAmount(), pacingProperties.hourlyWeights(), at);
            pacing.put(campaignId, new CampaignPacing(BudgetPacing.progressRate(valid * row.unitPrice(), planned),
                    row.reservedAmount(), row.unitPrice(), valid));
        }
        return pacing;
    }

    // 업종 선호도는 기간 안의 찜 가운데 그 업종이 차지하는 비율이다. 찜이 없으면 비어 모든 업종이 0 이다.
    static Map<String, Double> categoryPreference(List<CategoryWishCount> counts) {
        long total = counts.stream().mapToLong(CategoryWishCount::count).sum();
        Map<String, Double> preference = new HashMap<>();
        counts.forEach(c -> preference.put(c.categoryCode(), (double) c.count() / total));
        return preference;
    }

    // 보낸 좌표가 있으면 그것을, 없으면 저장 위치를 쓴다(FR-064). 위치 동의는 보지 않는다(#236 에서 정했다).
    private static Viewer viewerAt(MemberInfo member, FeedRequest request) {
        if (request.hasLocation()) {
            return new Viewer(request.latitude(), request.longitude(), member.gender(), member.ageGroup());
        }
        if (member.latitude() == null || member.longitude() == null) {
            throw new FeedException(FeedErrorCode.LOCATION_REQUIRED);
        }
        return new Viewer(member.latitude().doubleValue(), member.longitude().doubleValue(),
                member.gender(), member.ageGroup());
    }

    // Retry-After 는 남은 시간을 초로 올림한다. 내림하면 알려 준 시각에 다시 와도 아직 창 안이다.
    private static long secondsUntil(Instant target, Instant now) {
        long millis = Duration.between(now, target).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }
}
