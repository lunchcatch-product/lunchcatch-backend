package com.lunchcatch.billing.contract;

import java.time.LocalDate;

/*
 * 충전 재예약으로 캠페인의 그날 예약액이 늘었다. 광고 서빙이 받아 그 캠페인의 당일 광고 후보 예산을 바로 고친다(#1540).
 * 받는 쪽이 정산을 다시 읽지 않도록 늘어난 예약액과 단가를 함께 싣는다. 정산의 소진 해시는 커밋 뒤에야 새 예약액으로 바뀐다.
 */
public record RechargeReservedEvent(
        long campaignId,
        LocalDate businessDate,
        long reservedAmount,
        long unitPrice) {
}
