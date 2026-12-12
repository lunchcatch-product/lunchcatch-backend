package com.lunchcatch.billing.deduction.repository;

import java.time.LocalDate;

// 서빙 영업일과 캠페인별 BILLED 판정의 단가 합과 건수다. amount 는 양수다
public record CampaignBilledRow(LocalDate businessDate, Long campaignId, Long amount, Long count) {
}
