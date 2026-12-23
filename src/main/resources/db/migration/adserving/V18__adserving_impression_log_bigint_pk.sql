/*
 * impression_log  |  PK 를 BIGINT 대리 키로 바꾸고 (serve_id, 요청 사용자)는 UNIQUE 로 옮긴다 (#156)
 * 같은 노출의 두 번째 저장은 이 UNIQUE 와 INSERT IGNORE 가 막는다.
 * 보조 인덱스는 PK 를 함께 담는다. PK 가 member_id 를 담지 않게 되어, 무효 노출 회원 집계가 인덱스만 읽고 끝나도록 idx_imp_date_reason 에 member_id 를 더한다.
 * AUTO_INCREMENT 열을 더하는 동안은 쓰기를 받을 수 없어 LOCK = SHARED 다. 표마다 파일을 나눈 까닭은 V10 에 있다.
 */
ALTER TABLE impression_log
    DROP PRIMARY KEY,
    ADD COLUMN impression_log_id BIGINT NOT NULL AUTO_INCREMENT FIRST,
    ADD PRIMARY KEY (impression_log_id),
    ADD UNIQUE KEY uk_impression_log_serve_member (serve_id, member_id),
    DROP INDEX idx_imp_date_reason,
    ADD INDEX idx_imp_date_reason (business_date, invalid_reason, member_id),
    ALGORITHM = INPLACE, LOCK = SHARED;
