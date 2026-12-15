/*
 * ad_candidate  |  읽는 쿼리가 없는 보조 인덱스 하나 삭제 (#73)
 * 피드는 그날 후보를 서버 메모리에 두고 위치로 거르므로(#1042) idx_candidate_geo 를 타는 쿼리가 없다.
 * 문장이 하나라 전부 적용되거나 하나도 적용되지 않는다. 표마다 파일을 나눈 까닭은 V10 에 있다. 측정은 #73 에 있다.
 */
ALTER TABLE ad_candidate
    DROP INDEX idx_candidate_geo,
    ALGORITHM = INPLACE, LOCK = NONE;
