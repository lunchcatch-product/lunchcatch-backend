/*
 * ad_candidate  |  PK 를 BIGINT 대리 키로 바꾸고 (영업일, 캠페인)은 UNIQUE 로 옮긴다 (#156)
 * 업무 규칙이 바뀌어 한 행의 기준이 달라져도 PK 와 엔티티의 식별자는 그대로 두고 UNIQUE 만 바꾸게 한다.
 * 적재의 ON DUPLICATE KEY UPDATE 는 UNIQUE 에도 걸려 같은 (영업일, 캠페인)에 두 행이 생기지 않는다.
 * AUTO_INCREMENT 열을 더하는 동안은 쓰기를 받을 수 없어 LOCK = SHARED 다. 표마다 파일을 나눈 까닭은 V10 에 있다.
 */
ALTER TABLE ad_candidate
    DROP PRIMARY KEY,
    ADD COLUMN ad_candidate_id BIGINT NOT NULL AUTO_INCREMENT FIRST,
    ADD PRIMARY KEY (ad_candidate_id),
    ADD UNIQUE KEY uk_ad_candidate_date_campaign (business_date, campaign_id),
    ALGORITHM = INPLACE, LOCK = SHARED;
