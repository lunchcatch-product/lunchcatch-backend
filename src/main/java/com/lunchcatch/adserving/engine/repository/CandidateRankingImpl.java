package com.lunchcatch.adserving.engine.repository;

import com.lunchcatch.adserving.engine.FeedAssembler;
import com.lunchcatch.adserving.engine.FeedCandidate;
import com.lunchcatch.adserving.engine.entity.DiscountTarget;
import com.lunchcatch.adserving.engine.entity.DiscountType;
import com.lunchcatch.adserving.engine.entity.TargetGender;
import com.lunchcatch.global.geo.BoundingBox;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;

/*
 * 노출 반경의 최댓값(3000m) 상자로 읽고 캠페인마다의 노출 반경, 제외 목록, 업종, 노출 대상을 DB 에서 거른다(#230).
 * 할인 최댓값은 거른 범위 전체에서 창 함수로 구한다. 점수 상위 행만 받아도 FeedAssembler 가 DB 의 순위와 같은 점수를 매기게 하려는 것이다.
 * 거리는 GeoDistance 와 같은 하버사인 식이다. 지금 인덱스 idx_candidate_geo 가 영업일과 위도 범위를 좁힌다.
 */
@RequiredArgsConstructor
class CandidateRankingImpl implements CandidateRanking {

    // 자리 표시자는 사용자의 위도, 위도, 경도 순이다
    private static final String DISTANCE_M = """
            2 * 6371008.8 * ASIN(SQRT(LEAST(1,
                POW(SIN(RADIANS(c.latitude - ?) / 2), 2)
                + COS(RADIANS(?)) * COS(RADIANS(c.latitude)) * POW(SIN(RADIANS(c.longitude - ?) / 2), 2))))""";

    private final JdbcTemplate jdbcTemplate;

    @Override
    public List<ScoredCandidate> findTopScored(CandidateQuery query, int limit) {
        return find(query, limit);
    }

    @Override
    public List<ScoredCandidate> findAllScored(CandidateQuery query) {
        return find(query, null);
    }

    // 인자는 자리 표시자가 SQL 에 나오는 순서대로 쌓는다
    private List<ScoredCandidate> find(CandidateQuery query, Integer limit) {
        BoundingBox box = BoundingBox.around(query.latitude(), query.longitude(), FeedAssembler.READ_RADIUS_M);
        List<Object> args = new ArrayList<>(List.of(query.latitude(), query.latitude(), query.longitude(),
                Date.valueOf(query.businessDate()), box.minLatitude(), box.maxLatitude(), box.minLongitude(),
                box.maxLongitude()));
        args.add(query.gender());
        args.add(query.ageGroup());
        String categories = in(" AND c.category_code IN (%s)", query.categories(), args);
        String excluded = in(" AND c.campaign_id NOT IN (%s)", query.excludedCampaignIds(), args);
        args.add(FeedAssembler.READ_RADIUS_M);
        String preference = preferenceCase(query.categoryPreference(), args);
        if (limit != null) {
            args.add(limit);
        }
        String sql = """
                SELECT s.* FROM (
                    SELECT n.*, MAX(n.discount_value) OVER (PARTITION BY n.discount_type) AS max_discount
                    FROM (
                        SELECT c.campaign_id, c.store_id, c.store_name, c.category_code, c.latitude, c.longitude,
                            c.target_radius, c.target_gender, c.target_age_groups, c.discount_target_type,
                            c.discount_type, c.discount_value, c.usable_start_time, c.usable_end_time,
                            c.issue_quantity, c.campaign_created_at, c.new_priority_until, c.reserved_amount,
                            c.unit_price, %s AS distance_m
                        FROM ad_candidate c
                        WHERE c.business_date = ?
                          AND c.campaign_state = 'SERVABLE'
                          AND c.sold_out_at IS NULL
                          AND c.latitude BETWEEN ? AND ?
                          AND c.longitude BETWEEN ? AND ?
                          AND (c.target_gender = 'ALL' OR c.target_gender = ?)
                          AND FIND_IN_SET(?, c.target_age_groups) > 0%s%s
                    ) n
                    WHERE n.distance_m <= n.target_radius
                ) s
                ORDER BY 0.45 * (1 - s.distance_m / ?) + 0.35 * %s
                    + 0.20 * s.discount_value / CAST(s.max_discount AS DOUBLE) DESC, s.campaign_id%s
                """.formatted(DISTANCE_M, categories, excluded, preference, limit == null ? "" : " LIMIT ?");
        return jdbcTemplate.query(sql, (rs, i) -> map(rs), args.toArray());
    }

    private static String in(String clause, Set<?> values, List<Object> args) {
        if (values.isEmpty()) {
            return "";
        }
        args.addAll(values);
        return clause.formatted(String.join(", ", Collections.nCopies(values.size(), "?")));
    }

    // 요청마다 다른 업종 선호도를 CASE 로 넘긴다. 찜이 없는 업종은 0 이다
    private static String preferenceCase(Map<String, Double> preference, List<Object> args) {
        if (preference.isEmpty()) {
            return "0";
        }
        StringBuilder sql = new StringBuilder("CASE s.category_code");
        preference.forEach((category, share) -> {
            sql.append(" WHEN ? THEN ?");
            args.add(category);
            args.add(share);
        });
        return sql.append(" ELSE 0 END").toString();
    }

    private static ScoredCandidate map(ResultSet rs) throws SQLException {
        Date newPriorityUntil = rs.getDate("new_priority_until");
        FeedCandidate candidate = new FeedCandidate(
                rs.getLong("campaign_id"),
                rs.getLong("store_id"),
                rs.getString("store_name"),
                rs.getString("category_code"),
                rs.getBigDecimal("latitude").doubleValue(),
                rs.getBigDecimal("longitude").doubleValue(),
                rs.getInt("target_radius"),
                TargetGender.valueOf(rs.getString("target_gender")),
                Set.of(rs.getString("target_age_groups").split(",")),
                DiscountTarget.valueOf(rs.getString("discount_target_type")),
                DiscountType.valueOf(rs.getString("discount_type")),
                rs.getInt("discount_value"),
                rs.getTime("usable_start_time").toLocalTime(),
                rs.getTime("usable_end_time").toLocalTime(),
                rs.getInt("issue_quantity"),
                rs.getTimestamp("campaign_created_at").toLocalDateTime(),
                newPriorityUntil == null ? null : newPriorityUntil.toLocalDate());
        return new ScoredCandidate(candidate, rs.getObject("reserved_amount", Long.class),
                rs.getObject("unit_price", Long.class), rs.getInt("max_discount"));
    }
}
