/*
 * campaign 에 쿠폰을 쓸 때 입력하는 숫자 4자리 핀 coupon_pin 을 더한다 (#189).
 * 0 으로 시작하는 핀의 앞자리가 사라지지 않게 문자열로 둔다.
 * 기본값 0000 은 이미 있는 행과 핀을 적지 않은 시드의 INSERT 를 채운다. API 로 만드는 캠페인은 핀을 항상 받는다.
 * 기본값이 있어 옛 실행 파일이 새 스키마에서 그대로 INSERT 한다.
 */
ALTER TABLE campaign
    ADD COLUMN coupon_pin VARCHAR(4) NOT NULL DEFAULT '0000' COMMENT '쿠폰을 쓸 때 입력하는 숫자 4자리' AFTER usable_end_time,
    ADD CONSTRAINT chk_campaign_coupon_pin CHECK (REGEXP_LIKE(coupon_pin, '^[0-9]{4}$'));
