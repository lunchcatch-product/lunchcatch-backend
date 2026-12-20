/*
 * event_log  |  읽기가 쓰지 않는 보조 인덱스 둘 삭제 (#1501)
 * 행을 넣을 때마다 고치는 인덱스를 덜어 퍼널 이벤트 쓰기 비용을 줄인다.
 * event_log 를 읽는 집계 쿼리는 모두 영업일 하루를 occurred_at 범위로 읽어 idx_event_log_occurred 가 받는다.
 * idx_event_log_member_type_occurred 를 고르던 건 유형별 건수(countByType) 하나였고, 그 skip scan 이 occurred_at 범위 읽기보다 열 배 남짓 느렸다.
 * idx_event_log_campaign_occurred_type 은 점주 퍼널이 event_log 를 캠페인으로 읽던 때 V3 이 더했고, 그 조회는 #1499 로 campaign_daily_report 로 옮겨 갔다.
 * 측정은 #1501 에 있다.
 */
ALTER TABLE event_log
    DROP INDEX idx_event_log_member_type_occurred,
    DROP INDEX idx_event_log_campaign_occurred_type,
    ALGORITHM = INPLACE, LOCK = NONE;
