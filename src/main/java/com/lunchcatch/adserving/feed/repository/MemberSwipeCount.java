package com.lunchcatch.adserving.feed.repository;

// 하루 동안 회원 하나가 한 동작(찜 또는 패스)으로 스와이프한 횟수다.
public record MemberSwipeCount(Long memberId, long count) {
}
