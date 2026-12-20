package com.lunchcatch.adserving.feed.repository;

// 하루 동안 한 캠페인의 카드를 한 동작(찜 또는 패스)으로 스와이프한 횟수다.
public record CampaignSwipeCount(Long campaignId, long count) {
}
