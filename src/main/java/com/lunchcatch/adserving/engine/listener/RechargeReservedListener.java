package com.lunchcatch.adserving.engine.listener;

import com.lunchcatch.adserving.engine.service.CandidateBudgetService;
import com.lunchcatch.billing.contract.RechargeReservedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/*
 * 충전 재예약으로 늘어난 예약액을 그 캠페인의 당일 광고 후보 하나에만 바로 둔다(#1540).
 * 발행자와 같은 트랜잭션에서 받는다(아키텍처 설계 2.4). 반영이 실패하면 재예약도 되돌아가 재예약 워커가 다시 시도한다.
 */
@Component
@RequiredArgsConstructor
public class RechargeReservedListener {

    private final CandidateBudgetService candidateBudgetService;

    @EventListener
    public void on(RechargeReservedEvent event) {
        candidateBudgetService.apply(event.businessDate(), event.campaignId(), event.reservedAmount(), event.unitPrice());
    }
}
