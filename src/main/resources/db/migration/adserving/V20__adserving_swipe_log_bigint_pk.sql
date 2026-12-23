/*
 * swipe_log  |  PK 를 BIGINT 대리 키로 바꾸고 (serve_id, 요청 사용자)는 UNIQUE 로 옮긴다 (#156)
 * 같은 카드의 두 번째 스와이프는 이 UNIQUE 와 INSERT IGNORE 가 막는다.
 * 보조 인덱스는 PK 를 함께 담는다. PK 가 member_id 를 담지 않게 되어, 그날 스와이프한 회원 조회가 인덱스만 읽고 끝나도록 idx_swipe_date 에 member_id 를 더한다.
 * AUTO_INCREMENT 열을 더하는 동안은 쓰기를 받을 수 없어 LOCK = SHARED 다. 표마다 파일을 나눈 까닭은 V10 에 있다.
 */
ALTER TABLE swipe_log
    DROP PRIMARY KEY,
    ADD COLUMN swipe_log_id BIGINT NOT NULL AUTO_INCREMENT FIRST,
    ADD PRIMARY KEY (swipe_log_id),
    ADD UNIQUE KEY uk_swipe_log_serve_member (serve_id, member_id),
    DROP INDEX idx_swipe_date,
    ADD INDEX idx_swipe_date (business_date, member_id),
    ALGORITHM = INPLACE, LOCK = SHARED;
