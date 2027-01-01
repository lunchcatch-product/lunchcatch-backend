package com.lunchcatch.adserving.engine.score;

import com.lunchcatch.adserving.engine.FeedAssembler.Placed;
import com.lunchcatch.adserving.engine.FeedContext;

// 가까울수록 높은 값인 1 - 거리 / 노출 반경의 최댓값이다
public final class DistanceSignal implements RelevanceSignal {

    @Override
    public double weight() {
        return 0.45;
    }

    @Override
    public double score(Placed placed, FeedContext context, ScoringPool pool) {
        return 1 - placed.exactDistanceM() / pool.radiusM();
    }
}
