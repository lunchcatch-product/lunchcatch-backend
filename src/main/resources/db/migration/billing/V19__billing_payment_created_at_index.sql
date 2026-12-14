/*
 * payment  |  생성 시각이 앞인 인덱스 (#86)
 * 관리자 결제 목록은 필터 없이 열면 생성 시각 내림차순으로 20건을 보여 준다. 이 인덱스가 없으면 그 20건을 위해 결제 전체를 읽고 정렬한다.
 * 날짜만 고른 목록과 매일 01:30 의 PG 대사(findForPgReconciliation)도 생성 시각 범위로만 읽는다.
 * 같은 시각의 순서를 정하는 payment_id 는 InnoDB 가 보조 인덱스 끝에 기본 키를 붙이므로 컬럼으로 적지 않는다.
 */
ALTER TABLE payment
    ADD INDEX idx_payment_created_at (created_at),
    ALGORITHM = INPLACE, LOCK = NONE;
