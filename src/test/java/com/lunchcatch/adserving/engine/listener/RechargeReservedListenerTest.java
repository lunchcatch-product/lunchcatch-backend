package com.lunchcatch.adserving.engine.listener;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.lunchcatch.adserving.engine.service.CandidateBudgetService;
import com.lunchcatch.billing.contract.RechargeReservedEvent;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

// 트랜잭션과 쿼리는 RechargeReservedIntegrationTest 가 실제 MySQL 로 본다. 여기서는 이벤트의 값을 그대로 넘기는지만 본다
class RechargeReservedListenerTest {

    private final CandidateBudgetService candidateBudgetService = mock(CandidateBudgetService.class);
    private final RechargeReservedListener listener = new RechargeReservedListener(candidateBudgetService);

    @Test
    void 재예약_이벤트의_캠페인과_영업일과_예약액과_단가를_그대로_넘긴다() {
        LocalDate businessDate = LocalDate.of(2026, 10, 1);

        listener.on(new RechargeReservedEvent(101L, businessDate, 10_000, 20));

        verify(candidateBudgetService).apply(businessDate, 101L, 10_000, 20);
    }
}
