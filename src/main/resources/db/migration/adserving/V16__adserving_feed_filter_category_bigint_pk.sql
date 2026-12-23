/*
 * feed_filter_category  |  PK 를 BIGINT 대리 키로 바꾸고 (회원, 업종)은 UNIQUE 로 옮긴다 (#156)
 * FK 가 쓰는 member_id 로 시작하는 인덱스는 이 UNIQUE 가 맡는다.
 * AUTO_INCREMENT 열을 더하는 동안은 쓰기를 받을 수 없어 LOCK = SHARED 다. 표마다 파일을 나눈 까닭은 V10 에 있다.
 */
ALTER TABLE feed_filter_category
    DROP PRIMARY KEY,
    ADD COLUMN feed_filter_category_id BIGINT NOT NULL AUTO_INCREMENT FIRST,
    ADD PRIMARY KEY (feed_filter_category_id),
    ADD UNIQUE KEY uk_feed_filter_category_member_category (member_id, category_code),
    ALGORITHM = INPLACE, LOCK = SHARED;
