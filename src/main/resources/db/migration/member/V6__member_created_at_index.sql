/*
 * member  |  가입 시각이 앞인 인덱스 (#86)
 * 관리자 회원 목록은 필터 없이 열면 가입 시각 내림차순으로 20건을 보여 준다. 이 인덱스가 없으면 그 20건을 위해 회원 전체를 읽고 정렬한다.
 * 가입일만 고른 목록도 가입 시각 범위로만 읽는다.
 * 같은 시각의 순서를 정하는 member_id 는 InnoDB 가 보조 인덱스 끝에 기본 키를 붙이므로 컬럼으로 적지 않는다.
 */
ALTER TABLE member
    ADD INDEX idx_member_created_at (created_at),
    ALGORITHM = INPLACE, LOCK = NONE;
