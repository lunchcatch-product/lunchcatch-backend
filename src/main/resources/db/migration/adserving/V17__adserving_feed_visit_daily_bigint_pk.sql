/*
 * feed_visit_daily  |  PK 를 BIGINT 대리 키로 바꾸고 (영업일, 회원)은 UNIQUE 로 옮긴다 (#156)
 * 그날 두 번째 접속 위치는 이 UNIQUE 와 INSERT IGNORE 가 막는다.
 * AUTO_INCREMENT 열을 더하는 동안은 쓰기를 받을 수 없어 LOCK = SHARED 다. 표마다 파일을 나눈 까닭은 V10 에 있다.
 */
ALTER TABLE feed_visit_daily
    DROP PRIMARY KEY,
    ADD COLUMN feed_visit_daily_id BIGINT NOT NULL AUTO_INCREMENT FIRST,
    ADD PRIMARY KEY (feed_visit_daily_id),
    ADD UNIQUE KEY uk_feed_visit_daily_date_member (business_date, member_id),
    ALGORITHM = INPLACE, LOCK = SHARED;
