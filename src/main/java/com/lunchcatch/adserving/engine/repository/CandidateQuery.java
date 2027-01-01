package com.lunchcatch.adserving.engine.repository;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;

/*
 * 피드 요청 하나가 그날 후보에서 점수가 높은 행을 읽을 때 넘기는 조건이다.
 * excludedCampaignIds 는 그날 찜하거나 패스한 캠페인, 하루 2회를 채운 캠페인, 이번 세션에 내려준 캠페인을 합친 것이다(#230).
 * gender 와 ageGroup 은 사용자의 값의 이름이고 null 이면 그 조건에 맞는 캠페인은 전체 성별뿐이거나 없다.
 */
public record CandidateQuery(
        LocalDate businessDate,
        double latitude,
        double longitude,
        Set<Long> excludedCampaignIds,
        Set<String> categories,
        String gender,
        String ageGroup,
        Map<String, Double> categoryPreference
) {
}
