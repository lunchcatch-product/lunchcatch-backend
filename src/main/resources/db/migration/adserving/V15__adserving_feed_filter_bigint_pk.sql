/*
 * feed_filter  |  PK 를 BIGINT 대리 키로 바꾸고 회원은 UNIQUE 로 옮긴다 (#156)
 * 회원마다 필터 하나라는 규칙을 PK 가 아니라 UNIQUE 가 갖는다. 저장의 ON DUPLICATE KEY UPDATE 는 UNIQUE 에도 걸린다.
 * feed_filter_category 의 FK 는 이 UNIQUE(member_id)를 가리킨다. 그래서 PK 를 지우는 문장에서 UNIQUE 를 함께 더한다.
 * AUTO_INCREMENT 열을 더하는 동안은 쓰기를 받을 수 없어 LOCK = SHARED 다. 표마다 파일을 나눈 까닭은 V10 에 있다.
 */
ALTER TABLE feed_filter
    DROP PRIMARY KEY,
    ADD COLUMN feed_filter_id BIGINT NOT NULL AUTO_INCREMENT FIRST,
    ADD PRIMARY KEY (feed_filter_id),
    ADD UNIQUE KEY uk_feed_filter_member (member_id),
    ALGORITHM = INPLACE, LOCK = SHARED;
