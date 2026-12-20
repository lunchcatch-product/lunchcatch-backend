/*
 * point_ledger  |  막을 중복이 없는 노출 유니크 키 삭제 (#87)
 * 노출 하나에 DEDUCT 가 한 번만 쓰이게 막던 키다. 소진의 정본을 판정으로 옮긴 뒤 앱은 원장에 DEDUCT 를 쓰지 않는다.
 * DEDUCT 가 아닌 행의 serve_id 는 chk_point_ledger_serve_id 로 항상 NULL 이고, 유니크 키는 NULL 을 막지 않는다.
 * serve_id 로 원장을 찾는 쿼리도 없어, 원장에 쓸 때마다 고치는 비용만 남는다.
 * 같은 노출을 두 번 차감하지 않는 것은 uk_deduction_result_serve 가 막는다.
 * 전환 전에 쌓인 DEDUCT 행은 그대로 남는다.
 */
ALTER TABLE point_ledger
    DROP INDEX uk_point_ledger_serve_entry,
    ALGORITHM = INPLACE, LOCK = NONE;
