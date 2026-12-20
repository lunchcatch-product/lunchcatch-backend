/*
 * poster_generation 에 성공한 요청의 결과 이미지 키를 담는 result_image_key 를 더한다 (#105).
 * NULL 을 허용하고 기존 행은 NULL 로 둔다. 과거 요청은 결과 키를 남기지 않았다.
 * 길이는 poster.image_object_key 와 같은 255 다. 키로 찾는 조회가 없어 인덱스는 두지 않는다.
 * 열이 NULL 을 허용해 옛 실행 파일이 새 스키마에서 그대로 동작하므로 무중단으로 적용한다.
 */
ALTER TABLE poster_generation
    ADD COLUMN result_image_key VARCHAR(255) NULL
    COMMENT 'SUCCEEDED 일 때 결과 이미지의 객체 스토리지 키. 과거 요청은 NULL'
    AFTER error_code;
