package com.lunchcatch.adserving.engine.repository;

import com.lunchcatch.adserving.engine.FeedCandidate;

// 점수 순으로 읽은 후보 한 건과 진행률에 쓰는 예약액과 단가, 읽은 범위 전체에서 같은 할인 종류의 최댓값이다
public record ScoredCandidate(FeedCandidate candidate, Long reservedAmount, Long unitPrice, int maxDiscountOfType) {
}
