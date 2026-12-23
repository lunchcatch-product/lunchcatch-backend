/*
 * serve_log  |  읽는 쿼리가 없는 보조 인덱스 둘 삭제 (#73)
 * 회원이나 캠페인으로 시작하는 인덱스는 행을 넣을 때마다 흩어진 페이지를 고쳐, 피드마다 10행씩 쓰는 서빙 로그의 쓰기 비용을 키운다.
 * 서빙 로그를 회원이나 캠페인으로 읽는 쿼리는 없다. 배정 진단 API(FR-027)가 회원으로 찾을 인덱스는 그 API 를 구현할 때 feed_id 와 함께 정한다.
 * 표마다 파일을 나눈 것은 MySQL 의 DDL 이 문장마다 바로 커밋되기 때문이다. 한 파일에 문장이 여럿이면 중간에 실패했을 때 앞 문장만 적용된 채 남아 다시 돌릴 수 없다.
 * 이 파일의 문장은 하나라 전부 적용되거나 하나도 적용되지 않는다. 측정은 #73 에 있다.
 */
ALTER TABLE serve_log
    DROP INDEX idx_serve_member_date,
    DROP INDEX idx_serve_campaign_date,
    ALGORITHM = INPLACE, LOCK = NONE;
