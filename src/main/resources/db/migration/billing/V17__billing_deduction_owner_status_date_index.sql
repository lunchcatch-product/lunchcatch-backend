-- ----------------------------------------------------------------------------
-- deduction_result  |  점주가 앞인 판정 인덱스를 점주, 상태, 영업일 순서로 바꾸고 캠페인을 더한다 (#55)
--   점주 소진 집계가 기록 시각이 아니라 영업일로 세어, 점주의 그 기간 BILLED 판정을 캠페인과 영업일별로 묶는다
--   옛 인덱스는 created_at 과 campaign_id 가 없어 그 조회가 점주의 전체 기간 판정을 행마다 표 본문까지 읽었다
--   점주 인덱스를 쓰는 조회는 모두 BILLED 만 읽어 상태를 영업일 앞에 두면 BILLED 행만 범위로 읽는다
--   점주 잔액의 예약 중 포인트(점주, 상태)와 관리자 기간별 합계(점주, 상태, 영업일 범위)도 그대로 이 인덱스를 탄다
--   인덱스 수는 그대로라 노출마다의 쓰기에 고칠 B-tree 가 늘지 않는다
--   ALGORITHM = INPLACE, LOCK = NONE 으로 바꾸는 동안에도 노출 차감의 쓰기를 막지 않는다
-- ----------------------------------------------------------------------------

ALTER TABLE deduction_result
    DROP INDEX idx_deduction_result_owner_date,
    ADD INDEX idx_deduction_result_owner_status_date (owner_id, billing_status, business_date, campaign_id, unit_price),
    ALGORITHM = INPLACE, LOCK = NONE;
