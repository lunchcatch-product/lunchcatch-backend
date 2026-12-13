/*
 * serve_log, impression_log, ad_candidate  |  읽는 쿼리가 없는 보조 인덱스 넷 삭제 (#73)
 * 회원이나 캠페인으로 시작하는 인덱스는 행을 넣을 때마다 흩어진 페이지를 고쳐, 피드마다 10행씩 쓰는 서빙 로그와 노출마다 쓰는 노출 로그의 쓰기 비용을 키운다.
 * 서빙 로그를 회원이나 캠페인으로 읽는 쿼리는 없다. 배정 진단 API(FR-027)가 회원으로 찾을 인덱스는 그 API 를 구현할 때 feed_id 와 함께 정한다.
 * 노출 로그의 집계는 모두 그날 행을 idx_imp_date_reason 으로 읽는다.
 * 피드는 그날 후보를 서버 메모리에 두고 위치로 거르므로(#1042) idx_candidate_geo 를 타는 쿼리가 없다.
 * 측정은 #73 에 있다.
 */
ALTER TABLE serve_log
    DROP INDEX idx_serve_member_date,
    DROP INDEX idx_serve_campaign_date,
    ALGORITHM = INPLACE, LOCK = NONE;

ALTER TABLE impression_log
    DROP INDEX idx_imp_campaign_date,
    ALGORITHM = INPLACE, LOCK = NONE;

ALTER TABLE ad_candidate
    DROP INDEX idx_candidate_geo,
    ALGORITHM = INPLACE, LOCK = NONE;
