# 화면 없는 백엔드 시나리오: 인증, 토큰, 역할

범위: 인증, 토큰, 역할. 시나리오 85개.

[backend.md](backend.md) 를 나눈 문서 하나다. 기준 코드와 시각 기준, 엔드포인트 호출 대조, 오류 코드 대조는 [backend.md](backend.md) 에 있다. 개요와 갱신 방법은 [README](README.md)에 있다.

## 인증/토큰/역할

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-295 | 쿠키 없이 보호 API 호출 | accessToken 쿠키 없음 | 인증이 필요한 모든 API (예: GET /v1/members/me) | AUTH-005 | 없음 | 401, 봉투에 AUTH-005, 핸들러 미실행 | 없음 |
| B-296 | Authorization 헤더로만 토큰 전송 | Bearer 헤더, 쿠키 없음 | 인증 필요 API | AUTH-005 | 유효 AT | 헤더를 읽지 않아 401 | 없음 |
| B-297 | 서명 위조 또는 형식 깨진 AT | 변조한 accessToken 쿠키 | 인증 필요 API | AUTH-005 | 없음 | 파싱 실패 -> 익명 -> 401 | 없음 |
| B-298 | 목록에 없는 role 클레임 | role 값이 enum 밖인 서명 토큰 | 인증 필요 API | AUTH-005 | 없음 | Role.from null -> 익명 -> 401 (500 아님) | 없음 |
| B-299 | AT 만료 | 발급 후 30분 경과 AT 사용 | 인증 필요 API | AUTH-005 | AT 발급 시각 기록 | 401, 클라이언트가 재발급 1회 호출 | iat + 30분(JWT_ACCESS_VALIDITY_MS 1800000) 이후 |
| B-300 | 역할 불일치: 회원 -> 점주 API | MEMBER AT 로 호출 | /v1/owner/** | AUTH-006 | MEMBER AT | 403, 상세 없음 | 없음 |
| B-301 | 역할 불일치: 점주 -> 관리자 API | OWNER AT 로 호출 | /v1/admin/** | AUTH-006 | OWNER AT | 403 | 없음 |
| B-302 | 역할 불일치: 관리자 -> 회원 API | ADMIN AT 로 호출 | GET /v1/feed, /v1/stores 등 | AUTH-006 | ADMIN AT | 403 | 없음 |
| B-303 | ADMIN 이 관리자 계정 발급, 조회 | ADMIN(비 SUPER) AT | POST, GET /v1/admin/admins | AUTH-006 | role=ADMIN | 체인에서 403 (SUPER_ADMIN 전용) | 없음 |
| B-304 | SUPER_ADMIN 계정 발급, 조회 정상 | SUPER_ADMIN AT | POST, GET /v1/admin/admins | 없음 | ACTIVE SUPER_ADMIN, 발급 순번 유효 | 성공 | 없음 |
| B-305 | SUPER_ADMIN 로그아웃 뒤 남은 AT 로 계정 발급 | 로그아웃 후 이전 AT | POST, GET /v1/admin/admins | AUTH-005 | DB 폐기 순번 > 토큰 순번 | REQUIRED 검증 실패 -> 401 | 로그아웃 이후 30분 안 |
| B-306 | SUPER_ADMIN 계정 발급 중 토큰 저장소 장애 | Redis 버전 조회 실패 | POST, GET /v1/admin/admins | AUTH-002 | Redis 또는 DB 장애 | REQUIRED 정책이라 503, Retry-After 1 | 없음 |
| B-307 | 어느 체인도 맡지 않은 경로 | 비로그인으로 /v1/unknown 호출 | 기본 체인 denyAll | AUTH-005 | 없음 | 401 (COMMON-004 아님) | 없음 |
| B-308 | 어느 체인도 맡지 않은 경로, 로그인 상태 | 유효 AT 로 /v1/unknown | 기본 체인 denyAll | AUTH-006 | 유효 AT | 403 (COMMON-004 아님) | 없음 |
| B-309 | 체인 안 경로지만 핸들러 없음 | OWNER 로 GET /v1/owner/campaigns/1/unknown | 캠페인 체인 hasRole OWNER | COMMON-004 | OWNER AT | 404 ENDPOINT_NOT_FOUND | 없음 |
| B-310 | 메서드 불일치(체인이 역할만 검사) | OWNER 로 GET /v1/owner/store-menus | 가게 체인 anyRequest hasRole OWNER | COMMON-005 | OWNER AT | 405 | 없음 |
| B-311 | 메서드 불일치(체인이 메서드별 선언) | MEMBER 로 PUT /v1/feed | 광고 체인 anyRequest denyAll | AUTH-006 | MEMBER AT | 405 가 아니라 403 | 없음 |
| B-312 | 본문 형식 오류 | 깨진 JSON 또는 타입 불일치 | JSON 본문 API (예: POST /v1/admin/auth/tokens) | COMMON-003 | 없음 | 400, 로그에는 예외 종류만 | 없음 |
| B-313 | Bean Validation 실패 | 필수 필드 누락 | JSON 본문 API | COMMON-002 | 없음 | 400, 필드명은 로그에만 | 없음 |
| B-314 | 지원하지 않는 Content-Type | text/plain 으로 로그인 | POST /v1/admin/auth/tokens (consumes JSON) | COMMON-007 | 없음 | 415 | 없음 |
| B-315 | multipart 크기 초과 | multipart 본문 1MB 초과 | 아무 인증 통과 경로 (multipart 엔드포인트는 없음) | COMMON-006 | 없음 | 413 (스프링 기본 상한 기준, 실제 쓰임 없음) | 없음 |
| B-316 | 처리하지 못한 예외 | 서비스 내부 런타임 예외 | 모든 API | COMMON-001 | 없음 | 500, 예외 종류와 문구 숨김 | 없음 |
| B-317 | 공개 경로 | 비로그인 호출 | POST /v1/auth/tokens, /v1/auth/tokens:refresh, /v1/owner/auth/tokens, :refresh, /v1/admin/auth/tokens, :refresh, POST /v1/owners, GET /v1/auth/kakao/authorize, /webhook/payments, /webhook/kakao/** | 없음 | 없음 | 인증 없이 핸들러 실행 | 없음 |
| B-318 | 운영 경로 | 8081 액추에이터, swagger | /actuator/health, prometheus, /swagger-ui/** | 없음 | 없음 | 인증 없이 열림 (보안 그룹이 경계) | 없음 |
| B-319 | CORS 허용 밖 오리진 | 다른 오리진에서 쿠키 포함 호출 | 전체 | 없음 | CORS_ALLOWED_ORIGINS 미포함 | 브라우저 차단, 허용 헤더는 Content-Type 하나, Retry-After 노출 | 없음 |
| B-320 | 토큰 쿠키 속성 | 로그인 또는 재발급 성공 | 로그인 3종, 재발급 3종 | 없음 | 없음 | AT: HttpOnly, SameSite=Strict, path=/, Max-Age 30분. RT: path /v1/auth/, /v1/owner/auth/, /v1/admin/auth/, Max-Age 회원 14일, 점주와 관리자 1일. Secure 는 JWT_COOKIE_SECURE(기본 false) | 없음 |
| B-321 | 카카오 로그인 state 만료 | authorize 후 5분 넘겨 토큰 교환 | POST /v1/auth/tokens | AUTH-007 | state 키 TTL 5분 | 401 | authorize + 5분 이후 |
| B-322 | 카카오 state 재사용 | 같은 state 로 두 번 교환 | POST /v1/auth/tokens | AUTH-007 | state 는 consume 로 1회용 | 두 번째 401 | 없음 |
| B-323 | 카카오 nonce 불일치 또는 ID 토큰 검증 실패 | 위조된 code, 다른 nonce | POST /v1/auth/tokens | AUTH-007 | 없음 | 401 | 없음 |
| B-324 | 카카오 로그인 서킷 열림 | 최근 60초 5회 이상 중 실패율 50% 또는 3초 초과 느린 호출 50% | POST /v1/auth/tokens | AUTH-007 | kakaoLogin 서킷 OPEN | 카카오 호출 없이 401, 30초 뒤 다음 요청이 반개방 판정 | OPEN 후 30초 |
| B-325 | 비활성 기존 회원 로그인 | status != ACTIVE 회원 | POST /v1/auth/tokens | MEMBER-003 | 회원 status SUSPENDED 등 (상태 전환 API 는 없음, DB 직접) | 403 | 없음 |
| B-326 | 정지 이력 탈퇴자 재가입 | 탈퇴 이력 suspendedAt 존재 | POST /v1/auth/tokens | MEMBER-003 | withdrawal_history.suspended_at not null | 403 | 없음 |
| B-327 | 연결 해제 미완료 재가입 | kakao_unlink_failure 행 존재 | POST /v1/auth/tokens | MEMBER-005 | 해당 provider_user_id 실패 행(해결 여부 무관) | 409 | 없음 |
| B-328 | 탈퇴 당일 재가입 | 당일 탈퇴 후 신규 가입 | POST /v1/auth/tokens | 없음(MEMBER-004 주석 처리) | 당일 탈퇴 이력 | 가입 허용 | 탈퇴 당일 |
| B-329 | 회원 로그인 중 RT DB 백업 실패 | DB 저장 실패 | POST /v1/auth/tokens | AUTH-002 | DB 장애 | 503, 쿠키 미발급 | 없음 |
| B-330 | 회원 로그인 중 Redis 저장 실패 | Redis 장애 | POST /v1/auth/tokens | 없음 | Redis 장애 | 로그인 성공 (DB 백업 기준) | 없음 |
| B-331 | 회원 재발급 정상 | 유효 RT 쿠키 | POST /v1/auth/tokens:refresh | 없음 | Redis 레코드 존재, DB 해시 일치, ACTIVE | 새 AT, RT 쿠키. 옛 RT 는 남은 TTL 동안 REVOKED tombstone | RT 만료 전 |
| B-332 | 회원 재발급 RT 쿠키 없음 | 쿠키 없음 또는 빈 값 | POST /v1/auth/tokens:refresh | AUTH-003 | 없음 | 401 | 없음 |
| B-333 | 회원 RT 만료 또는 없음 | 14일 지난 RT | POST /v1/auth/tokens:refresh | AUTH-003 | Redis 키 없음 | 401. Redis 정상 응답이면 DB 로 폴백하지 않음 | 발급 + 14일 이후 |
| B-334 | 회원 RT 재사용 탐지 | 이미 회전한 RT 재제출 | POST /v1/auth/tokens:refresh | AUTH-004 | tombstone 존재 | 계정 RT 폐기, 지금 이전 AT 전부 거부(cutoff TTL 30분) -> 모든 기기 로그아웃 | 옛 RT 남은 수명 안 |
| B-335 | 회원 동시 재발급(두 탭) | 같은 RT 로 거의 동시 두 건 | POST /v1/auth/tokens:refresh | AUTH-004 | 같은 RT | 하나 성공, 다른 하나 tombstone 을 보고 재사용으로 판정 -> 방금 발급된 세션까지 폐기 | 동시 |
| B-336 | 회원 다른 기기 로그인 뒤 이전 기기 재발급 | 기기 B 로그인 후 기기 A RT | POST /v1/auth/tokens:refresh | AUTH-002 -> 재시도 시 AUTH-004 | DB 해시 = B, Redis 에 A 레코드 남음 | Redis 회전 성공 후 DB CAS 실패 -> 503(Retry-After 1). A 키는 tombstone 이 되어 재시도하면 재사용 판정 -> B 세션도 폐기 (코드 경로 추론) | 없음 |
| B-337 | 회원 재발급 중 Redis 장애 | Redis 예외 | POST /v1/auth/tokens:refresh | 없음 또는 AUTH-003 | DB 해시 일치, 만료 전, ACTIVE | DB CAS 로 회전 성공. 이 경로는 재사용 탐지 불가. 조건 불일치면 401 | 없음 |
| B-338 | 회원 재발급 중 Redis 와 DB 모두 장애 | 두 저장소 실패 | POST /v1/auth/tokens:refresh | AUTH-002 | 장애 | 503 | 없음 |
| B-339 | 비활성 회원 재발급 | status != ACTIVE, Redis 레코드 유효 | POST /v1/auth/tokens:refresh | AUTH-002 | DB 상태 SUSPENDED | DB CAS 가 ACTIVE 조건으로 0건 -> Redis 롤백 -> 503 (401 아님) | 없음 |
| B-340 | 회원 로그아웃 정상 | 유효 MEMBER AT | DELETE /v1/auth/tokens | 없음 | 활성 RT | RT 폐기, 지금 이전 AT 차단, 두 쿠키 만료, 커밋 뒤 카카오 로그아웃(실패해도 응답 성공) | 없음 |
| B-341 | 회원 로그아웃 저장소 장애 | Redis 또는 DB 실패 | DELETE /v1/auth/tokens | AUTH-002 | 장애 | 503 | 없음 |
| B-342 | AT 만료 상태로 로그아웃 | 30분 지난 AT | DELETE /v1/auth/tokens (MEMBER 필요) | AUTH-005 | 없음 | 401, 재발급 후 다시 로그아웃 필요. 점주, 관리자 로그아웃도 같음 | iat + 30분 이후 |
| B-343 | 로그아웃 또는 탈퇴 뒤 남은 회원 AT 사용 | 이전 AT | 회원 API | AUTH-005 | accessTokenValidAfter:MEMBER:{id} 기록 | 401 | 로그아웃 후 30분 안 |
| B-344 | 로그아웃 뒤 AT 검사 중 Redis 장애 | cutoff 조회 실패 | 회원 API | 없음 | Redis 장애 | LENIENT 로 통과 (최대 30분 더 사용 가능) | 없음 |
| B-345 | 점주 로그인 정상 | 이메일, 비밀번호 | POST /v1/owner/auth/tokens | 없음 | status ONBOARDING 또는 ACTIVE | AT(발급 순번 클레임), RT 쿠키. tutorialViewed 는 ACTIVE 일 때만 | 없음 |
| B-346 | 점주 로그인 실패 | 없는 이메일, 틀린 비밀번호, SUSPENDED, WITHDRAWN | POST /v1/owner/auth/tokens | AUTH-001 | 상태별 | 모두 같은 401, 없는 계정도 더미 BCrypt 비교 | 없음 |
| B-347 | 점주 로그인 DB 저장 실패 | 트랜잭션 실패(5초 타임아웃 포함) | POST /v1/owner/auth/tokens | AUTH-002 | DB 장애 | 503, 쿠키 미발급 | 없음 |
| B-348 | 점주 로그인 Redis 게시 실패 | Redis 장애 | POST /v1/owner/auth/tokens | 없음 | Redis 장애 | 로그인 성공 | 없음 |
| B-349 | 점주 재발급 정상 | 유효 RT | POST /v1/owner/auth/tokens:refresh | 없음 | Redis 레코드, DB 해시 일치, canLogin | 옛 RT PENDING -> DB 회전 -> 새 RT 게시 -> 옛 RT REVOKED 확정 | RT 1일 안 |
| B-350 | 점주 동시 재발급 | 같은 RT 두 건 | POST /v1/owner/auth/tokens:refresh | AUTH-003 | PENDING 상태 | 두 번째 401, 계정 폐기 안 함 | 동시 |
| B-351 | 점주 RT 재사용 | REVOKED RT 재제출 | POST /v1/owner/auth/tokens:refresh | AUTH-004 | tombstone | DB RT 삭제와 순번 증가, 그 순번 이하 AT 전부 거부 | 옛 RT 남은 수명 안 |
| B-352 | 점주 다른 기기 로그인 뒤 이전 RT | 기기 B 로그인 후 A 재발급 | POST /v1/owner/auth/tokens:refresh | AUTH-003 | DB 해시 = B | 401, A 키는 PENDING 으로 남아 이후도 401 (단일 세션) | 없음 |
| B-353 | 점주 재발급 중 상태 변경 | SUSPENDED, WITHDRAWN 으로 바뀐 뒤 재발급 | POST /v1/owner/auth/tokens:refresh | AUTH-003 | canLogin false | 401 | 없음 |
| B-354 | 점주 재발급 Redis 장애 폴백 | Redis 예외 | POST /v1/owner/auth/tokens:refresh | 없음 또는 AUTH-003, AUTH-002 | DB 해시 조회 | DB 해시로 점주 찾아 회전, 없으면 401, DB 도 실패면 503 | 없음 |
| B-355 | 점주 로그아웃 | 유효 OWNER AT | DELETE /v1/owner/auth/tokens | 없음 또는 AUTH-002 | 활성 RT | DB RT 삭제 후 Redis RT 폐기와 순번까지 AT 차단. Redis 실패면 503 (DB 는 이미 커밋) | 없음 |
| B-356 | 점주 AT 검증 DB 장애 | 폐기 순번 DB 조회 실패 | 점주 API | AUTH-005 | DB 장애 | 인증 거부(fail-closed). Redis 버전 조회 실패만 통과 | 없음 |
| B-357 | 점주 로그아웃 뒤 이전 AT | 순번 이하 AT | 점주 API | AUTH-005 | 폐기 순번 기록 | 401 | 로그아웃 후 30분 안 |
| B-358 | ONBOARDING 점주의 결제, 포인트, 환불 API | ONBOARDING AT | /v1/owner/payments/**, point-policy, points/**, refund-requests/** | BILLING-023 | status ONBOARDING | 인터셉터가 DB 직접 조회 -> 403 | 없음 |
| B-359 | 정지된 점주가 남은 AT 로 결제 API | SUSPENDED 전환 후 AT | /v1/owner/payments 등 | BILLING-023 | status SUSPENDED (DB 직접) | 캐시 TTL 과 무관하게 즉시 403 | AT 수명 안 |
| B-360 | 비 ACTIVE 점주의 캠페인 쓰기 | ONBOARDING, SUSPENDED | 캠페인 생성, 수정, 활성화, 취소, 중단, 재개, 포스터 업로드 | CAMPAIGN-001 | status != ACTIVE | 403 | 없음 |
| B-361 | 비 ACTIVE 점주 가게의 쿠폰 사용 | 정지된 점주 가게의 쿠폰 핀 사용 | POST /v1/coupons/{memberCouponId}:redeem | - | 점주 status != ACTIVE, 쿠폰 ISSUED | 200 (점주 상태를 검사하지 않음) | 사용 가능 시간 안 |
| B-362 | 비 ACTIVE 점주의 쿠폰 조회 | 사용 내역, 일별, 캠페인 요약 | GET /v1/owner/stores/{storeId}/coupon-usages, /daily, /v1/owner/campaigns/{id}/coupons/summary | AUTH-006 | status != ACTIVE | 403 (쿠폰 도메인이 AUTH-006 사용) | 없음 |
| B-363 | ACTIVE 점주가 입점 단계 API 호출 | ACTIVE AT | PUT /v1/owner/store/basic, /location, PUT /v1/owner/terms-agreements, POST /v1/owner/store:complete | OWNER-002 | status ACTIVE | 403 (ONBOARDING 전용) | 없음 |
| B-364 | ONBOARDING 점주가 튜토리얼 완료 | ONBOARDING AT | PATCH /v1/owner/me/tutorial | OWNER-002 | status ONBOARDING | 403 (ACTIVE 전용) | 없음 |
| B-365 | 비활성 점주의 가게 조회 | SUSPENDED AT | GET /v1/owner/store, GET /v1/owner/onboarding | OWNER-002 | status SUSPENDED, WITHDRAWN | 403 (ONBOARDING, ACTIVE 만 허용) | 없음 |
| B-366 | 점주 행이 없는 AT | 삭제된 점주 id | 점주 프로필, 가게 API | AUTH-005 | 점주 행 없음 | 정책 검증 실패 또는 LOGIN_REQUIRED -> 401 | 없음 |
| B-367 | 점주 상태 캐시 사용과 무효화 | ACTIVE 전환 커밋, 관리자 포인트 조정 | OwnerStoreActivationService, POST /v1/admin/point-adjustments | BILLING-019 | 캐시 TTL 30초(owner.status-cache.ttl-seconds) | 전환 커밋 뒤 캐시 삭제, 삭제 실패면 TTL 까지 이전 값. 캐시를 읽는 곳은 포인트 조정의 점주 존재 확인뿐, 없으면 404 | 전환 후 30초 안 |
| B-368 | 관리자 로그인 정상 | loginId, 비밀번호 | POST /v1/admin/auth/tokens | 없음 | ACTIVE, role ADMIN 또는 SUPER_ADMIN | AT(발급 순번), RT 쿠키(1일), 감사 기록 | 없음 |
| B-369 | 관리자 로그인 실패 | 없는 ID, 틀린 비밀번호, 비활성, 72바이트 초과 비밀번호 | POST /v1/admin/auth/tokens | AUTH-001 | 상태별 | 모두 같은 401, 더미 BCrypt 비교 | 없음 |
| B-370 | 관리자 로그인 DB 실패 | 트랜잭션 실패 | POST /v1/admin/auth/tokens | AUTH-002 | DB 장애 | 503 | 없음 |
| B-371 | 관리자 RT 형식 불량 | 43자 base64url 이 아닌 쿠키 | POST /v1/admin/auth/tokens:refresh | AUTH-003 | 없음 | 저장소 조회 없이 401 | 없음 |
| B-372 | 관리자 재발급 정상 | 유효 RT | POST /v1/admin/auth/tokens:refresh | 없음 | 세션 Redis 레코드와 DB 현재 해시 일치 | Redis 원자 회전, DB 해시·게시 순번·감사 확정, 커밋 후 게시 | RT 1일 안 |
| B-373 | 관리자 Redis 유실·장애 | 캐시 조회 실패·부재 | POST /v1/admin/auth/tokens:refresh | 없음 또는 AUTH-003 | 세션 DB 현재 해시 존재 | 기존 정책대로 현재 해시·만료·계정을 검증하고 회전·재게시 | RT 만료 전 |
| B-374 | 관리자 RT 재사용 | tombstone RT 재제출 | POST /v1/admin/auth/tokens:refresh | AUTH-004 | Redis 재사용 기록 | 해당 세션 RT만 폐기하고 감사 REUSE_DETECTED. 기존 AT와 다른 기기 토큰 유지 | 옛 RT 남은 수명 안 |
| B-375 | 관리자 다른 기기 로그인 뒤 이전 RT | B 로그인 후 A 재발급 | POST /v1/admin/auth/tokens:refresh | 없음 | A·B의 활성 세션 | A 갱신 성공, B의 AT·RT도 유지 | RT 만료 전 |
| B-376 | 관리자 RT의 Redis 타임아웃 | 회전 결과 모름 | POST /v1/admin/auth/tokens:refresh | AUTH-002 | Redis 타임아웃과 새 키 확인 실패 | 기존 정책대로 503, 새 쿠키 없음, 자동 반복 재시도하지 않음 | 없음 |
| B-377 | 관리자 로그아웃 | 유효 ADMIN AT | DELETE /v1/admin/auth/tokens | 없음 또는 AUTH-002, AUTH-005 | ACTIVE 관리자와 활성 세션 | 해당 세션만 폐기, 쿠키 삭제와 감사. 다른 기기는 유지. 배포 전 AT는 기존 전체 폐기 | 없음 |
| B-378 | 관리자 AT 검증 DB 장애 | 세션 또는 폐기 상태 조회 실패 | 관리자 API | AUTH-005 또는 AUTH-002 | DB 장애 | 인증을 거부한다. 필터 LENIENT는 401, 서비스 REQUIRED는 503 | 없음 |
| B-379 | 웹훅 경로 인증 | 토스, 카카오 서버 호출 | POST /webhook/payments, GET/POST /webhook/kakao/unlink | 없음 | 없음 | 쿠키 없이 permitAll. 결제 웹훅 체인은 JWT 필터와 속도 제한 필터도 없음 | 없음 |
