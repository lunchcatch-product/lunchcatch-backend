package com.lunchcatch.adserving.engine.repository;

import java.util.List;

/*
 * 피드의 후보를 관련성 점수가 높은 순으로 읽는다. 노출 반경, 제외 목록, 업종과 노출 대상은 DB 에서 거른다(#230).
 * 점수는 FeedAssembler 와 같은 식이고 거리 항목의 분모는 노출 반경의 최댓값 3000m 다.
 */
public interface CandidateRanking {

    // 점수가 높은 순으로 limit 행까지 읽는다
    List<ScoredCandidate> findTopScored(CandidateQuery query, int limit);

    // 같은 조건의 행을 모두 점수 순으로 읽는다. 상위 행으로 10장이 차지 않았을 때 한 번 부른다
    List<ScoredCandidate> findAllScored(CandidateQuery query);
}
