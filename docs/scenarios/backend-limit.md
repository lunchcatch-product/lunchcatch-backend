# 화면 없는 백엔드 시나리오: 속도 제한

범위: 속도 제한, 발급 한도와 대기열, 외부 호출 서킷, 멱등 키 충돌. 시나리오 17개.

[backend.md](backend.md) 를 나눈 문서 하나다. 기준 코드와 시각 기준, 엔드포인트 호출 대조, 오류 코드 대조는 [backend.md](backend.md) 에 있다. 개요와 갱신 방법은 [README](README.md)에 있다.

## 속도 제한

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-380 | 로그인, 재발급 IP 제한 이내 | 같은 IP 에서 1분 안 10회 POST | 로그인 3종, 재발급 3종 | 없음 | authRateLimit:{ip} 카운터 | 통과 | 첫 요청 후 60초 창 |
| B-381 | 로그인, 재발급 IP 제한 초과 | 같은 창에서 11번째 POST | 같은 6 경로 | 없음(본문 없음) | 카운터 > 10 | 429, 응답 본문과 오류 코드 없음, Retry-After = 키 남은 TTL 초 | 창 안 |
| B-382 | 역할 간 합산 | 같은 IP 에서 회원 재발급과 점주 로그인, 관리자 로그인 섞음 | 6 경로 | 없음 | 키가 IP 하나로 공유 | 세 역할과 재발급까지 합쳐 10회. NAT 뒤 다수 사용자도 합산 | 창 안 |
| B-383 | 창 만료 뒤 회복 | 첫 요청 60초 후 재요청 | 6 경로 | 없음 | 카운터 만료 | 다시 허용 | 첫 요청 + 60초 이후 |
| B-384 | 제한 대상 아님 | DELETE 로그아웃, POST /v1/owners, GET kakao authorize | 해당 경로 | 없음 | 없음 | 횟수 세지 않음 | 없음 |
| B-385 | IP 결정 | X-Forwarded-For 여러 항목, 위조 앞 항목 | 6 경로 | 없음 | 없음 | 마지막 항목만 사용, 형식 이상이면 접속 IP | 없음 |
| B-386 | 로그인 제한 저장소 장애 | Redis 실패 | 6 경로 | 없음 | Redis 장애 | 세지 못해 통과. TTL 조회 실패 시 Retry-After 60 | 없음 |
| B-387 | 피드 제한 이내 | 회원 1명이 60초 안 6회 | GET /v1/feed | 없음 | adserving:feedRequests:{memberId} 슬라이딩 로그 | 200, 6번째 응답의 nextFeedAvailableAt = 가장 오래된 요청 + 60초 | 최근 60초 |
| B-388 | 피드 제한 초과 | 7번째 요청 | GET /v1/feed | ADSERVING-003 | 최근 60초 6건 | 429, Retry-After = 올림(가장 오래된 요청 + 60초 - 지금), 거부 건은 세지 않음 | 최근 60초 안 |
| B-389 | 피드 제한 전 거름 | 온보딩 미완료 또는 위치 없음 | GET /v1/feed | ADSERVING-001, ADSERVING-002 | 미완료, 위치 없음 | 403, 422 로 끝나고 횟수 세지 않음 | 없음 |
| B-390 | 피드 제한 저장소 장애 | Redis 실패 | GET /v1/feed | 없음 | Redis 장애 | 통과, 우회 지표 증가 | 없음 |
| B-391 | 캠페인 활성화 제한 초과 | 점주 1명이 1분 안 4번째 활성화 | POST /v1/owner/campaigns/{id}:activate | CAMPAIGN-011 | campaignActivationRateLimit:{ownerId} > 3 | 429, Retry-After 1 고정(남은 시간 아님). 점주 상태 검사보다 먼저 세므로 실패 요청도 셈 | 첫 요청 후 60초 창 |
| B-392 | 캠페인 활성화 제한 저장소 장애 | Redis 실패 | POST /v1/owner/campaigns/{id}:activate | 없음 | Redis 장애 | 통과 | 없음 |
| B-398 | 쿠폰 일일 발급 한도 | 하루 4번째 발급 | POST /v1/coupons | COUPON-007 | 오늘 발급 3장 (COUPON_DAILY_LIMIT 3) | 409 | 영업일 단위 |
| B-399 | 쿠폰 발급 대기열 포화 | 대기열 2000 가득 또는 작업자 정지 | POST /v1/coupons | COUPON-008 | 작업자 2, 배치 500, 대기 10초 | 즉시 503, Retry-After 1 | 11:00~14:00 발급 시간 |
| B-400 | 카카오 로그아웃, 연결 해제 서킷 | 최근 300초 3회 이상 전부 실패 | DELETE /v1/auth/tokens 후속, 탈퇴와 연결 해제 | 없음 | kakaoLogout, kakaoUnlink OPEN | 로그아웃은 응답 성공 유지하고 로그만, 30초 뒤 반개방 | OPEN 후 30초 |
| B-401 | 포인트 조정 멱등 키 충돌 | 같은 requestId 로 내용이 다른 조정을 API 로 직접 다시 보냄 | POST /v1/admin/point-adjustments | BILLING-018 | 같은 키로 먼저 들어간 ADJUST 1건 | 409, 원장은 첫 요청만 남음. 화면에서는 내용이 바뀌면 새 requestId 를 만들어 나지 않는다 | - |
