package com.lunchcatch.billing;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.billing.deduction.dto.ServeIds;
import com.lunchcatch.billing.reservation.repository.BudgetDailyPlanRepository;
import com.lunchcatch.billing.reservation.service.DailyReservationRecorder;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/*
 * 00:00 예약이 해제할 날짜를 찾는 조회를 실제 MySQL 로 확인한다(#84).
 * 해제 시각이 적힌 계획은 빼고, 해제가 실패해 며칠 남은 계획은 날짜가 오래돼도 찾아야 한다.
 */
class UnreleasedPlanDateIntegrationTest extends AbstractBillingIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2031, 5, 10);
    private static final long OWNER = 970_001L;
    private static final long CAMPAIGN = 970_101L;

    @Autowired BudgetDailyPlanRepository planRepository;
    @Autowired DailyReservationRecorder recorder;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void clean() {
        jdbc.update("delete from deduction_result where owner_id = ?", OWNER);
        jdbc.update("delete from point_ledger where owner_id = ?", OWNER);
        jdbc.update("delete from budget_daily_plan where owner_id = ?", OWNER);
        jdbc.update("delete from point_account where owner_id = ?", OWNER);
    }

    private void plan(long campaignId, LocalDate businessDate, long dailyBudget, LocalDateTime releasedAt) {
        jdbc.update("""
                insert into budget_daily_plan
                    (campaign_id, owner_id, business_date, daily_budget, unit_price, paused, released_at, created_at, updated_at)
                values (?, ?, ?, ?, 1000, false, ?, now(6), now(6))
                """, campaignId, OWNER, businessDate, dailyBudget, releasedAt);
    }

    private void billed(long campaignId, LocalDate businessDate) {
        jdbc.update("""
                insert into deduction_result
                    (serve_id, campaign_id, owner_id, business_date, billing_status, unit_price, created_at, updated_at)
                values (?, ?, ?, ?, 'BILLED', 1000, now(6), now(6))
                """, ServeIds.toBytes(UUID.randomUUID()), campaignId, OWNER, businessDate);
    }

    // 해제 시각만 다르고 나머지가 같은 두 날짜로, 조회가 해제 시각을 먼저 보는지 가른다
    @Test
    void 해제_시각이_적힌_계획의_날짜는_찾지_않는다() {
        LocalDate released = DAY.minusDays(1);
        LocalDate unreleased = DAY.minusDays(2);
        plan(CAMPAIGN, released, 5000, released.plusDays(1).atStartOfDay());
        plan(CAMPAIGN, unreleased, 5000, null);

        assertThat(planRepository.findUnreleasedBusinessDatesBefore(DAY)).containsExactly(unreleased);
    }

    @Test
    void 해제가_실패해_며칠_남은_날짜를_오래된_순서로_모두_찾고_해제하면_더_찾지_않는다() {
        LocalDate oldest = DAY.minusDays(40);
        LocalDate recent = DAY.minusDays(3);
        plan(CAMPAIGN, recent, 5000, null);
        plan(CAMPAIGN, oldest, 5000, null);
        billed(CAMPAIGN, oldest);

        assertThat(planRepository.findUnreleasedBusinessDatesBefore(DAY)).containsExactly(oldest, recent);

        recorder.releaseForOwner(OWNER, oldest, List.of(CAMPAIGN));

        assertThat(planRepository.findUnreleasedBusinessDatesBefore(DAY)).containsExactly(recent);
    }

    // 한 점주의 해제만 실패하면 그날 계획 일부만 해제 시각이 비어 남는다
    @Test
    void 같은_날짜에_해제하지_못한_계획이_하나라도_있으면_그_날짜를_찾는다() {
        LocalDate yesterday = DAY.minusDays(1);
        plan(CAMPAIGN, yesterday, 5000, DAY.atStartOfDay());
        plan(CAMPAIGN + 1, yesterday, 5000, null);

        assertThat(planRepository.findUnreleasedBusinessDatesBefore(DAY)).containsExactly(yesterday);
    }
}
