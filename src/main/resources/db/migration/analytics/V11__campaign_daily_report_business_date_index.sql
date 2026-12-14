/*
 * campaign_daily_report  |  영업일로 그날 리포트를 찾는 인덱스 (#85)
 * 일별 집계와 수동 재계산이 확정된 그날 리포트를 읽고, 사유와 시간대와 슬롯 표에서 그날 리포트에 딸린 행을 지운다.
 * 두 인덱스는 campaign_id 와 owner_id 가 앞이라 영업일만으로는 범위를 좁히지 못하고 쌓인 기간 전체를 읽는다.
 * 하루 한 번 쓰는 표라 인덱스를 더하는 쓰기 비용은 작다.
 * 측정은 #85 에 있다.
 */
ALTER TABLE campaign_daily_report
    ADD INDEX idx_campaign_daily_report_business_date (business_date),
    ALGORITHM = INPLACE, LOCK = NONE;
