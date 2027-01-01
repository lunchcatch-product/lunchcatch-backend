package com.lunchcatch.adserving.engine.score;

import com.lunchcatch.adserving.engine.entity.DiscountType;
import java.util.Map;

// 점수를 매길 때 쓰는 거리 점수의 분모와 후보를 읽은 범위 전체의 할인 종류별 최댓값이다
public record ScoringPool(int radiusM, Map<DiscountType, Integer> maxDiscount) {
}
