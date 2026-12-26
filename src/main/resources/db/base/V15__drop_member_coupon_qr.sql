/*
 * 쓰지 않게 된 회원 쿠폰의 QR 열과 QR 토큰 인덱스를 지운다 (#192).
 * 쿠폰 마이그레이션이 아니라 여기서 지운다. 도메인 마이그레이션이 시드보다 먼저 돌아서, 쿠폰에서 지우면 빈 DB 에서 QR 열에 값을 넣는 V6 이 실패한다.
 * 이미 적용된 V6 은 체크섬 때문에 고치지 않는다. 그래서 그보다 뒤인 이 파일에서 지운다.
 * 시드를 끈 환경(테스트)에는 열이 남는다. 기본값이 있거나 NULL 을 받는 열이라 쿠폰 발급을 막지 않는다.
 * 옛 실행 파일은 열이 없으면 기동하지 못하고 쿠폰도 읽지 못하므로 중단 배포로 적용한다.
 * idx_member_coupon_qr_token 은 qr_token 열 하나로 만든 인덱스라 열과 함께 지워진다.
 */

ALTER TABLE member_coupon
    DROP COLUMN qr_version,
    DROP COLUMN qr_token,
    DROP COLUMN qr_expires_at;
