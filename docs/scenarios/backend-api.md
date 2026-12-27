# 화면 없는 백엔드 시나리오: 화면 없는 API 와 웹훅

범위: 화면이 부르지 않는 API, 웹훅. 시나리오 99개.

[backend.md](backend.md) 를 나눈 문서 하나다. 기준 코드와 시각 기준, 엔드포인트 호출 대조, 오류 코드 대조는 [backend.md](backend.md) 에 있다. 개요와 갱신 방법은 [README](README.md)에 있다.

## 화면 없는 API

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-001 | 집계 실행 조회 성공 | 관리자가 영업일 지정 조회 | GET /v1/admin/aggregation-runs?businessDate= | - | ADMIN 또는 SUPER_ADMIN, 그날 DAILY_AGGREGATION 실행 행 있음 | 200, 상태/세대/시각 반환 | - |
| B-002 | 집계 실행 조회 기록 없음 | 실행된 적 없는 날짜 조회 | GET /v1/admin/aggregation-runs | - | ADMIN, 그날 행 없음 | 200, data=null | - |
| B-003 | 집계 실행 조회 날짜 누락/형식 오류 | businessDate 빠짐 또는 2026-13-01 | GET /v1/admin/aggregation-runs | COMMON-003 | ADMIN | 400 | - |
| B-004 | 수동 재계산 접수 | 어제 이전 날짜 지정 | POST /v1/admin/aggregations:recalculate | - | ADMIN, 그날 행 없음/FAILED/SUCCESS | 202, runId 반환, 감사 로그 ANALYTICS_RECALCULATE, 별도 스레드에서 집계, 행 RUNNING -> SUCCESS | 오늘 미만, 13개월 이내 |
| B-005 | 이미 FINAL 날짜 재계산 | SUCCESS 날짜 재요청 | POST /v1/admin/aggregations:recalculate | - | 그날 행 SUCCESS | 202, rerun 으로 재점유, 공개 트랜잭션이 그날 행 일괄 교체 | 오늘 미만 |
| B-006 | 재계산 원천 확정 검사 생략 | 00:00 묶음 미확정 날짜 재계산 | POST /v1/admin/aggregations:recalculate | - | 그날 원천 배치 미완료 | 202, 정기 실행과 달리 SOURCE_NOT_READY 검사 없이 집계 | 어제 |
| B-007 | 재계산 날짜 불가 | 오늘/미래/13개월 초과/본문 {} | POST /v1/admin/aggregations:recalculate | ANALYTICS-002 | ADMIN | 422 | businessDate >= 오늘 또는 < 오늘-13개월 |
| B-008 | 재계산 중복 실행 | 같은 날짜 RUNNING 중 재요청 | POST /v1/admin/aggregations:recalculate | ANALYTICS-003 | 그날 행 RUNNING | 409 | - |
| B-009 | 재계산 본문 없음 | 빈 본문 | POST /v1/admin/aggregations:recalculate | COMMON-003 | ADMIN | 400 | - |
| B-010 | 재계산 대기열 초과 | 실행 1 + 대기 4 가득 찬 상태에서 요청 | POST /v1/admin/aggregations:recalculate | COMMON-001 | 실행기 큐 가득 | 500, 잡은 행 abandon 으로 FAILED 닫음 | - |
| B-011 | 배치 이력 조회 성공 | 기간 지정 조회 | GET /v1/admin/batch-executions?from&to | - | ADMIN, 실행 기록 있음 | 200, 영업일 내림차순, FAILED 이면서 BUNDLE/STANDALONE 이면 retryable=true, 단계 행은 false | 기간 31일 이내 |
| B-012 | 배치 이력 필터 | jobName, status=FAILED, pageSize, pageToken | GET /v1/admin/batch-executions | - | ADMIN | 200, 조건 일치 행만, 다음 토큰 | - |
| B-013 | 배치 이력 기간 위반 | from/to 누락, to<from, 31일 초과 | GET /v1/admin/batch-executions | OPS-004 | ADMIN | 400 | to > from+30일 |
| B-014 | 배치 이력 형식 오류 | 날짜 형식, status 값, pageSize 0/101, 풀 수 없는 pageToken | GET /v1/admin/batch-executions | COMMON-002 | ADMIN | 400 | - |
| B-015 | 수동 재실행 접수 | FAILED 묶음 재실행 | POST /v1/admin/batch-executions/DAILY_0000/{date}:retry | - | ADMIN, DAILY_0000 행 FAILED | 202, 행 RUNNING, attemptNo 증가, 감사 로그 BATCH_EXECUTION_RETRY, 별도 스레드 resume | - |
| B-016 | 묶음 밖 작업 재실행 | FAILED STANDALONE 재실행 | POST /v1/admin/batch-executions/COUPON_OPEN/{date}:retry | - | ADMIN, 등록된 묶음 밖 작업 행 FAILED | 202, 해당 작업 resume | - |
| B-017 | 단계/미등록 이름 재실행 | BILLING_RESERVE 같은 단계명 또는 모르는 이름 | POST .../{jobName}/{date}:retry | OPS-001 | ADMIN | 422 | - |
| B-018 | 재실행 기록 없음 | 행 없는 날짜 | POST .../{jobName}/{date}:retry | OPS-002 | ADMIN, 등록 작업, 그날 행 없음 | 404 | - |
| B-019 | 재실행 FAILED 아님 | RUNNING/SUCCESS 행 | POST .../{jobName}/{date}:retry | OPS-003 | 행 RUNNING 또는 SUCCESS | 409 | - |
| B-020 | 재실행 동시 요청 | 같은 FAILED 행에 두 요청 동시 | POST .../{jobName}/{date}:retry | OPS-003 | 행 FAILED | 하나 202, 다른 하나 조건부 UPDATE 실패로 409 | - |
| B-021 | 재실행 날짜 형식 오류 | businessDate=20261021 | POST .../{jobName}/{date}:retry | COMMON-003 | ADMIN | 400 | - |
| B-022 | 재실행 시작 실패 | 대기열 가득 또는 감사 로그 실패 | POST .../{jobName}/{date}:retry | COMMON-001 | 실행기 큐 가득 | 500, 되돌린 행 다시 FAILED | - |
| B-023 | 이벤트 수집 성공 | poster_open/map_view/wishlist_view 묶음 전송 | POST /v1/events | - | MEMBER, 이벤트 1~50건, UUID eventId | 202, accepted/duplicated 수 반환 | - |
| B-024 | 이벤트 중복 전송 | 같은 eventId 재전송 | POST /v1/events | - | 이미 저장된 eventId | 202, duplicated 증가, 새 행 없음 | - |
| B-025 | 이벤트 빈 배열 | events=[] | POST /v1/events | - | MEMBER | 202, accepted=0 | - |
| B-026 | 허용 안 된 이벤트 유형 | impression, wish, issue 등 서버 유형 전송 | POST /v1/events | ANALYTICS-004 | MEMBER | 400, 묶음 전체 거절 | - |
| B-027 | 이벤트 요청 형식 오류 | events 누락, 51건, eventId 비UUID, 필수값 null | POST /v1/events | ANALYTICS-005 | MEMBER | 400 | - |
| B-028 | 이벤트 본문 해석 불가 | JSON 아님, occurredAt 형식 오류, 본문 없음 | POST /v1/events | COMMON-003 | MEMBER | 400 | - |
| B-029 | 회원 사용 통계 조회 | 마이페이지 통계 | GET /v1/members/me/usage-stats | - | MEMBER, daily_member_usage 행 | 200, 전날까지 확정 합계, 행 없으면 0 | 오늘 사용분은 다음 날 01:00 집계 뒤 반영 |
| B-030 | 당일 발급 한도 조회 | 발급 한도 확인 | GET /v1/coupons/issuance-limit | - | MEMBER, 오늘 발급 N건 | 200, businessDate, issuedCount, dailyLimit, reached=(N>=한도) | KST 날짜 기준 |
| B-031 | 점주 등록 진행 조회 | 진행 단계 조회 | GET /v1/owner/onboarding | - | OWNER, 상태 ONBOARDING 또는 ACTIVE | 200, 단계별 완료, 다음 단계, canFinalize, 진행 행 없으면 version=0 | - |
| B-032 | 점주 등록 진행 상태 불가 | SUSPENDED/WITHDRAWN 점주 | GET /v1/owner/onboarding | OWNER-002 | OWNER 상태 SUSPENDED 또는 WITHDRAWN | 403 | - |
| B-033 | 점주 등록 진행 점주 없음 | 토큰 유효하나 점주 행 없음 | GET /v1/owner/onboarding | AUTH-005 | 삭제된 점주 | 401 | - |
| B-034 | 캠페인 퍼널 조회 | 기간 지정 조회 | GET /v1/owner/campaigns/{id}/analytics/funnel?from&to | - | OWNER, 본인 캠페인, 상태 무관(ONBOARDING/SUSPENDED도 통과) | 200, 노출/찜/패스/발급/사용 수, 분모 0이면 비율 null | 양끝 포함 31일 이내 |
| B-035 | 퍼널 기간 오류 | to<from, 32일 이상 | GET .../analytics/funnel | ANALYTICS-001 | OWNER | 400 | - |
| B-036 | 퍼널 남의/없는 캠페인 | 다른 점주 또는 존재하지 않는 캠페인 | GET .../analytics/funnel | AUTH-006 | OWNER | 403, CAMPAIGN-012 아님 | - |
| B-037 | 퍼널 파라미터 오류 | campaignId 0 또는 from 누락 | GET .../analytics/funnel | COMMON-002, COMMON-003 | OWNER | 400 | - |
| B-038 | 점주 리포트 조회 | 기간 지정 | GET /v1/owner/report?from&to | - | OWNER, 상태 검사 없음 | 200, 일별 캠페인 성과, totalSpentAmount(음수 정정 포함), 없으면 빈 목록 0 | 양끝 포함 30일 이내 |
| B-039 | 점주 리포트 기간 오류 | to<from 또는 31일 이상 | GET /v1/owner/report | ANALYTICS-001 | OWNER | 400 | - |
| B-040 | 점주 리포트 파라미터 누락 | from 누락/형식 오류 | GET /v1/owner/report | COMMON-003 | OWNER | 400 | - |
| B-041 | 캠페인 쿠폰 요약 | 기간 지정 | GET /v1/owner/campaigns/{id}/coupons/summary?from&to | - | OWNER ACTIVE, 본인 캠페인 | 200, 총수량/발급/사용/잔여 | 양끝 포함 31일 이내 |
| B-042 | 쿠폰 요약 기간 오류 | to<from, 32일 이상, campaignId<=0 | GET .../coupons/summary | COMMON-002 | OWNER | 400 (IllegalArgumentException) | - |
| B-043 | 쿠폰 요약 비ACTIVE 점주 | ONBOARDING/SUSPENDED | GET .../coupons/summary | AUTH-006 | OWNER 상태 ACTIVE 아님 | 403 | - |
| B-044 | 쿠폰 요약 남의 캠페인 | 다른 점주/없는 캠페인 | GET .../coupons/summary | COUPON-011 | OWNER ACTIVE | 403 | - |
| B-045 | 핀 사용 확정 | 회원 쿠폰에 캠페인 핀 입력 | POST /v1/coupons/{memberCouponId}:redeem | - | MEMBER ACTIVE, 본인 쿠폰 ISSUED, 캠페인 핀 | 200, 쿠폰 USED, 사용 이력 저장, CouponRedeemedEvent -> redeem 이벤트 | 사용 가능 시간 안 |
| B-046 | 핀 틀림 | 캠페인 핀과 다른 핀 | POST /v1/coupons/{memberCouponId}:redeem | COUPON-014 | 쿠폰 ISSUED | 422, 쿠폰과 사용 이력 그대로, 맞는 핀으로 다시 사용 가능 | - |
| B-047 | 핀 입력 횟수 초과 | 같은 회원이 6번째 요청 | POST /v1/coupons/{memberCouponId}:redeem | COUPON-015 | 5분 안에 5번 요청함(성공도 셈) | 429, Retry-After 에 남은 초 | 5분에 5번 |
| B-048 | 핀 횟수 제한 장애 | Redis 정지 상태에서 사용 | POST /v1/coupons/{memberCouponId}:redeem | - | Redis 연결 실패 | 횟수를 세지 않고 통과, coupon_pin_rate_limit_total{result="bypassed"} 증가 | - |
| B-049 | 남의 쿠폰 사용 | 다른 회원의 쿠폰 ID | POST /v1/coupons/{memberCouponId}:redeem | COUPON-011 | 본인 쿠폰 아님 또는 없는 ID | 403 | - |
| B-050 | 사용한 쿠폰 재요청 | 사용 확정 뒤 같은 핀 재전송 | POST /v1/coupons/{memberCouponId}:redeem | COUPON-012 | 쿠폰 USED | 409, 멱등 재응답 아님 | - |
| B-051 | 사용한 쿠폰에 틀린 핀 | USED 쿠폰에 다른 핀 | POST /v1/coupons/{memberCouponId}:redeem | COUPON-012 | 쿠폰 USED | 409, 핀 오류로 바뀌지 않음 | - |
| B-052 | 핀 사용 회원 비활성 | 정지/탈퇴 회원 쿠폰 | POST /v1/coupons/{memberCouponId}:redeem | COUPON-003 | 회원 상태 ACTIVE 아님 또는 회원 없음 | 403 | - |
| B-053 | 중단되거나 끝난 캠페인의 쿠폰 | 캠페인 중단/종료 뒤 사용 | POST /v1/coupons/{memberCouponId}:redeem | - | 회차 PAUSED 또는 ENDED, 쿠폰 ISSUED | 200 | 사용 가능 시간 안 |
| B-054 | 사용 불가 쿠폰 | EXPIRED/REMOVED 쿠폰 또는 시간 밖 | POST /v1/coupons/{memberCouponId}:redeem | COUPON-002 | 쿠폰 ISSUED 아님 또는 사용 시간 밖 | 409 | now < usableStartAt 또는 >= usableEndAt |
| B-055 | 쿠폰 데이터 손상 | 쿠폰 이벤트 없음, 캠페인 없음 | POST /v1/coupons/{memberCouponId}:redeem | COMMON-001 | 스냅샷이나 캠페인 누락 | 500, ERROR 로그, 쿠폰은 사용 전 그대로 | - |
| B-056 | 핀 사용 요청 검증 실패 | couponPin 누락, 3자리, 5자리, 숫자 아님, 본문 JSON 오류 | POST /v1/coupons/{memberCouponId}:redeem | COMMON-002, COMMON-003 | MEMBER | 400, 횟수를 세지 않음 | - |
| B-057 | 동시 사용 경합 | 같은 쿠폰 두 기기 동시 사용 | POST /v1/coupons/{memberCouponId}:redeem | COUPON-012 | 쿠폰 ISSUED | 행 잠금 직렬화, 하나 200, 다른 하나 409 | - |
| B-058 | 매장 사용 이력 조회 | 기간 지정 커서 조회 | GET /v1/owner/stores/{storeId}/coupon-usages?from&to | - | OWNER ACTIVE, 매장 관리 권한 | 200, 사용 시각 내림차순, 다음 토큰 | 기간 길이 제한 없음 |
| B-059 | 사용 이력 비ACTIVE/남의 매장 | 상태 비ACTIVE 또는 권한 없음 | GET .../coupon-usages | AUTH-006 | OWNER | 403 | - |
| B-060 | 사용 이력 입력 오류 | to<from, 다른 조건의 pageToken, 깨진 토큰, pageSize 0/101 | GET .../coupon-usages | COMMON-002 | OWNER ACTIVE | 400 | - |
| B-061 | 사용 이력 파라미터 누락 | from 누락 | GET .../coupon-usages | COMMON-003 | OWNER | 400 | - |
| B-062 | 매장 일별 사용 수 | 기간 지정 | GET /v1/owner/stores/{storeId}/coupon-usages/daily?from&to | - | OWNER ACTIVE, 매장 관리 권한 | 200, 사용 없는 날 0으로 채움, 합계 | 양끝 포함 31일 이내 |
| B-063 | 일별 사용 기간 오류 | to<from, 32일 이상, storeId<=0 | GET .../coupon-usages/daily | COMMON-002 | OWNER | 400 | - |
| B-064 | 일별 사용 비ACTIVE 점주 | 상태 비ACTIVE | GET .../coupon-usages/daily | AUTH-006 | OWNER | 403 | - |
| B-065 | 일별 사용 남의 매장 | 권한 없는 storeId | GET .../coupon-usages/daily | COUPON-011 | OWNER ACTIVE | 403 | - |
| B-066 | 환불 미리보기 가능 | 잔액 확인 | GET /v1/owner/refund-requests/preview | - | OWNER ACTIVE, 잔액>0, 집행 중 캠페인 없음, 대기 요청 없음 | 200, refundable=잔액, allowed=true | - |
| B-067 | 환불 미리보기 막힘 | 잔액 0/집행 중 캠페인/대기 요청 | GET /v1/owner/refund-requests/preview | - | 각 차단 조건 | 200, allowed=false, blockedReason=NO_BALANCE/ACTIVE_CAMPAIGN/PENDING_REQUEST | - |
| B-068 | 환불 요청 성공 | 전액 환불 요청 | POST /v1/owner/refund-requests | - | OWNER ACTIVE, 계정 행 있음, 잔액>0, DRAFT/ENDED 외 캠페인 없음, REQUESTED 없음 | 201, REQUESTED 행 생성(전액), 원장 변화 없음 | - |
| B-069 | 환불 계정 없음/잔액 0 | 충전 이력 없음 또는 잔액 0 이하 | POST /v1/owner/refund-requests | BILLING-012 | 계정 행 없음 또는 잔액<=0 | 422 | - |
| B-070 | 환불 집행 중 캠페인 | SCHEDULED/ACTIVE/PAUSED 캠페인 있음 | POST /v1/owner/refund-requests | BILLING-010 | 캠페인 상태 DRAFT/ENDED 외 | 409 | - |
| B-071 | 환불 대기 요청 있음 | 처리 전 재요청 또는 동시 요청 | POST /v1/owner/refund-requests | BILLING-011 | REQUESTED 행 존재 또는 UNIQUE 위반 | 409 | - |
| B-072 | 환불 잠금 대기 초과 | 00:00 예약과 계정 행 잠금 경합 | POST /v1/owner/refund-requests | BILLING-006 | 계정 행 잠금 중 | 503 | 00:00 묶음 실행 중 |
| B-073 | 환불 사유 초과 | reason 256자 | POST /v1/owner/refund-requests | COMMON-002 | OWNER ACTIVE | 400 | - |
| B-074 | 내 환불 요청 목록 | 커서 조회 | GET /v1/owner/refund-requests | - | OWNER ACTIVE | 200, 요청 시각 내림차순, 깨진 토큰은 첫 페이지, pageSize 1~100으로 보정 | - |
| B-075 | 환불 경로 비ACTIVE 점주 | ONBOARDING/SUSPENDED 점주가 미리보기/요청/목록 | /v1/owner/refund-requests/** | BILLING-023 | OWNER 상태 ACTIVE 아님 (인터셉터, 캐시 우회) | 403 | - |
| B-076 | 내 결제 내역 | 커서 조회 | GET /v1/owner/payments | - | OWNER ACTIVE | 200, pgTid 있는 결제만 최신순, 결제창 이탈 주문 제외, 깨진 토큰은 첫 페이지 | - |
| B-077 | 결제 내역 비ACTIVE 점주 | ONBOARDING/SUSPENDED | GET /v1/owner/payments | BILLING-023 | OWNER 상태 ACTIVE 아님 | 403 | - |
| B-078 | 결제/환불 목록 pageSize 형식 오류 | pageSize=abc | GET /v1/owner/payments, /v1/owner/refund-requests | COMMON-003 | OWNER ACTIVE | 400 | - |

## 웹훅

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-079 | 결제 웹훅 승인 반영 | PG 상태 변경 통보 -> 재조회 APPROVED | POST /webhook/payments | - | 인증 없음, 결제 UNKNOWN 또는 REQUESTED(pgTid 있음), 주문/금액 일치 | 200, APPROVED, 계정 행 생성, CHARGE 원장, 재조회 아웃박스 닫음, 재예약 대기 행 PENDING -> 재예약 워커가 NO_POINTS 캠페인 재예약 | 재예약은 그날 계획 행 있는 캠페인만 |
| B-080 | 결제 웹훅 결제창 전 주문 승인 | REQUESTED, pgTid 없음 -> APPROVED | POST /webhook/payments | - | 결제 REQUESTED, pgTid null | 200, 본문 paymentKey 를 pgTid 로 적고 승인 | - |
| B-081 | 결제 웹훅 pgTid 충돌 | 다른 결제가 같은 키 사용 또는 다른 키가 이미 적힘 | POST /webhook/payments | - | uk_payment_pg_tid 위반 또는 기존 pgTid 다름 | 200, 무시(ignored) | - |
| B-082 | 결제 웹훅 실패 반영 | 재조회 FAILED | POST /webhook/payments | - | 결제 UNKNOWN 또는 pgTid 있는 REQUESTED | 200, FAILED, 사유 기록, 아웃박스 닫음, 충전 없음 | - |
| B-083 | 결제 웹훅 실패지만 pgTid 없음 | 재조회 FAILED, 승인 시도 전 | POST /webhook/payments | - | REQUESTED, pgTid null | 200, 상태 유지 | - |
| B-084 | 결제 웹훅 만료/취소 | 재조회 EXPIRED 또는 CANCELED | POST /webhook/payments | - | 미확정 결제 | 200, CANCELLED, 충전 없음 | - |
| B-085 | 결제 웹훅 대기/없음 | 재조회 PENDING | POST /webhook/payments | - | 미확정 결제 | 200, 변화 없음 | - |
| B-086 | 결제 웹훅 본문 위조/불일치 | 재조회 NOT_FOUND 또는 orderId/금액 다름 | POST /webhook/payments | - | 본문 상태는 믿지 않고 PG 재조회 결과만 따른다 | 200, 무시, 상태 그대로 | - |
| B-087 | 결제 웹훅 형식 불량 | eventType != PAYMENT_STATUS_CHANGED, paymentKey/orderId 빈값, JSON 해석 불가 | POST /webhook/payments | - | - | 200, 무시 (400 아님) | - |
| B-088 | 결제 웹훅 모르는 주문 | orderId 없는 주문 | POST /webhook/payments | - | 결제 행 없음 | 200, 무시 | - |
| B-089 | 결제 웹훅 중복 전달 | 이미 확정된 결제 재통보 | POST /webhook/payments | - | 결제 APPROVED/FAILED/CANCELLED | 200, PG 재조회 없이 무시, 이중 충전 없음 | - |
| B-090 | 결제 웹훅 연속 통보 제한 | 같은 orderId 10초 안 두 번째 | POST /webhook/payments | - | 미확정 결제, 서버 메모리 가드 | 429 (본문 없음), PG 재전송 유도 | 첫 통보 후 10초 이내, 서버별 |
| B-091 | 결제 웹훅 PG 조회 실패 | PG 오류 또는 서킷 열림 | POST /webhook/payments | COMMON-001 | 미확정 결제 | 500, PG 재전송 유도, 가드 창은 이미 시작됨 | - |
| B-092 | 카카오 해제 통보 탈퇴 | 카카오 연결 해제 통보 | GET 또는 POST /webhook/kakao/unlink?app_id&user_id | - | Authorization=KakaoAK 관리자키, app_id 일치, 최초 가입 회원(탈퇴 이력 없음) | 200, 회원 WITHDRAWN, 탈퇴 이력 저장, 프로필 삭제, providerUserId 비움, 토큰 폐기 | - |
| B-093 | 카카오 해제 정지 회원 | SUSPENDED 회원 통보 | /webhook/kakao/unlink | - | 회원 SUSPENDED, 이력 없음 | 200, 탈퇴 처리 | - |
| B-094 | 카카오 해제 재가입 계정 | 탈퇴 이력 있는 providerUserId | /webhook/kakao/unlink | - | 같은 카카오 번호 탈퇴 이력 존재 | 200, 계정 유지, ambiguous 지표, ERROR 로그 | - |
| B-095 | 카카오 해제 모르는 회원 | 없는 user_id 또는 이미 탈퇴(번호 비워짐) | /webhook/kakao/unlink | - | 매칭 회원 없음 | 200, 변화 없음 | - |
| B-096 | 카카오 해제 인증 실패 | 관리자키 불일치, app_id 다름, 설정값 빈값 | /webhook/kakao/unlink | - | - | 200, AUTH_MISMATCH 로그, 처리 안 함 | - |
| B-097 | 카카오 해제 user_id 누락 | user_id 없음 | /webhook/kakao/unlink | - | 인증 통과 | 200, USER_ID_MISSING 로그 | - |
| B-098 | 카카오 해제 처리 중 예외 | 토큰 폐기 저장소 장애 등 | /webhook/kakao/unlink | - | 인증 통과, 회원 있음 | 200, 트랜잭션 롤백으로 회원 유지, ERROR 로그만, 카카오 재전송 없음 | - |
| B-099 | 카카오 해제 중복 통보 | 같은 통보 재수신 | /webhook/kakao/unlink | - | 첫 통보로 이미 탈퇴 | 200, providerUserId 비워져 매칭 없음, 변화 없음 | - |
