package com.lunchcatch.adserving.engine.service;

import com.lunchcatch.adserving.engine.repository.CandidateChangeNotifier;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunchcatch.adserving.engine.repository.AdCandidateRepository;
import com.lunchcatch.adserving.engine.repository.CandidateBudget;
import com.lunchcatch.billing.contract.BudgetProgress;
import com.lunchcatch.billing.contract.BudgetQueryService;
import com.lunchcatch.global.config.ClockConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("후보 예산 갱신")
class CandidateBudgetServiceTest {

    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 10, 1);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 1, 11, 10);

    private final AdCandidateRepository adCandidateRepository = mock(AdCandidateRepository.class);
    private final BudgetQueryService budgetQueryService = mock(BudgetQueryService.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final CandidateChangeNotifier notifier = org.mockito.Mockito.mock(CandidateChangeNotifier.class);
    private final CandidateBudgetService service = new CandidateBudgetService(adCandidateRepository, notifier, budgetQueryService,
            meterRegistry, Clock.fixed(NOW.atZone(ClockConfig.ZONE).toInstant(), ClockConfig.ZONE));

    @Test
    void 당일_광고_후보마다_정산의_예약액과_단가를_덮고_계획이_없으면_0으로_둔다() {
        when(adCandidateRepository.findCampaignIdsByBusinessDate(BUSINESS_DATE)).thenReturn(List.of(1L, 2L));
        when(budgetQueryService.getProgress(List.of(1L, 2L), BUSINESS_DATE))
                .thenReturn(List.of(new BudgetProgress(1L, 24_000, 10, 500)));
        when(adCandidateRepository.updateBudgets(eq(BUSINESS_DATE), any(), eq(NOW))).thenReturn(2);

        int updated = service.refresh(BUSINESS_DATE);

        assertThat(updated).isEqualTo(2);
        verify(adCandidateRepository).updateBudgets(BUSINESS_DATE,
                List.of(new CandidateBudget(1L, 24_000, 10), new CandidateBudget(2L, 0, 0)), NOW);
        // 서버마다 메모리의 당일 광고 후보를 다시 읽게 한다(#1042)
        verify(notifier).reloaded(BUSINESS_DATE);
    }

    // 10분마다 서버 전부가 후보 전체를 다시 읽지 않게 한다(#1547)
    @Test
    void 바뀐_행이_없으면_서버들에게_후보를_다시_읽게_하지_않는다() {
        when(adCandidateRepository.findCampaignIdsByBusinessDate(BUSINESS_DATE)).thenReturn(List.of(1L));
        when(budgetQueryService.getProgress(List.of(1L), BUSINESS_DATE))
                .thenReturn(List.of(new BudgetProgress(1L, 24_000, 10, 500)));
        when(adCandidateRepository.updateBudgets(eq(BUSINESS_DATE), any(), eq(NOW))).thenReturn(0);

        service.refresh(BUSINESS_DATE);

        verify(notifier, never()).reloaded(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 후보가_정산이_한_번에_받는_수보다_많아도_모든_후보의_예산을_덮는다() {
        long last = BudgetQueryService.MAX_CAMPAIGN_IDS + 1L;
        List<Long> many = LongStream.rangeClosed(1, last).boxed().toList();
        when(adCandidateRepository.findCampaignIdsByBusinessDate(BUSINESS_DATE)).thenReturn(many);
        // 정산은 한 번에 MAX_CAMPAIGN_IDS 개를 넘게 받으면 거부한다
        when(budgetQueryService.getProgress(any(), eq(BUSINESS_DATE))).thenAnswer(invocation -> {
            Collection<Long> ids = invocation.getArgument(0);
            if (ids.size() > BudgetQueryService.MAX_CAMPAIGN_IDS) {
                throw new IllegalArgumentException("too many");
            }
            return ids.stream().map(id -> new BudgetProgress(id, 24_000, 10, 0)).toList();
        });

        service.refresh(BUSINESS_DATE);

        ArgumentCaptor<List<CandidateBudget>> budgets = ArgumentCaptor.forClass(List.class);
        verify(adCandidateRepository).updateBudgets(eq(BUSINESS_DATE), budgets.capture(), eq(NOW));
        assertThat(budgets.getValue()).hasSize(many.size())
                .last().isEqualTo(new CandidateBudget(last, 24_000, 10));
    }

    // 충전 재예약은 그 캠페인 하나만 고치고 서버들에게도 그 후보만 다시 읽게 한다(#1540)
    @Test
    void 재예약으로_늘어난_예약액은_그_후보_하나만_덮고_그_후보만_알린다() {
        service.apply(BUSINESS_DATE, 7L, 30_000, 10);

        verify(adCandidateRepository).updateBudgets(BUSINESS_DATE, List.of(new CandidateBudget(7L, 30_000, 10)), NOW);
        verify(notifier).changed(BUSINESS_DATE, 7L);
        verify(notifier, never()).reloaded(any());
        verify(budgetQueryService, never()).getProgress(any(), any());
    }

    @Test
    void 당일_광고_후보가_없으면_아무것도_덮지_않는다() {
        when(adCandidateRepository.findCampaignIdsByBusinessDate(BUSINESS_DATE)).thenReturn(List.of());

        assertThat(service.refresh(BUSINESS_DATE)).isZero();
        verify(adCandidateRepository, never()).updateBudgets(any(), any(), any());
    }

    @Test
    void 정산을_읽지_못하면_값을_바꾸지_않고_센다() {
        when(adCandidateRepository.findCampaignIdsByBusinessDate(BUSINESS_DATE)).thenReturn(List.of(1L));
        when(budgetQueryService.getProgress(any(), any())).thenThrow(new IllegalStateException("카운터 장애"));

        assertThat(service.refresh(BUSINESS_DATE)).isZero();
        verify(adCandidateRepository, never()).updateBudgets(any(), any(), any());
        assertThat(meterRegistry.counter(CandidateBudgetService.BUDGET_UNAVAILABLE_METRIC).count()).isEqualTo(1);
    }
}
