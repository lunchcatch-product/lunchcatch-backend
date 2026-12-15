/*
 * impression_log  |  읽는 쿼리가 없는 보조 인덱스 하나 삭제 (#73)
 * 노출마다 쓰는 노출 로그에서 캠페인으로 시작하는 인덱스는 행을 넣을 때마다 흩어진 페이지를 고친다. 노출 로그의 집계는 모두 그날 행을 idx_imp_date_reason 으로 읽는다.
 * 문장이 하나라 전부 적용되거나 하나도 적용되지 않는다. 표마다 파일을 나눈 까닭은 V10 에 있다. 측정은 #73 에 있다.
 */
ALTER TABLE impression_log
    DROP INDEX idx_imp_campaign_date,
    ALGORITHM = INPLACE, LOCK = NONE;
