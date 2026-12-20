package com.lunchcatch.adserving;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verifyNoInteractions;

import com.lunchcatch.adserving.engine.service.CandidateBudgetService;
import com.lunchcatch.billing.contract.BudgetProgress;
import com.lunchcatch.billing.contract.RechargeReservedEvent;
import com.lunchcatch.global.config.ClockConfig;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;

/*
 * 정산의 충전 재예약 이벤트를 입구로 MySQL 의 ad_candidate 까지 본다(#1540).
 * 재개된 캠페인의 후보가 옛 예약액을 들고 있으면 노출 상한에 걸려 피드에 나오지 않는다. 예산 갱신을 1시간마다로 늘려 이 반영이 그 사이를 메운다.
 */
@DisplayName("충전 재예약의 후보 예산 반영 통합")
class RechargeReservedIntegrationTest extends AbstractAdservingIntegrationTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 1);

    @Autowired ApplicationEventPublisher publisher;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired CandidateBudgetService candidateBudgetService;

    @BeforeEach
    void setUp() {
        doReturn(LocalDateTime.of(2026, 10, 1, 11, 5).atZone(ClockConfig.ZONE).toInstant()).when(clock).instant();
        doReturn(ClockConfig.ZONE).when(clock).getZone();
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM ad_candidate");
    }

    private void insertCandidate(LocalDate date, long campaignId, long reservedAmount) {
        jdbcTemplate.update("""
                INSERT INTO ad_candidate (business_date, campaign_id, store_id, store_name, category_code,
                    latitude, longitude, target_radius, target_gender, target_age_groups,
                    discount_target_type, discount_type, discount_value, usable_start_time, usable_end_time,
                    issue_quantity, campaign_created_at, campaign_state, reserved_amount, unit_price, created_at, updated_at)
                VALUES (?, ?, 55, '점심식당', 'KOREAN', 37.4979, 127.0276, 1000, 'ALL', 'AGE_20S,AGE_30S',
                    'ALL', 'PERCENT', 20, '12:00', '14:00', 30, NOW(6), 'PAUSED', ?, 10, NOW(6), NOW(6))
                """, date, campaignId, reservedAmount);
    }

    private Map<String, Object> budget(LocalDate date, long campaignId) {
        return jdbcTemplate.queryForMap("SELECT reserved_amount, unit_price FROM ad_candidate WHERE business_date = ? AND campaign_id = ?",
                date, campaignId);
    }

    // 재예약은 정산의 트랜잭션 안에서 발행된다
    private void publishInTransaction(RechargeReservedEvent event) {
        transactionTemplate.executeWithoutResult(status -> publisher.publishEvent(event));
    }

    @Test
    void 재예약한_캠페인의_그날_후보만_새_예약액과_단가를_갖고_정산은_다시_읽지_않는다() {
        insertCandidate(TODAY, 101L, 3_000);
        insertCandidate(TODAY.plusDays(1), 101L, 3_000);
        insertCandidate(TODAY, 102L, 3_000);

        publishInTransaction(new RechargeReservedEvent(101L, TODAY, 10_000, 20));

        assertThat(budget(TODAY, 101L)).containsEntry("reserved_amount", 10_000L).containsEntry("unit_price", 20L);
        assertThat(budget(TODAY.plusDays(1), 101L)).containsEntry("reserved_amount", 3_000L);
        assertThat(budget(TODAY, 102L)).containsEntry("reserved_amount", 3_000L);
        verifyNoInteractions(budgetQueryService);
    }

    @Test
    void 재예약이_되돌아가면_후보의_예약액도_되돌아간다() {
        insertCandidate(TODAY, 101L, 3_000);

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            publisher.publishEvent(new RechargeReservedEvent(101L, TODAY, 10_000, 10));
            throw new IllegalStateException("재예약 실패");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(budget(TODAY, 101L)).containsEntry("reserved_amount", 3_000L);
    }

    /*
     * 정기 갱신이 정산을 읽은 뒤 재예약이 커밋되고, 그 뒤에 갱신이 읽어 둔 값을 쓰는 순서다.
     * 낡은 예약액이 덮으면 다음 갱신까지 1시간 동안 그 캠페인이 노출 상한에 걸린다.
     */
    @Test
    void 재예약보다_먼저_읽은_정기_갱신이_늦게_써도_재예약한_예약액이_남는다() {
        insertCandidate(TODAY, 101L, 3_000);
        doReturn(List.of(new BudgetProgress(101L, 3_000, 10, 0))).when(budgetQueryService).getProgress(anyCollection(), eq(TODAY));
        publishInTransaction(new RechargeReservedEvent(101L, TODAY, 10_000, 10));

        candidateBudgetService.refresh(TODAY);

        assertThat(budget(TODAY, 101L)).containsEntry("reserved_amount", 10_000L).containsEntry("unit_price", 10L);
    }

    @Test
    void 당일_광고_후보가_없어도_예외_없이_넘어간다() {
        publishInTransaction(new RechargeReservedEvent(101L, TODAY, 10_000, 10));

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ad_candidate", Long.class)).isZero();
    }
}
