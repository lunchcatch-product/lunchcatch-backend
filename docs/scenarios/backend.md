# 화면 없는 백엔드 시나리오

범위: 화면이 부르지 않는 API, 웹훅, 배치, 인증과 토큰, 속도 제한. 시나리오 427개 (B-001 ~ B-439). B-238 ~ B-241, B-393 ~ B-397 은 템플릿을 지우며 비었다. B-142 ~ B-144 도 비어 있다.

기준 코드: lc-backend develop `9f4ab523`, lc-frontend `3f3e056` (2026-10-22). 개요와 갱신 방법은 [README](README.md)에 있다.

기준 코드: wt-loadtest-pg (src/main/java/com/lunchcatch), 프론트: lc-frontend apps/user, owner, admin. 시각은 모두 KST 다.

## 엔드포인트 호출 대조

기준: lc-frontend apps/user, apps/owner, apps/admin 의 src/api 함수와 그 함수를 import 하는 화면 파일. api 파일에 함수만 있고 어떤 화면도 부르지 않으면 "없음(함수만 있음)"으로 적었다. 웹훅 2개는 외부(토스페이먼츠, 카카오)가 부른다.

| METHOD path | 호출하는 앱 (user/owner/admin/없음) | 화면 파일 |
|---|---|---|
| POST /v1/admin/admins | admin | features/admin-account/useIssueAdminAccount.ts |
| GET /v1/admin/admins | admin | features/admin-account/useAdminAccounts.ts |
| GET /v1/admin/aggregation-runs | 없음 | - |
| POST /v1/admin/aggregations:recalculate | 없음 | - |
| POST /v1/admin/auth/tokens | admin | auth/AdminAuthProvider.tsx, auth/adminAuthStore.ts |
| DELETE /v1/admin/auth/tokens | admin | auth/AdminAuthProvider.tsx, auth/adminAuthStore.ts |
| POST /v1/admin/auth/tokens:refresh | admin | auth/adminAuthStore.ts |
| GET /v1/admin/batch-executions | 없음 | - |
| POST /v1/admin/batch-executions/{jobName}/{businessDate}:retry | 없음 | - |
| GET /v1/admin/campaign-reports | admin | features/campaign/useCampaignReports.ts |
| GET /v1/admin/campaigns | admin | features/campaign/useCampaigns.ts |
| GET /v1/admin/campaigns/{campaignId} | admin | features/campaign/CampaignDetails.tsx |
| GET /v1/admin/dashboard/funnel | admin | features/dashboard/useDashboardMetrics.ts |
| GET /v1/admin/dashboard/members | admin | features/dashboard/useDashboardSnapshots.ts, useDashboardMetrics.ts |
| GET /v1/admin/dashboard/stores | admin | features/dashboard/useDashboardSnapshots.ts, useDashboardMetrics.ts |
| GET /v1/admin/fraud/campaign-warnings | admin | features/fraud/useFraudManagement.ts |
| GET /v1/admin/fraud/invalid-impressions | admin | features/fraud/useFraudManagement.ts |
| GET /v1/admin/members | admin | features/member/UserMemberListContent.tsx |
| GET /v1/admin/owners | admin | features/member/OwnerMemberListContent.tsx |
| GET /v1/admin/payments | admin | features/billing/usePayments.ts |
| POST /v1/admin/payments/{paymentId}:recheck | admin | features/billing/ui/PaymentDetails.tsx |
| POST /v1/admin/point-adjustments | admin | features/billing/ui/PointAdjustmentModal.tsx |
| GET /v1/admin/point-ledger | admin | features/billing/usePointLedger.ts |
| GET /v1/admin/point-ledger/summary | admin | features/billing/usePointSummary.ts |
| GET /v1/admin/point-policy | admin | features/billing/tabs/PointPolicyTab.tsx |
| GET /v1/admin/point-policy/history | admin | features/billing/tabs/PointPolicyTab.tsx |
| PUT /v1/admin/point-policy/next | admin | features/billing/ui/PointPolicyEditor.tsx |
| GET /v1/admin/refund-requests | admin | features/billing/tabs/RefundRequestsTab.tsx |
| POST /v1/admin/refund-requests/{refundRequestId}:approve | admin | features/billing/ui/RefundDetails.tsx |
| POST /v1/admin/refund-requests/{refundRequestId}:reject | admin | features/billing/ui/RefundDetails.tsx |
| GET /v1/admin/sales | admin | features/dashboard/useDashboardMetrics.ts, features/billing/tabs/SalesOverviewTab.tsx |
| GET /v1/admin/settlement-mismatches | admin | features/billing/tabs/SettlementMismatchesTab.tsx, features/dashboard/usePendingSettlementCount.ts |
| GET /v1/auth/kakao/authorize | user | auth/kakaoLogin.ts, api/client.ts (세션 만료 시) |
| POST /v1/auth/tokens | user | features/login/KakaoCallbackStep.tsx |
| DELETE /v1/auth/tokens | user | features/mypage/SettingsScreen.tsx, features/login/KakaoCallbackStep.tsx, auth/AuthProvider.tsx |
| POST /v1/auth/tokens:refresh | user | api/client.ts (401 시 자동) |
| GET /v1/campaigns/{campaignId}/poster | user | features/store-detail/StoreDetailScreen.tsx |
| POST /v1/coupon-events:getStatus | user | features/swipe/SwipeHint.tsx |
| POST /v1/coupons | user | features/store-detail/StoreDetailScreen.tsx, features/wishlist/WishlistScreen.tsx |
| GET /v1/coupons | user | features/coupon/useCouponHistory.ts |
| GET /v1/coupons/issuance-limit | 없음(함수만 있음) | api/coupon.ts fetchIssuanceLimit 를 부르는 화면 없음 |
| GET /v1/coupons/summary | user | features/coupon/CouponHistory.tsx, features/mypage/ProfileSummary.tsx |
| GET /v1/coupons/{memberCouponId} | user | features/coupon/useLatestCoupon.ts |
| DELETE /v1/coupons/{memberCouponId} | user | features/coupon/AvailableCoupons.tsx |
| POST /v1/coupons/{memberCouponId}:generateQr | user | features/coupon/useQrToken.ts |
| POST /v1/events | 없음 | - |
| GET /v1/feed | user | features/swipe/SwipeFeed.tsx |
| GET /v1/feed-filter | user | features/swipe/useFeedFilter.ts |
| PUT /v1/feed-filter | user | features/swipe/FeedFilterSheet.tsx, features/swipe/SwipeFeed.tsx |
| POST /v1/impressions | user | features/swipe/SwipeFeed.tsx |
| PUT /v1/member-profiles/location | user | features/location/LocationSettingsScreen.tsx |
| GET /v1/member-profiles/location | user | features/location/LocationSettingsScreen.tsx, hooks/useMyLocation.ts |
| DELETE /v1/member-profiles/location | user | features/location/LocationSettingsScreen.tsx |
| GET /v1/members/me | user | auth/AuthProvider.tsx, features/mypage/MyPageScreen.tsx, SettingsScreen.tsx, LocationSettingsScreen.tsx |
| PATCH /v1/members/me | user | features/mypage/NicknameSheet.tsx, features/mypage/ConsentSettings.tsx |
| PUT /v1/members/me/onboarding | user | features/onboarding/PersonalizationStep.tsx, features/tutorial/TutorialStep.tsx |
| GET /v1/members/me/usage-stats | 없음 | - |
| POST /v1/members/me:withdraw | user | features/login/KakaoCallbackStep.tsx (재인증 후) |
| DELETE /v1/owner/auth/tokens | owner | features/store/LogoutSheet.tsx, features/signup/SignupFlowLayout.tsx |
| POST /v1/owner/auth/tokens | owner | features/login/useLoginForm.ts, pages/LoginPage.tsx |
| POST /v1/owner/auth/tokens:refresh | owner | api/client.ts (401 시 자동) |
| POST /v1/owner/campaigns | owner | features/campaign/form/CampaignFormLayout.tsx (saveCouponStep) |
| GET /v1/owner/campaigns | owner | features/campaign/list/useCampaignList.ts, useEndedCampaignList.ts, features/home/useHome.ts |
| PATCH /v1/owner/campaigns/{campaignId} | owner | features/campaign/form/CampaignFormLayout.tsx |
| GET /v1/owner/campaigns/{campaignId} | owner | features/campaign/form/CampaignFormProvider.tsx, detail/useCampaignDetail.ts |
| GET /v1/owner/campaigns/{campaignId}/analytics/funnel | 없음 | - |
| GET /v1/owner/campaigns/{campaignId}/coupons/summary | 없음 | - |
| GET /v1/owner/campaigns/{campaignId}/poster | owner | features/campaign/form/steps/ReviewStep.tsx, detail/useCampaignDetail.ts |
| POST /v1/owner/campaigns/{campaignId}/poster:prepareUpload | owner | features/campaign/form/steps/PosterStep.tsx |
| POST /v1/owner/campaigns/{campaignId}:activate | owner | features/campaign/form/CampaignFormLayout.tsx |
| POST /v1/owner/campaigns/{campaignId}:cancel | owner | features/campaign/list/CurrentCampaignActions.tsx |
| POST /v1/owner/campaigns/{campaignId}:end | owner | features/campaign/list/CurrentCampaignActions.tsx |
| POST /v1/owner/campaigns/{campaignId}:pause | owner | features/campaign/list/CurrentCampaignActions.tsx |
| POST /v1/owner/campaigns/{campaignId}:resume | owner | features/campaign/list/CurrentCampaignActions.tsx |
| POST /v1/owner/coupon-usages | 없음 | - |
| GET /v1/owner/me | owner | auth/AuthProvider.tsx, features/signup/SignupCompleteAction.tsx |
| PATCH /v1/owner/me/tutorial | owner | features/home/FirstVisitTutorial.tsx |
| GET /v1/owner/onboarding | 없음 | - |
| POST /v1/owner/payments | owner | features/points/PointCheckout.tsx |
| GET /v1/owner/payments | 없음 | - |
| GET /v1/owner/payments/{paymentId} | owner | features/points/useChargeConfirmation.ts |
| POST /v1/owner/payments/{paymentId}:confirm | owner | features/points/useChargeConfirmation.ts |
| GET /v1/owner/point-policy | owner | hooks/useChargePolicy.ts |
| GET /v1/owner/points/balance | owner | features/home/useHome.ts, features/points/usePointHistory.ts, campaign/form/steps/BudgetStep.tsx |
| GET /v1/owner/points/ledger | owner | features/points/usePointHistory.ts |
| GET /v1/owner/points/spend-summary | owner | features/points/usePointHistory.ts |
| POST /v1/owner/refund-requests | 없음 | - |
| GET /v1/owner/refund-requests | 없음 | - |
| GET /v1/owner/refund-requests/preview | 없음 | - |
| GET /v1/owner/report | 없음(함수만 있음) | api/report.ts getOwnerReport 를 부르는 화면 없음 |
| GET /v1/owner/store | owner | features/store/useStoreView.ts 외 다수, features/signup/SignupFlowProvider.tsx |
| POST /v1/owner/store-images:complete | owner | features/signup/signupSteps.ts |
| POST /v1/owner/store-images:confirmUpload | owner | features/signup/steps/ImagesStep.tsx |
| POST /v1/owner/store-images:prepareUpload | owner | features/signup/steps/ImagesStep.tsx |
| POST /v1/owner/store-menu-images:confirmUpload | owner | features/signup/steps/MenuStep.tsx |
| POST /v1/owner/store-menu-images:prepareUpload | owner | features/signup/steps/MenuStep.tsx |
| POST /v1/owner/store-menus | owner | features/signup/steps/MenuStep.tsx |
| POST /v1/owner/store-menus:complete | owner | features/signup/signupSteps.ts |
| PUT /v1/owner/store/basic | owner | features/signup/signupSteps.ts |
| PUT /v1/owner/store/hours | owner | features/signup/signupSteps.ts |
| PUT /v1/owner/store/location | owner | features/signup/signupSteps.ts |
| POST /v1/owner/store:complete | owner | features/signup/SignupFlowLayout.tsx |
| GET /v1/owner/stores/{storeId}/coupon-usages | 없음 | - |
| GET /v1/owner/stores/{storeId}/coupon-usages/daily | 없음 | - |
| PUT /v1/owner/terms-agreements | owner | features/signup/signupSteps.ts |
| POST /v1/owners | owner | features/signup/useSignupAccountForm.ts |
| GET /v1/stores | user | features/explore/ExploreScreen.tsx |
| GET /v1/stores/{storeId} | user | features/store-detail/StoreDetailScreen.tsx |
| POST /v1/swipes | user | features/swipe/SwipeFeed.tsx |
| GET /v1/wishlist | user | features/wishlist/WishlistScreen.tsx, store-detail/StoreDetailScreen.tsx, hooks/useWishCount.ts |
| POST /v1/wishlist | user | features/store-detail/StoreDetailScreen.tsx |
| DELETE /v1/wishlist/{campaignId} | user | features/store-detail/StoreDetailScreen.tsx, features/wishlist/WishlistScreen.tsx |
| POST /webhook/payments | 없음(토스페이먼츠 호출) | - |
| GET/POST /webhook/kakao/unlink | 없음(카카오 호출) | - |

## 시나리오

시나리오 표는 묶음마다 나눈 문서에 있다. 시나리오 ID 는 나누기 전과 같다.

| 문서 | 범위 | 시나리오 수 |
|---|---|---|
| [backend-api.md](backend-api.md) | 화면이 부르지 않는 API, 웹훅 | 99 |
| [backend-batch.md](backend-batch.md) | 시각마다 도는 배치, 쿠폰 시각 작업, 주기로 도는 워커, 배치 공통(멱등, 인계, 재시도) | 226 |
| [backend-auth.md](backend-auth.md) | 인증, 토큰, 역할 | 85 |
| [backend-limit.md](backend-limit.md) | 속도 제한, 발급 한도와 대기열, 외부 호출 서킷, 멱등 키 충돌 | 17 |

## 오류 코드 대조

기준: 각 ErrorCode 상수를 참조하는 코드를 찾아 컨트롤러, 필터, 작업까지 거슬러 올라갔다. "가능"은 정상 요청 흐름에서 날 수 있음, "조건부"는 설정이나 DB 직접 조작이 있어야만 남, "불가"는 어떤 경로로도 던지지 않음이다.

| 코드 | 던지는 곳(API/작업) | 도달 가능 여부 |
|---|---|---|
| ADMIN-001 | POST /v1/admin/admins (loginId 중복) | 가능 |
| ADSERVING-001 | GET /v1/feed (온보딩 미완료) | 가능 |
| ADSERVING-002 | GET /v1/feed (저장 위치 없음, 좌표 미전송) | 가능 |
| ADSERVING-003 | GET /v1/feed (회원별 피드 속도 제한) | 가능 |
| ADSERVING-004 | POST /v1/swipes, POST /v1/wishlist (오늘 노출 캠페인 아님) | 가능 |
| ANALYTICS-001 | 관리자 대시보드/매출/부정/캠페인 리포트, GET /v1/owner/report, GET /v1/owner/campaigns/{id}/analytics/funnel (기간 오류) | 가능 |
| ANALYTICS-002 | POST /v1/admin/aggregations:recalculate (오늘 이후 등 집계 불가 날짜) | 가능 (화면 없음) |
| ANALYTICS-003 | POST /v1/admin/aggregations:recalculate (같은 날짜 RUNNING) | 가능 (화면 없음) |
| ANALYTICS-004 | POST /v1/events (허용 외 eventType) | 가능 (화면 없음) |
| ANALYTICS-005 | POST /v1/events (필수 필드 누락 등) | 가능 (화면 없음) |
| AUTH-001 | POST /v1/owner/auth/tokens, POST /v1/admin/auth/tokens | 가능 |
| AUTH-002 | 세 역할 로그인/갱신/로그아웃, JwtAuthenticationFilter 의 AT 차단 시각 조회 (Redis 장애), 회원 SUSPENDED 갱신 | 가능 |
| AUTH-003 | 세 역할 tokens:refresh (RT 없음/만료/무효), 회원 :withdraw 재인증 | 가능 |
| AUTH-004 | 세 역할 tokens:refresh (회전된 RT 재사용) | 가능 |
| AUTH-005 | 모든 인증 필요 경로 (AT 없음/만료/위조), 어느 체인에도 없는 경로 비로그인 | 가능 |
| AUTH-006 | 역할 불일치 전 경로, 관리자 SUPER_ADMIN 전용 API, 점주 쿠폰 요약/사용 내역 (점주 비활성), 캠페인 퍼널 (남의 캠페인) | 가능 |
| AUTH-007 | POST /v1/auth/tokens, POST /v1/members/me:withdraw (카카오 토큰 교환/검증 실패) | 가능 |
| AUTH-008 | POST /v1/owner/auth/tokens, POST /v1/admin/auth/tokens (15분에 5번 틀린 계정) | 가능 |
| BILLING-001 | POST /v1/owner/payments (최소 충전액 미만) | 가능 |
| BILLING-002 | POST /v1/owner/payments (허용 상품 아님) | 가능 |
| BILLING-003 | POST /v1/owner/payments/{id}:confirm (PG 거절) | 가능 |
| BILLING-004 | GET/confirm /v1/owner/payments/{id}, POST /v1/admin/payments/{id}:recheck, PaymentRecheckWorker | 가능 |
| BILLING-005 | POST /v1/admin/payments/{id}:recheck (UNKNOWN 아님) | 가능 |
| BILLING-006 | GET /v1/owner/points/balance, 점주 환불 신청/미리보기, 관리자 환불 승인, 포인트 조정 (원장 조회 실패) | 가능 |
| BILLING-007 | POST /v1/owner/payments/{id}:confirm (PG 요청 전송 실패) | 가능 |
| BILLING-008 | POST /v1/owner/payments (UNKNOWN 결제 존재) | 가능 |
| BILLING-009 | POST /v1/owner/payments/{id}:confirm (취소된 주문) | 가능 |
| BILLING-010 | POST /v1/owner/refund-requests, preview, 관리자 :approve (집행 중 캠페인) | 가능 (점주 쪽 화면 없음) |
| BILLING-011 | POST /v1/owner/refund-requests (PENDING 존재) | 가능 (화면 없음) |
| BILLING-012 | POST /v1/owner/refund-requests (환불 가능 잔액 0) | 가능 (화면 없음) |
| BILLING-013 | POST /v1/admin/refund-requests/{id}:approve (잔액 부족) | 가능 |
| BILLING-014 | 관리자 :approve, :reject (요청 없음) | 가능 |
| BILLING-015 | 관리자 :approve, :reject (이미 처리) | 가능 |
| BILLING-016 | POST /v1/admin/point-adjustments (음수 잔액) | 가능 |
| BILLING-017 | :confirm, POST /webhook/payments (내부 처리, 응답은 200), :recheck, 재조회 워커 (orderId 불일치) | 가능 |
| BILLING-018 | POST /v1/admin/point-adjustments (같은 키 다른 내용) | 가능 |
| BILLING-019 | POST /v1/admin/point-adjustments (점주 없음) | 가능 |
| BILLING-020 | POST /v1/admin/point-adjustments (대사 불일치 건 없음) | 가능 |
| BILLING-021 | POST /v1/admin/point-adjustments (이미 해결된 불일치) | 가능 |
| BILLING-022 | POST /v1/admin/point-adjustments (불일치 건 점주 다름) | 가능 |
| BILLING-023 | OwnerActiveInterceptor: /v1/owner/payments, points, point-policy, refund-requests (점주 비 ACTIVE) | 가능 |
| CAMPAIGN-001 | 점주 캠페인 생성/수정/상태 전이, 포스터 API (점주 비 ACTIVE) | 가능 |
| CAMPAIGN-002 | POST/PATCH /v1/owner/campaigns (할인값) | 가능 |
| CAMPAIGN-003 | POST/PATCH /v1/owner/campaigns (발급 수량) | 가능 |
| CAMPAIGN-004 | POST/PATCH /v1/owner/campaigns (이용 시간) | 가능 |
| CAMPAIGN-005 | 점주 캠페인 단건/수정/전이/포스터, GET /v1/campaigns/{id}/poster | 가능 |
| CAMPAIGN-006 | 점주 캠페인 수정/전이, 포스터 업로드 (상태 불가) | 가능 |
| CAMPAIGN-007 | PATCH /v1/owner/campaigns (하루 예산 하한) | 가능 |
| CAMPAIGN-008 | PATCH /v1/owner/campaigns (기간 1일 미만) | 가능 |
| CAMPAIGN-009 | PATCH /v1/owner/campaigns (시작일 오늘 이하) | 가능 |
| CAMPAIGN-010 | POST /v1/owner/campaigns (진행 중 캠페인 존재) | 가능 |
| CAMPAIGN-011 | POST /v1/owner/campaigns/{id}:activate (속도 제한) | 가능 |
| CAMPAIGN-012 | GET /v1/admin/campaigns/{id} (없음) | 가능 |
| COMMON-001 | 모든 API의 미처리 예외, 쿠폰 데이터 불일치, 수동 재실행/재집계 큐 포화 | 가능 |
| COMMON-002 | Bean Validation, IllegalArgumentException, 점주 쿠폰 요약/일별 기간 오류, 배치 이력 등 | 가능 |
| COMMON-003 | 본문 JSON 깨짐, 타입 불일치, 필수 파라미터 누락 | 가능 |
| COMMON-004 | 보안 체인이 맡은 경로 안의 없는 핸들러만 (체인 밖 경로는 AUTH-005/006) | 가능 (일부 경로만) |
| COMMON-005 | 체인이 역할만 검사하는 경로의 메서드 불일치 | 가능 (일부 경로만) |
| COMMON-006 | MaxUploadSizeExceededException 핸들러뿐, multipart 엔드포인트 없음 | 사실상 불가 (조작한 multipart 요청으로만) |
| COMMON-007 | JSON consumes 경로에 다른 Content-Type | 가능 |
| COUPON-001 | POST /v1/coupons (이벤트 없음), GET /v1/coupons/{id} (없음/남의 것) | 가능 |
| COUPON-002 | POST /v1/coupons (발급 시간 밖/이벤트 상태), QR 생성/사용 (ISSUED 아님) | 가능 |
| COUPON-003 | POST /v1/coupons, :generateQr, POST /v1/owner/coupon-usages (회원 비 ACTIVE) | 가능 |
| COUPON-004 | POST /v1/coupons (찜 안 함) | 가능 |
| COUPON-005 | POST /v1/coupons (같은 이벤트 중복) | 가능 |
| COUPON-006 | POST /v1/coupons (재고 소진) | 가능 |
| COUPON-007 | POST /v1/coupons (일일 한도) | 가능 |
| COUPON-008 | POST /v1/coupons (Redis 순번 예약 실패, 대기 초과) | 가능 |
| COUPON-009 | POST /v1/owner/coupon-usages (위치 반경 밖) | 가능 (화면 없음) |
| COUPON-010 | POST /v1/owner/coupon-usages (QR 만료/불일치) | 가능 (화면 없음) |
| COUPON-011 | 쿠폰 단건/삭제/QR (남의 쿠폰), 점주 쿠폰 사용 (남의 가게) | 가능 |
| COUPON-012 | POST /v1/owner/coupon-usages (이미 사용), 삭제/QR | 가능 |
| COUPON-013 | POST /v1/owner/coupon-usages (점주 비 ACTIVE) | 가능 (화면 없음) |
| MEMBER-001 | PATCH /v1/members/me, 위치 API, :withdraw (탈퇴 회원) | 가능 (AT 만료 전 탈퇴 직후만) |
| MEMBER-002 | PUT /v1/members/me/onboarding (이미 완료) | 가능 |
| MEMBER-003 | POST /v1/auth/tokens (비 ACTIVE 회원, 정지 이력) | 조건부 (회원 정지 API 없음, DB 직접 조작 시만) |
| MEMBER-004 | MemberLoginService 의 검사 코드가 주석 처리됨 | 불가 |
| MEMBER-005 | POST /v1/auth/tokens (unlink 실패 행 존재), :withdraw | 가능 |
| OPS-001 | POST /v1/admin/batch-executions/{job}/{date}:retry (묶음 단계, UNKNOWN 작업) | 가능 (화면 없음) |
| OPS-002 | 같은 API (실행 행 없음) | 가능 (화면 없음) |
| OPS-003 | 같은 API (FAILED 아님) | 가능 (화면 없음) |
| OPS-004 | GET /v1/admin/batch-executions (기간 오류) | 가능 (화면 없음) |
| OWNER-001 | POST /v1/owners (이메일 중복) | 가능 |
| OWNER-002 | 점주 로그인/프로필/가게 등록 단계 API (상태가 단계와 맞지 않음) | 가능 |
| POSTER-001 | 점주 포스터 텍스트 수정 (슬롯 위반) | 가능 |
| POSTER-002 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-003 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-004 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-005 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-006 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-007 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-008 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-009 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-010 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-011 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-012 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-013 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-014 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-015 | 템플릿을 지우며 반환하지 않음. 번호는 다시 쓰지 않음 | 불가 |
| POSTER-016 | 포스터 생성 요청 (S3 객체 없음) | 가능 |
| POSTER-017 | poster:prepareUpload, 포스터 생성 요청 (형식) | 가능 |
| POSTER-018 | poster:prepareUpload, 포스터 생성 요청 (10MB 초과) | 가능 |
| POSTER-019 | 포스터 생성 요청 (다른 캠페인 객체 키) | 가능 |
| POSTER-020 | 점주 포스터 조회, :activate (포스터 없음), 회원 포스터 조회 | 가능 |
| POSTER-021 | GET /v1/campaigns/{id}/poster, 점주 포스터 조회 (조회 불가) | 가능 |
| POSTER-022 | 포스터 생성 요청 문구 검사 | 가능 |
| POSTER-023 | 포스터 생성 요청 문구 검사 | 가능 |
| POSTER-024 | 포스터 생성 요청 문구 검사 | 가능 |
| POSTER-025 | 포스터 생성 요청 문구 검사 | 가능 |
| STORE-001 | 가게 등록 단계 저장 (version 충돌) | 가능 |
| STORE-002 | 가게 등록 단계 저장, 약관, 이미지/메뉴 업로드 (단계 불일치) | 가능 |
| STORE-003 | 가게 등록 단계 저장, 업로드, :complete (진행 상태 없음) | 가능 |
| STORE-004 | 가게 등록 단계 저장, 업로드, :complete (가게 연결 불가) | 가능 |
| STORE-005 | store-images/menu-images :prepareUpload (형식) | 가능 |
| STORE-006 | 같은 업로드 API (10MB 초과) | 가능 |
| STORE-007 | store-images (인테리어 3개 초과) | 가능 |
| STORE-008 | store-images:confirmUpload (업로드 요청 없음) | 가능 |
| STORE-009 | 이미지/메뉴 이미지 confirmUpload (S3 객체 없음) | 가능 |
| STORE-010 | store-images:complete (로고 없음) | 가능 |
| STORE-011 | POST /v1/owner/store-menus (3개 초과) | 가능 |
| STORE-012 | 메뉴 이미지 업로드 (남의 메뉴) | 가능 |
| STORE-013 | store-menus:complete (메뉴 이미지 누락) | 가능 |
| STORE-014 | 메뉴 이미지 업로드 (이미 있음) | 가능 |
| STORE-015 | POST /v1/owner/store:complete (요건 미충족) | 가능 |
| STORE-016 | GET /v1/stores/{storeId} (없음) | 가능 |
| TERMS-001 | PUT /v1/owner/terms-agreements (이미 기록) | 가능 |
