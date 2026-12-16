package com.lunchcatch.analytics.batch.service.step;

import com.lunchcatch.adserving.contract.AdservingStatsQueryService;
import com.lunchcatch.analytics.batch.MemberMetrics;
import com.lunchcatch.analytics.batch.repository.MemberAnalyticsRepository;
import com.lunchcatch.analytics.batch.service.AggregationSources;
import com.lunchcatch.analytics.batch.service.AggregationStep;
import com.lunchcatch.analytics.event.repository.EventLogRepository;
import com.lunchcatch.member.contract.MemberDailyStats;
import com.lunchcatch.member.contract.MemberStatsQueryService;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/*
 * 회원 지표(A-01)의 일별 값을 모아 daily_member_analytics 의 그날 한 행으로 교체한다.
 *
 * 신규, 누적, 탈퇴, 정지는 MemberStatsQueryService 가 영업일 경계로 세어 준다. 활성 회원은 광고 서빙에서 그날 유효
 * 노출을 받은 회원과 스와이프한 회원, event_log 에서 노출과 스와이프가 아닌 이벤트를 남긴 회원을 합쳐 중복 없이 센다(#1498, #33).
 * 노출과 스와이프는 광고 서빙의 영업일로 센다. 광고 서빙의 표를 직접 읽지 않으려고 세 목록을 여기서 합친다.
 */
@Component
@Order(200)
public class MemberMetricsStep implements AggregationStep<MemberMetrics> {

    private final MemberStatsQueryService members;
    private final AggregationSources sources;
    private final AdservingStatsQueryService adserving;
    private final EventLogRepository eventLog;
    private final MemberAnalyticsRepository repository;
    private final Clock clock;

    public MemberMetricsStep(
            MemberStatsQueryService members,
            AggregationSources sources,
            AdservingStatsQueryService adserving,
            EventLogRepository eventLog,
            MemberAnalyticsRepository repository,
            Clock clock) {
        this.members = members;
        this.sources = sources;
        this.adserving = adserving;
        this.eventLog = eventLog;
        this.repository = repository;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "MemberMetricsStep";
    }

    @Override
    public MemberMetrics collect(LocalDate businessDate) {
        MemberDailyStats stats = members.dailyStats(businessDate);
        return new MemberMetrics(stats.newMemberCount(), stats.cumulativeMemberCount(),
                stats.withdrawnCount(), activeMemberCount(businessDate), stats.suspendedCount());
    }

    @Override
    public int publish(LocalDate businessDate, MemberMetrics collected) {
        repository.replace(businessDate, collected, LocalDateTime.now(clock));
        return 1;
    }

    // 받은 목록은 다른 단계와 나눠 쓰므로 고치지 않고 새 집합에 담는다
    private long activeMemberCount(LocalDate businessDate) {
        Set<Long> active = new HashSet<>(sources.validImpressionMemberIds(businessDate));
        active.addAll(adserving.swipedMemberIds(businessDate));
        active.addAll(eventLog.findMemberIdsExceptImpressionAndSwipe(businessDate));
        return active.size();
    }
}
