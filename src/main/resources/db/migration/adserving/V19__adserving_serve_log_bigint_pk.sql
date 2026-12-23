/*
 * serve_log  |  PK 를 BIGINT 대리 키로 바꾸고 serve_id 는 UNIQUE 로 옮긴다 (#156)
 * 같은 카드의 두 번째 저장은 이 UNIQUE 와 INSERT IGNORE 가 막는다.
 * AUTO_INCREMENT 열을 더하는 동안은 쓰기를 받을 수 없어 LOCK = SHARED 다. 표마다 파일을 나눈 까닭은 V10 에 있다.
 */
ALTER TABLE serve_log
    DROP PRIMARY KEY,
    ADD COLUMN serve_log_id BIGINT NOT NULL AUTO_INCREMENT FIRST,
    ADD PRIMARY KEY (serve_log_id),
    ADD UNIQUE KEY uk_serve_log_serve (serve_id),
    ALGORITHM = INPLACE, LOCK = SHARED;
