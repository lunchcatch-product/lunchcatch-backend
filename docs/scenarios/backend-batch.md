# 화면 없는 백엔드 시나리오: 배치

범위: 시각마다 도는 배치, 쿠폰 시각 작업, 주기로 도는 워커, 배치 공통(멱등, 인계, 재시도). 시나리오 226개.

[backend.md](backend.md) 를 나눈 문서 하나다. 기준 코드와 시각 기준, 엔드포인트 호출 대조, 오류 코드 대조는 [backend.md](backend.md) 에 있다. 개요와 갱신 방법은 [README](README.md)에 있다.

## 00:00 묶음 단계별

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-100 | 묶음 정상 실행 | cron 0 0 0 (Asia/Seoul) -> claim(DAILY_0000, D) 성공 -> @Order 10,20,30,35,40,50,60,75,80,90 순서 실행 | DailyJobScheduler.runDailyBundle -> BatchJobRunner.runBundle | - | batch_execution_log 에 (DAILY_0000, D) 없음, 배치 서버(lunchcatch.scheduler.enabled=true) | 단계 행 10개와 (BILLING_DAILY_RELEASE, D-1) 가 SUCCESS, 마지막에 (DAILY_0000, D) SUCCESS | D 00:00 KST, businessDate=D |
| B-101 | 배치 서버 두 대 동시 시도 | 두 서버가 같은 시각 upsertClaim | DailyJobScheduler.runDailyBundle | - | 두 서버 모두 스케줄러 켜짐 | owner_id 가 자기인 서버만 RUNNING 으로 점유해 실행, 다른 서버는 "다른 배치 서버가 점유" 로그 후 종료 | D 00:00 |
| B-102 | API 서버에서는 돌지 않음 | 스케줄러 설정 꺼짐 | SchedulingConfig(@ConditionalOnProperty) | - | lunchcatch.scheduler.enabled 미설정 또는 false | @Scheduled 작업 전부 미기동 | 상시 |
| B-103 | 단계 사이 묶음 점유 상실 | 각 단계 전 renew(DAILY_0000) 0건 | BatchJobRunner.runBundle | - | 다른 서버가 묶음 행을 이어받음 | 다음 단계로 가지 않고 중단, 묶음 행은 이어받은 서버가 판정 | 실행 중 |
| B-104 | 앞 단계 실패 시 뒤 단계 미실행 | 단계 예외(비일시적) | BatchJobRunner.runStep | FAILED | 예: 50 단계의 단가 오류(B-113) | 그 단계 행 FAILED, (DAILY_0000, D) FAILED 사유 "<단계> 단계가 실패했다", 60 이후 단계 행 없음, runDailyBundle 이 예외를 던져 batch.job.duration 에 failure 로 남음 | D 00:00 |
| B-434 | 전일 소진 대사 실패 시 뒤 단계 계속 | 40 단계 예외(비일시적) | BatchJobRunner.runStep (continueOnFailure) | FAILED | 40 BILLING_SPEND_RECON_PREV 가 실패 | 40 단계 행 FAILED, 50~90 단계 행 SUCCESS, (DAILY_0000, D) FAILED 사유 "BILLING_SPEND_RECON_PREV 단계가 실패했다", D 후보가 적재되어 광고가 나감. 묶음을 수동 재실행하면 40 만 다시 돎 | D 00:00. 재실행은 D+1 까지 |
| B-435 | 대상 일부만 실패한 단계 뒤 계속 | 10, 20, 50, 60 단계에서 캠페인이나 점주 하나가 실패 | BatchJobRunner.runStep (PartialStepFailureException) | FAILED | 나머지 대상은 정상 | 그 단계 행 FAILED(사유에 실패한 id), 뒤 단계 행 SUCCESS, (DAILY_0000, D) FAILED, 나머지 대상의 광고가 나감. 원인이 일시적 오류면 이어가기 전에 단계를 최대 2회 다시 돎 | D 00:00 |
| B-436 | 일부 실패한 묶음 재실행 | 원인을 고치고 (DAILY_0000, D) 수동 재실행 | BatchExecutionService.requireRerun, BatchJobRunner.runStep | - | B-435 로 FAILED 인 묶음 | 실패한 단계와 그 뒤의 단계가 다시 돎(35 는 다시 돌지 않음), 실패했던 대상만 새로 처리됨, 묶음 SUCCESS | 같은 D |
| B-105 | 전일 소진 대사 일치 | 40 BILLING_SPEND_RECON_PREV | SpendReconciliationService.reconcilePreviousDay | - | D-1 budget_daily_plan 존재, Valkey 카운터 = 판정 BILLED 단가 합, BILLED 단가 합 <= daily_budget | settlement_mismatch 기록 없음, 단계 SUCCESS | 대상일 D-1 |
| B-106 | 전일 계획 없음 | 40 단계 | SpendReconciliationService | - | D-1 budget_daily_plan 0건 | 0 반환, 기록 없음, SUCCESS | 대상일 D-1 |
| B-107 | 카운터와 판정 불일치 | 40 단계 | SpendMismatchRecorder.insertCampaignSpendMismatchIfAbsent | CAMPAIGN_SPEND_VS_LEDGER | 카운터 spend != 판정 BILLED 단가 합 | 불일치 행 1건(종류+캠페인당 1건), resolution_type 비움, 카운터 재구성 안 함, 단계 SUCCESS | 대상일 D-1 |
| B-108 | 초과 소진 | 40 단계 | SpendMismatchRecorder.insertCampaignOverspendIfAbsent | CAMPAIGN_OVERSPEND | 판정 BILLED 단가 합 > 계획 daily_budget, 또는 해제된 D-2 의 BILLED 단가 합 + RELEASE 합 > daily_budget(자정 직전에 시작해 해제 뒤 커밋된 전날 차감, reconcileReleasedDay) | 기대값=예약액, 실제값=BILLED 단가 합(해제 뒤 대조는 BILLED 단가 합 + RELEASE 합)으로 기록, 되돌리지 않음, 카운터 없는 캠페인도 검사 | 대상일 D-1(해제 뒤 대조는 D-2) |
| B-109 | Valkey 해시 없음 | 40 단계 | SpendReconciliationService | - | 계획은 있으나 카운터 해시 없음(재시작/만료) | 카운터 대조 건너뜀, BILLING_SPEND_RECON_HASH_MISSING WARN, 초과 소진 검사는 수행 | 대상일 D-1 |
| B-110 | 대사 재실행 멱등 | 40 단계 재실행 | SettlementMismatchRepository(ON DUPLICATE KEY) | - | 같은 D-1 불일치가 이미 있음 | 불일치 행 중복 없음 | 같은 D |
| B-111 | 전일 남은 예약 해제 | 50 BILLING_RESERVE 앞부분 release(D-1) | DailyReservationService.release -> DailyReservationRecorder.releaseForOwner | - | D-1 계획 daily_budget - 판정 BILLED 단가 합 > 0, RELEASE 없음 | 점주마다 계정 행 잠금 후 RELEASE 원장 1줄, 잔액 복귀 | 대상일 D-1 |
| B-112 | 해제 대상 아님(음수/0/이미 해제) | 50 단계 release | DailyReservationService.release | - | 남은 몫 <= 0 또는 RELEASE 이미 있음 | RELEASE 미기록(음수는 40 단계가 CAMPAIGN_OVERSPEND 로 남김) | 대상일 D-1 |
| B-113 | 단가 설정 오류 | 50 단계 unitPriceOf | DailyReservationService | FAILED | D 계획 없음, platform_setting 노출 단가 <= 0 | IllegalStateException, 아무것도 쓰지 않고 단계 FAILED, 묶음 FAILED | D 00:00 |
| B-114 | 같은 날 단가 여럿 저장 | 50 단계 재실행 | DailyReservationService.unitPriceOf | FAILED | D 계획에 서로 다른 unit_price 2개 이상 | IllegalStateException 으로 단계 FAILED | 같은 D 재실행 |
| B-115 | 재실행 시 저장 단가 고정 | 50 단계 재실행 | DailyReservationService.unitPriceOf | - | D 계획이 일부 있고 그 뒤 설정 단가 변경 | 계획에 저장된 단가를 그대로 사용, 설정 변경은 다음 영업일부터 | 같은 D |
| B-116 | 잔액 충분 예약 | 50 단계 reserveForOwner | DailyReservationRecorder | - | 대상 캠페인 ACTIVE, 기간 내, 잔액 >= 하루 예산 | RESERVE = 하루 예산, 계획 paused=true 로 생성 후 confirmStatus 가 ACTIVE 확인해 paused=false | businessDate=D |
| B-117 | 잔액 부분 예약 | 50 단계 | DailyReservationRecorder | - | 0 < 잔액 < 하루 예산 | RESERVE = 남은 잔액, 계획 daily_budget = 그 값 | D |
| B-118 | 잔액 0 예약 | 50 단계 | DailyReservationRecorder | - | 잔액 0(계정 행 없으면 createIfAbsent 로 0 행 생성) | RESERVE 없이 daily_budget=0 계획만 생성 | D |
| B-119 | 한 점주 여러 캠페인 배분 | 50 단계 | DailyReservationRecorder | - | 점주 캠페인 2개 이상(코드상 집행 중 1개 제한 있으나 계약은 다건) | 캠페인 ID 오름차순으로 잔액을 앞에서부터 채움 | D |
| B-120 | 잔액 음수 | 50 단계 balanceOf | DailyReservationRecorder | - | 원장 합계 < 0 | 0 으로 보고 RESERVE_NEGATIVE_BALANCE ERROR, 계속 진행 | D |
| B-121 | 하루 예산 없는 대상 캠페인 | 50 단계 | DailyReservationRecorder.dailyBudgetOf | FAILED | 서빙 대상인데 daily_budget null | IllegalStateException, 그 점주 트랜잭션 롤백, 단계 FAILED | D |
| B-122 | 서빙 대상 1만 건 초과 | 50/60/75/90 단계 findServableOn | CampaignQueryServiceImpl.findServableOn | FAILED | 대상 캠페인 > 10000 | IllegalStateException 으로 해당 단계 FAILED | D |
| B-123 | PAUSED(OWNER) 캠페인 예약 | 50 단계 | findServableOn + confirmStatus | - | PAUSED, pausedReason=OWNER, 기간 내 | 예약과 계획은 생성, 계획은 paused 유지(과금 안 함) | D |
| B-124 | PAUSED(ADMIN) 캠페인 | 50 단계 | findServableOn | - | PAUSED, pausedReason=ADMIN | 서빙 대상 아님, 예약 없음 | D |
| B-125 | 예약 후 계획 상태 확인 | 50 단계 confirmPlans | DailyReservationRecorder.confirmStatus | - | 예약 중 캠페인이 중단/종료로 바뀜 | 캠페인 현재 상태로 paused 맞춤(ACTIVE 만 false), 캠페인 조회에서 빠진 계획은 paused 유지 | D |
| B-126 | 당일 소진 해시 생성 실패 | 50 단계 mirror | SpendHashRebuildService.rebuildAllIfAbsent | - | Valkey DataAccessException | RESERVE_HASH_MIRROR_FAILED WARN, 단계는 SUCCESS(차감 시 계획으로 재구성) | D |
| B-127 | 해제 완료 표시 | 50 단계 날짜별 해제 직후 DailyReleaseMarker.mark | BatchExecutionService.begin/succeed | - | 해당 날짜의 해제가 끝남(오늘 예약의 성공과 무관, 전날은 남은 해제액이 0이어도 표시) | (BILLING_DAILY_RELEASE, 그 날짜) SUCCESS 기록, 01:00 집계의 원천 확정 신호 | 행 날짜는 해제한 날짜(D-1 포함) |
| B-128 | 해제 표시 막힘 | 50 단계 DailyReleaseMarker.mark | DailyReleaseMarker | - | (BILLING_DAILY_RELEASE, 날짜) 가 남의 RUNNING(FAILED 는 다시 열어 SUCCESS 로 닫는다) | BILLING_RELEASE_MARK_BLOCKED WARN 만 남기고 단계는 계속, 그 날짜 집계는 SOURCE_NOT_READY 지속 | D-1 |
| B-129 | 예약 중간 실패 후 재실행 | 50 단계 재실행 | DailyReservationRecorder(insertIfAbsent) | - | 일부 점주만 계획/RESERVE 커밋됨 | 계획 있는 캠페인 건너뛰고 나머지만 배분, 중복 RESERVE 없음 | 같은 D |
| B-437 | 한 점주의 해제나 예약 실패 | 50 단계 | DailyReservationService.reserve | FAILED | 점주 하나의 해제 또는 예약이 예외(락 대기 시간 초과, 하루 예산 없음) | 나머지 점주는 RESERVE 와 계획이 생기고 해시가 만들어짐. 실패한 점주는 RESERVE 와 계획 없음. 해제가 실패했으면 (BILLING_DAILY_RELEASE, D-1) 을 남기지 않음. 단계 FAILED, 60 이후 계속 | D |
| B-130 | 판정 OK | 60 BILLING_FUNDING_JUDGE | FundingJudgementService.judge | - | ACTIVE, 계획 daily_budget >= unit_price | Judgement.OK, 상태 변화 없음 | D |
| B-131 | 판정 NO_POINTS 중단 | 60 단계 | CampaignStatusService.pauseFromFunding | - | ACTIVE, daily_budget < unit_price(잔액 0 또는 부분) | PAUSED(NO_POINTS), status_log(SYSTEM, cause=DAILY), CampaignStatusChangedEvent(servable=false) -> 계획 paused, 후보 PAUSED, 쿠폰 회차 반영. store_campaign_summary(D)도 PAUSED. 가게가 가게 캠페인 정보를 거부하면(할인 대상 메뉴 불일치) ERROR 로그 CAMPAIGN_FUNDING_JUDGEMENT_SKIPPED 를 남기고 그 캠페인만 건너뜀 | D |
| B-132 | 판정 RESUME | 60 단계 | CampaignStatusService.resumeFromFunding | - | PAUSED(NO_POINTS), daily_budget >= unit_price(전날 충전 등) | ACTIVE 로 재개, CampaignStatusChangedEvent(servable=true), store_campaign_summary(D)를 ACTIVE 로 만든다. 가게가 가게 캠페인 정보를 거부하면 B-131 처럼 건너뜀 | D |
| B-133 | NO_POINTS 재판정 유지 | 60 단계 | FundingJudgementService | - | PAUSED(NO_POINTS), daily_budget < unit_price | NO_POINTS 판정, pauseFromFunding 은 이미 목표 상태라 무변경 | D |
| B-134 | 계획 없는 대상 건너뜀 | 60 단계 | FundingJudgementService | - | 대상인데 D 계획 없음(예약 뒤 대상 됨) | BILLING_FUNDING_JUDGE_SKIPPED reason=NO_PLAN, 판정 없음 | D |
| B-135 | PAUSED(OWNER) 판정 제외 | 60 단계 isJudged | FundingJudgementService | - | PAUSED(OWNER) | 판정 대상 아님, 점주 재개 때 별도 판단 | D |
| B-136 | 판정 재실행 멱등 | 60 단계 재실행 | CampaignStatusService(*FromFunding) | - | 이미 판정 반영됨 | 같은 판정 재전송해도 결과 동일, 캠페인별 트랜잭션이라 앞 판정 유지 | 같은 D |
| B-137 | 충전 직후 재개 | fixedDelay PT1M, 재예약 대기 행 선점 | RechargeReservationWorker -> RechargeReservationService.reserve | - | PAUSED(NO_POINTS), 기간 내, D 계획 있음, 충전 후 잔액, 재예약 대기 행 PENDING | RECHARGE_RESERVE 원장(delta), 계획 daily_budget 증가, RechargeReservedEvent 로 그날 ad_candidate 의 reserved_amount, unit_price 를 바로 고치고 그 후보만 알림, newReserved >= unit_price 면 RESUME(cause=RECHARGE) -> ACTIVE, store_campaign_summary(D) ACTIVE, 대기 행 DONE. 가게가 가게 캠페인 정보를 거부하면 B-131 처럼 그 캠페인만 건너뛰고(예약은 남음) 같은 점주의 다른 캠페인은 켜며 대기 행 DONE | D 중 아무 때나(시각 제한 없음), 충전 뒤 1분 주기 |
| B-138 | 충전했으나 여전히 부족 | 충전 커밋 후 | RechargeReservationService | - | newReserved < unit_price | 예약액만 늘리고 PAUSED(NO_POINTS) 유지 | D |
| B-139 | 충전 시 계획 없음 | 충전 커밋 후 | RechargeReservationService | - | 00:00 예약 전 또는 계획 없는 캠페인 | 건너뜀, 다음 00:00 예약이 충전 잔액으로 배분 | D |
| B-140 | 같은 대기 행 재처리 | 선점 만료 뒤 같은 행 재선점 | insertRechargeReserveIfAbsent | - | 같은 paymentId RECHARGE_RESERVE 존재 | 0건 삽입, 잔액 다시 빼지 않음 | D |
| B-141 | 재예약 실패 | 재예약 중 예외 | RechargeReservationWorker | - | 재예약 대기 행 PENDING | 예외 올리지 않음, BILLING_RECHARGE_RESERVE_FAILED WARN, attempt_count+1, 다음 시각 = 1m,2m,5m,10m(이후 10m), 충전은 성공 유지 | D |
| B-432 | 충전한 영업일이 지난 재예약 | fixedDelay PT1M, 재예약 대기 행 선점 | RechargeReservationWorker -> RechargeReservationRetryService | - | 재예약 대기 행 PENDING, 그 행의 business_date < D | 대기 행 EXPIRED, 다음 시각 비움, RECHARGE_RESERVE 원장 없음, 계획 변경 없음, BILLING_RECHARGE_RESERVE_EXPIRED ERROR(fallback=NEXT_DAILY_RESERVE), billing.recharge.reservation 지표 result=expired +1, 충전은 성공 유지. 다음 00:00 예약이 충전 잔액으로 배분 | 충전한 영업일 다음 날 이후(D) |
| B-145 | 후보 적재 SERVABLE | 75 ADSERVING_CANDIDATE_LOAD | CandidateLoadService.load | - | ACTIVE, 가게 좌표 있음 | ad_candidate(D) upsert, state=SERVABLE | D |
| B-146 | 후보 적재 PAUSED | 75 단계 | CandidateLoadService.load | - | PAUSED(OWNER 또는 NO_POINTS) | state=PAUSED 로 적재(피드 미노출) | D |
| B-147 | 가게 없음/메뉴명 없음 | 75 단계 | CandidateLoadService.skip | - | 가게 미등록/좌표 없음, 또는 MENU 할인인데 메뉴 없음 | 해당 캠페인만 건너뜀, adserving_candidate_load_skipped_total{reason=store_missing/menu_missing} 증가 | D |
| B-148 | 적재 중 상태 전이 반영 | 75 단계 reconcile | CandidateLoadService.reconcile | - | 적재 후 statusChangedAt 이 더 늦은 캠페인 | 별도 트랜잭션에서 상태를 SERVABLE/PAUSED 로 갱신 | D |
| B-149 | 7일 지난 후보 삭제 | 75 단계 | deleteByBusinessDateBefore | - | business_date < D-7 후보 | 삭제 | D |
| B-150 | 후보 적재 미실행 영향 | 10~60 중 실패(40 제외) | BatchJobRunner | FAILED | 앞 단계 FAILED | D 후보 없음 -> 당일 광고 후보 없음, 10분 예산 갱신도 할 일 없음, 쿠폰 준비도 영향 | D |
| B-151 | 끝난 찜 정리 | 80 ADSERVING_ENDED_WISHLIST_CLEANUP | WishlistService.deleteExpiredEndedWishes | - | campaign_ended_at < (D-3) 00:00 | 해당 찜 삭제, 그 이후 끝난 찜은 유지 | D, 예: 10/5 실행 -> 10/1 까지 끝난 찜 삭제 |
| B-152 | 찜 정리 재실행 | 80 단계 재실행 | WishlistService | - | 이미 정리됨 | 지울 행 없음, 결과 동일 | 같은 D |
| B-153 | 가게 반경 대상 인원 | 90 ADSERVING_STORE_AUDIENCE | StoreAudienceService.aggregate | - | 서빙 대상 캠페인의 가게, D-7~D-1 feed_visit 위치, 회원 성별/연령대 | 칸 계산 후 StoreAudienceUpdater.overwrite 로 덮어쓰기 | 접속 D-7~D-1 |
| B-154 | 대상 가게 없음 | 90 단계 | StoreAudienceService | - | 서빙 대상 0건 | 0 반환, SUCCESS | D |
| B-155 | 프로필 없는 회원 제외 | 90 단계 | StoreAudienceService.readProfiles | - | gender 또는 ageGroup null | 세지 않음 | D |
| B-156 | 대상 인원 중간 실패 | 90 단계 예외 | StoreAudienceUpdater | FAILED | 일부 가게만 덮어씀 | 앞 가게만 오늘 값, 나머지는 전날 값, 단계 FAILED 후 재실행으로 덮어쓰기 | D |
| B-157 | SCHEDULED 캠페인 자동 시작 | 20 CAMPAIGN_START_SCHEDULED | CampaignDailyTransitionService.startScheduled -> CampaignStatusService.activate(id, D) | - | SCHEDULED, startDate <= D <= endDate(전날 묶음이 빠져 startDate < D 인 것도 포함) | 캠페인마다 행 잠금 트랜잭션: ACTIVE, status_log(SCHEDULED -> ACTIVE, SYSTEM), store_campaign_summary(D, ACTIVE) upsert. CampaignStatusChangedEvent 는 내지 않음. 같은 묶음 50 예약, 75 적재, 03:00 COUPON_PREPARE 대상이 됨 | startDate<=D |
| B-158 | 기간 끝난 캠페인 자동 종료 | 10 CAMPAIGN_END_EXPIRED | CampaignDailyTransitionService.endExpired -> CampaignStatusService.end(id, SYSTEM, D) | - | ACTIVE, endDate < D | 캠페인마다 행 잠금 트랜잭션: ENDED, paused_reason/pending_daily_budget 비움, status_log(SYSTEM), store_campaign_summary(D, ENDED) upsert, CampaignStatusChangedEvent(servable=false) + CampaignEndedEvent 발행 | endDate < D |
| B-402 | 중단 캠페인도 기간 끝나면 종료 | 10 단계 | CampaignRepository.findIdsToEnd | - | PAUSED(OWNER/ADMIN/NO_POINTS), endDate < D | ACTIVE 와 같이 ENDED, paused_reason 비움 | endDate < D |
| B-403 | 캠페인 단계 할 일 없음 | 10/20/35 단계 | endExpired, startScheduled, applyPendingDailyBudgets | - | 기간 끝난 ACTIVE/PAUSED, 시작일 된 SCHEDULED, 예약값 있는 ACTIVE 모두 없음(endDate=D 인 마지막 날 캠페인은 종료 대상 아님) | 0 반환, 단계 SUCCESS, 다음 단계 진행 | D |
| B-404 | 종료 연쇄 반영 | 10 단계 end 의 동기 리스너(같은 트랜잭션) | CampaignEventListener, CampaignEndedListener, CandidateStatusChangedListener, CampaignStatusChangedListener | - | 끝나는 캠페인의 지난 coupon_event, 찜 | 그 캠페인 coupon_event 전부 ENDED, wishlist campaign_ended_at=종료 시각(80 단계는 3일 지난 것만 삭제), D 후보와 D 계획이 아직 없어 adserving_status_candidate_missing_total 증가, 계획 무변경 | D 00:00 |
| B-405 | 종료 데이터 오류 건너뜀 | 10 단계 | CampaignDailyTransitionService.endExpired | CAMPAIGN_DAILY_END_SKIPPED 로그 | MENU 할인인데 target_menu_id 가 그 가게 메뉴 아님(가게 캠페인 정보 갱신이 IllegalArgumentException), 또는 캠페인 행 없음 | 그 캠페인 트랜잭션 롤백, ACTIVE/PAUSED 로 남음, ERROR 로그 reason=DATA_ERROR, 단계 SUCCESS, 다음 00:00 에 다시 시도 | D |
| B-406 | 종료 개별 실패 | 10 단계 | CampaignDailyTransitionService.failPartiallyIfAny | FAILED | 한 캠페인 전이 중 RuntimeException(락 대기 시간 초과, 상태 충돌 등. DB 에 닿지 못한 실패는 뺌) | CAMPAIGN_DAILY_END_FAILED ERROR, 나머지 캠페인은 처리, 끝에 PartialStepFailureException "campaign daily transition failed: step=END_EXPIRED ..." 으로 단계 FAILED. 원인이 일시적 오류면 먼저 자동 재실행, 묶음 FAILED, 20 이후는 실행 | D |
| B-407 | 종료 재실행 멱등 | 10 단계 재실행(:retry, 이어받기) | findIdsToEnd, CampaignStatusService.end | - | 앞 실행이 일부 캠페인을 ENDED 로 바꿈 | ENDED 는 조회에서 빠지고 end 도 ENDED 면 무변경, 남은 캠페인만 종료 | 같은 D |
| B-408 | 시작 시 같은 가게 기존 ACTIVE 종료 | 20 단계 | CampaignRepository.findOtherActiveIdsByStoreId -> end(SYSTEM) -> activate | - | 같은 가게에 다른 ACTIVE 캠페인 + 시작일 된 SCHEDULED | 기존 ACTIVE 를 먼저 ENDED(B-158 과 같은 연쇄), 그 뒤 새 캠페인 ACTIVE. 두 전이는 다른 트랜잭션. 같은 가게 PAUSED 캠페인은 끝내지 않음 | startDate<=D |
| B-409 | 기간 지난 SCHEDULED 종료 | 10 단계 | findScheduledIdsToEnd, CampaignStatusService.endExpiredScheduled | - | SCHEDULED, endDate < D | 시작 대상(endDate >= D 조건)에는 들지 않고 종료 단계가 ENDED 로 바꾼다. 상태 로그(SYSTEM)만 남고 이벤트와 가게 캠페인 정보는 없음. 그 사이 취소돼 DRAFT 가 됐거나 기간을 고쳐 다시 예약했으면 건너뜀 | endDate < D |
| B-410 | 시작 데이터 오류 건너뜀 | 20 단계 | CampaignDailyTransitionService.startScheduled | CAMPAIGN_DAILY_START_SKIPPED 로그 | MENU 할인 메뉴가 그 가게 메뉴 아님 | activate 트랜잭션 롤백, SCHEDULED 유지, ERROR reason=DATA_ERROR, 단계 SUCCESS. 앞서 끝낸 같은 가게 ACTIVE 는 ENDED 로 남아 그 가게 진행 캠페인 없음, 다음 00:00 에 다시 시도 | D |
| B-411 | 시작 개별 실패 | 20 단계 | CampaignDailyTransitionService.failPartiallyIfAny | FAILED | 전이 중 락 대기 시간 초과, 또는 조회 뒤 점주 취소가 먼저 커밋돼 activate 가 DRAFT 를 보고 IllegalStateException | CAMPAIGN_DAILY_START_FAILED ERROR, 나머지 처리 후 PartialStepFailureException step=START_SCHEDULED 로 단계 FAILED, 묶음 FAILED, 30 이후는 실행. 기존 ACTIVE 만 끝난 채로 남을 수 있음 | D |
| B-412 | 시작 재실행 멱등 | 20 단계 재실행 | findToStart, CampaignStatusService.activate | - | 앞 실행이 일부를 ACTIVE 로 바꿈, 또는 기존 ACTIVE 만 끝나고 실패 | 이미 ACTIVE 는 조회에서 빠지고 activate 도 null 반환(로그 없음), 남은 SCHEDULED 만 시작, 취소돼 DRAFT 가 된 것은 대상 아님 | 같은 D |
| B-413 | 가게 캠페인 정보 새 영업일 생성 | 30 CAMPAIGN_STORE_SUMMARY | CampaignStoreSummaryService.prepare -> StoreCampaignSummaryUpdater.updateAll | - | ACTIVE, endDate >= D(10, 20 단계 반영 뒤) | 한 트랜잭션에서 id 순 500건씩 store_campaign_summary(D, 캠페인) upsert, 방금 시작한 캠페인 포함, 방금 끝난 캠페인 제외 | D 00:00 |
| B-414 | 중단 캠페인의 가게 캠페인 정보 미생성 | 30 단계 | CampaignRepository.findActiveSummaryRowsAfter | - | PAUSED(OWNER/ADMIN/NO_POINTS) | D 행 만들지 않음(전날 행만 남음), 재개 때 CampaignStatusService.resume 이 그날 가게 캠페인 정보를 씀 | D |
| B-415 | 가게 캠페인 정보 데이터 오류 건너뜀 | 30 단계 | CampaignStoreSummaryService.prepare, StoreCampaignSummaryUpdaterImpl.updateAll | CAMPAIGN_DAILY_SUMMARY_SKIPPED 로그 | ACTIVE 캠페인 1건이 MENU 할인 메뉴 불일치 또는 할인 값/사용 시간 검증 실패 | 그 청크가 IllegalArgumentException 으로 되돌아간 뒤 캠페인 한 건씩 다시 저장. 오류 난 캠페인만 ERROR 로그 reason=DATA_ERROR 를 남기고 가게 캠페인 정보 없이 건너뜀, 나머지 캠페인의 가게 캠페인 정보는 저장, 단계 SUCCESS, 35 이후(정산, 후보 적재) 정상 실행. 10, 20 단계와 같은 규칙 | D |
| B-416 | 가게 캠페인 정보 재실행 멱등 | 30 단계 재실행 | store_campaign_summary upsert | - | 같은 D 의 가게 캠페인 정보가 이미 있음 | (영업일, 캠페인) 기준 덮어쓰기, 중복 행 없음 | 같은 D |
| B-417 | 하루 예산 변경 적용 | 35 CAMPAIGN_APPLY_PENDING_BUDGET | CampaignDailyTransitionService.applyPendingDailyBudgets -> CampaignStatusService.applyPendingDailyBudget | - | ACTIVE, pending_daily_budget 있음(PATCH /v1/owner/campaigns/{campaignId} 로 예약) | 행 잠금 후 daily_budget=예약값, pending_daily_budget 비움, 같은 묶음 50 단계가 새 하루 예산으로 RESERVE | D 00:00 |
| B-418 | 중단 캠페인 예약값 유지 | 35 단계 | findIdsWithPendingDailyBudget, Campaign.applyPendingDailyBudget | - | PAUSED 이고 pending_daily_budget 있음(목록 조회 뒤 PAUSED/ENDED 로 바뀐 것 포함) | 적용 안 함, 예약값 유지, 재개 뒤 다음 00:00 에 적용(ENDED 는 종료 때 예약값 삭제) | D |
| B-419 | 예산 적용 개별 실패 | 35 단계 | CampaignDailyTransitionService.applyPendingDailyBudgets | FAILED | 적용 중 RuntimeException(캠페인 행 없음 포함, 이 단계는 데이터 오류도 건너뛰지 않음) | CAMPAIGN_DAILY_BUDGET_APPLY_FAILED ERROR, 나머지 적용 후 IllegalStateException step=APPLY_PENDING_BUDGET 으로 단계 FAILED(원인이 일시적 오류면 먼저 자동 재실행), 묶음 FAILED, 40 이후 미실행 | D |
| B-420 | 예산 적용 재실행 멱등 | 35 단계 재실행 | Campaign.applyPendingDailyBudget | - | 앞 실행이 일부 적용함 | 적용된 캠페인은 예약값이 없어 조회에서 빠짐, 남은 것만 적용 | 같은 D |
| B-421 | 후보 적재 끝 예산 반영 | 75 단계 마지막 | LoadDailyCandidateJob.run -> CandidateBudgetService.refresh(D) | - | D 후보 적재됨, D 계획 있음 | ad_candidate reserved_amount, unit_price 를 정산 값으로 채움, 계획 없는 후보는 0. 정산 조회 실패면 ADSERVING_BUDGET_REFRESH_FAILED WARN, adserving_budget_unavailable_total 증가, 값 유지, 단계 SUCCESS(10분 작업이 다시 채움) | D 00:00 |

## 01:00 집계

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-159 | 정기 집계 정상 | cron 0 0 1 (Asia/Seoul) | DailyAggregationJob.run -> DailyAggregationRunner.runAll | SUCCEEDED | (BILLING_DAILY_RELEASE, T-1) SUCCESS | 날짜별 (DAILY_AGGREGATION, 날짜) claim 후 단계 100~900 collect, 한 트랜잭션에서 publish + succeed(행 수) + pending 삭제 | 실행일 T, 대상 T-1, T-2, pending |
| B-160 | 대상 날짜 구성 | runAll targetDates | DailyAggregationRunner.targetDates | - | aggregation_pending_date 에 과거 날짜, 또는 원천 확정(BILLING_DAILY_RELEASE SUCCESS)인데 집계(DAILY_AGGREGATION)가 SUCCESS 가 아닌 과거 날짜 | 오래된 날짜부터 pending + 미집계 확정 날짜 + T-1 + T-2, T 이후와 13개월 밖 제외 | T 01:00 |
| B-161 | 보존 기간 밖 pending 삭제 | targetDates | pending.removeBefore | - | pending 날짜 < T-13개월 | pending 에서 삭제, 집계 안 함 | T |
| B-162 | 원천 미확정 | runDate | DailyAggregationRunner.sourceConfirmed | SOURCE_NOT_READY | (BILLING_DAILY_RELEASE, 날짜) SUCCESS 없음(T 00:00 묶음 40/50 실패 등) | pending(SOURCE_NOT_READY) 기록, 실행 행 안 만듦, 다음 01:00 재시도 | 날짜=T-1 |
| B-163 | 다른 서버가 집계 중 | acquire | DailyAggregationRunner.acquire | BUSY | (DAILY_AGGREGATION, 날짜) RUNNING | 건너뜀 | T 01:00 |
| B-164 | 이미 성공한 날짜 재집계 | acquire SUCCESS | BatchRerunner.rerun(restartFinished) | SUCCEEDED | T-2 가 어제 SUCCESS | RUNNING 으로 되돌려(attemptNo+1) 다시 집계해 덮어씀 | 날짜=T-2 |
| B-165 | 실패한 날짜 재집계 | acquire FAILED | BatchExecutionService.retry(restartFailed) | SUCCEEDED 또는 FAILED | pending(FAILED) 날짜 | RUNNING 으로 되돌려 다시 집계 | pending 날짜 |
| B-166 | 일시적 오류 재시도 | attemptOnce 예외(교착, 락 대기, 연결, Timeout) | shouldRetry -> recordRetry -> backoff | - | retry_count < 2 | 30초, 1분 대기 후 모으기부터 재시작(대기 중 커넥션 미보유) | T 01:00 |
| B-167 | 재시도 소진 | 3번째 일시적 실패 | DailyAggregationRunner.fail | FAILED | retry_count = 2 | 행 FAILED(TRANSIENT_EXHAUSTED 로그), pending(FAILED) | T |
| B-168 | 비일시적 오류 | collect/publish 예외 | DailyAggregationRunner.fail | FAILED | 데이터/제약 오류 | 바로 FAILED(SYSTEM_ERROR), pending(FAILED), 다른 날짜는 계속 | T |
| B-169 | 집계 중 임대 상실 | 단계마다 leaseHeld | DailyAggregationRunner.leaseHeld | LEASE_LOST | 다른 서버가 이어받음 | 공개 없이 중단, 결과는 이어받은 쪽 판정 | 실행 중 |
| B-170 | 세대 불일치 | inAttempt assertCurrentAttempt | BatchAttemptGuard | LEASE_LOST | 행 attemptNo 또는 소유자 변경 | 공개 트랜잭션 롤백, 아무것도 쓰지 않음 | 실행 중 |
| B-171 | 예상 못한 예외 | runGuarded | DailyAggregationRunner | FAILED | runDate 자체 예외 | ERROR 로그, pending(FAILED), 다음 날짜 진행 | T |
| B-172 | 세대 읽기 실패 | acquire 직후 재조회 실패 | DailyAggregationRunner.abandon | FAILED | 점유 성공 후 조회 예외 | 행 FAILED, pending(FAILED) | T |
| B-173 | 정정 날짜 기록 | 100 SettlementMetricsStep | rememberCorrectionDates | ADJUSTED | 그날 원장에 다른 영업일 대상 정정(ADJUST) | 그 날짜를 pending(ADJUSTED)로 남겨 다음 01:00 재집계(자기 날짜, 오늘 이후, 보존 밖 제외) | T |
| B-174 | 정산 정합성 위반 | 900 SettlementConsistencyStep | V-2, V-3, V-7 검사 | - | DEDUCT > RESERVE, RELEASE != RESERVE - DEDUCT 등 | 집계 실패시키지 않고 analytics_consistency_violations{check} 지표와 로그만 | T |
| B-175 | 이어받은 집계 | takeOverStale -> resume(STANDALONE) | DailyAggregationJob.run(date, attemptNo) -> runner.aggregate | SUCCEEDED 등 | (DAILY_AGGREGATION, 날짜) RUNNING, 2분 넘게 갱신 없음 | 넘겨받은 세대로 그 날짜만 집계, 집계가 행을 건수와 함께 닫고 BatchJobRunner 의 succeedAttempt 는 무시됨 | 1분 주기 스캔 |

## 01:30 PG 대조

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-176 | PG 대조 정상(일치) | cron 0 30 1 (Asia/Seoul) -> claim(BILLING_PG_VS_CHARGE_RECON, D) | PgChargeReconciliationScheduler.reconcile | - | D-1 생성, pg_tid 있는 결제, PG APPROVED 금액 = 우리 APPROVED 금액, CHARGE 원장 있음 | 기록 없음, 행 SUCCESS | 실행일 D, 대상 [D-1 00:00, min(D 00:00, now-5분)) |
| B-177 | 대상 결제 없음 | 01:30 | PgChargeReconciliationService | - | D-1 결제 0건 또는 모두 pg_tid 없음 | 0 반환, SUCCESS | D 01:30 |
| B-178 | 다른 서버가 점유 | 01:30 claim 실패 | PgChargeReconciliationScheduler | - | 같은 행 RUNNING/SUCCESS/FAILED 존재 | BILLING_PG_RECON_SKIPPED reason=ALREADY_CLAIMED, 실행 안 함 | D 01:30 |
| B-179 | 빠진 CHARGE 자동 복구 | 01:30 | PgChargeMismatchRecorder.recordMissingCharge | PG_VS_CHARGE, LEDGER_CORRECTION | 양쪽 APPROVED 같은 금액, 원장 CHARGE 없음 | CHARGE(source=RECONCILIATION) 기록 + 해결된(LEDGER_CORRECTION) 불일치 행, recovered 지표 | D-1 |
| B-180 | 우리만 승인 | 01:30 | recordMismatch | PG_VS_CHARGE | payment APPROVED, PG CANCELED 또는 FAILED | 미해결 불일치(expected=우리 금액, actual=0), 자동 복구 없음 | D-1 |
| B-181 | PG 만 승인 | 01:30 | recordMismatch | PG_VS_CHARGE | payment UNKNOWN/REQUESTED/FAILED/CANCELLED, PG APPROVED | 미해결 불일치(expected=0, actual=PG 금액) | D-1 |
| B-182 | 금액 불일치 | 01:30 | recordMismatch | PG_VS_CHARGE | 양쪽 APPROVED, 금액 다름 | 미해결 불일치 | D-1 |
| B-183 | 양쪽 미승인 | 01:30 | reconcileOne | - | payment 미승인, PG CANCELED/FAILED | 0 = 0 이라 기록 없음 | D-1 |
| B-184 | PG PENDING | 01:30 | reconcileOne | - | PG 조회 결과 PENDING | 재검증 대기 행(pg_charge_reconciliation_pending)으로 남기고 다음 실행이 다시 조회 | D-1 |
| B-185 | PG 조회 실패 | 01:30 inquireWithRetry | PaymentGateway.inquireByPaymentKey | - | PgNotSentException/PgUnknownException 2회 | 1회 재시도 후 포기, inquiry_failed 지표, 불일치로 기록 안 함, 재검증 대기 행으로 남김 | D-1 |
| B-186 | 건별 예외(기록 실패, PG 응답 주문번호 불일치) | 01:30 | PgChargeReconciliationService | - | 한 결제 기록 중 RuntimeException, 또는 PG 응답의 주문번호가 결제와 다름 | error 지표와 ERROR 로그 후 그 결제를 재검증 대기 행으로 남기고 다음 결제 계속, 보정하지 않음, 작업은 SUCCESS | D-1 |
| B-187 | 시각 직전 결제 | 01:30 | to = D 00:00 | - | D-1 23:55 이후 생성된 결제 | 워터마크 없이 D-1 전체를 조회, PG 상태가 확정 전이면 재검증 대기 | D |
| B-188 | 대조 재실행 멱등 | 이어받기/수동 재실행 | uk_point_ledger_payment_entry, insert...IfAbsent | - | 이미 보정/기록된 결제 | 중복 CHARGE, 중복 불일치 없음 | 같은 D |
| B-189 | 정기 실행 중 예외 | reconcile 예외 | executions.fail | FAILED | 결제 목록 조회 등 서비스 전체 예외 | 자동 재시도 없이 바로 FAILED + 알림, 예외 재던짐 | D 01:30 |
| B-190 | 이어받은 PG 대조 | takeOverStale -> resume(STANDALONE) | PgChargeReconciliationScheduler.run | - | 행 RUNNING, 2분 넘게 갱신 없음 | 다른 서버가 다시 돌림(일시적 오류면 자동 재시도 2회), 세대 맞을 때만 닫음 | 1분 주기 |

## 02:00

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-191 | 광고 로그 보존 정상 삭제 | cron 0 0 2 (Asia/Seoul), claim(ADSERVING_LOG_RETENTION, D) 성공 | ADSERVING_LOG_RETENTION | - | feed_visit_daily business_date < D-7, swipe_log < D-30, serve_log와 impression_log < D-13개월 행 존재 | 네 테이블을 1,000행씩 따로 커밋해 삭제, 합계를 processed_count 로 SUCCESS | 매일 02:00 |
| B-192 | 광고 로그 보존 경계 유지 | 같은 실행 | ADSERVING_LOG_RETENTION | - | feed_visit_daily D-7, swipe_log D-30, serve_log/impression_log D-13개월 같은 날 행 | 경계 날짜 행은 남음(strict <) | 02:00 |
| B-193 | 광고 로그 삭제 대상 없음 | 같은 실행 | ADSERVING_LOG_RETENTION | - | 기준보다 오래된 행 없음 | 삭제 0건, SUCCESS processed_count=0 | 02:00 |
| B-194 | 광고 로그 같은 날 재실행 | 두 번째 서버 또는 재기동 후 같은 D 로 cron | ADSERVING_LOG_RETENTION | ALREADY_CLAIMED 로그 | (ADSERVING_LOG_RETENTION, D) 행이 RUNNING(남의 것)/SUCCESS/FAILED | claim false -> 건너뜀, 행 변화 없음 | 02:00 |
| B-195 | 광고 로그 삭제 중 DB 오류 | 중간 테이블에서 예외 | ADSERVING_LOG_RETENTION | FAILED(failure_reason 500자) | 삭제 중 DB 오류 | 남은 테이블 건너뜀, 이미 커밋한 청크는 유지, FAILED 기록 후 알림, 예외 재던짐(스케줄러 경로 자동 재시도 없음) | 02:00 |
| B-196 | 광고 로그 실패 후 수동 재실행 | POST /v1/admin/batch-executions/ADSERVING_LOG_RETENTION/{D}:retry | ADSERVING_LOG_RETENTION | - | 행 FAILED | RUNNING 으로 되돌린 뒤 runCounting -> 남은 행만 삭제, 건수로 SUCCESS | 아무 때나 |
| B-197 | 쿠폰 정합성 검증 정상(불일치 없음) | cron 0 0 2, claim(COUPON_VERIFY, D-1) | COUPON_VERIFY | - | 어제 영업일 coupon_event, coupon_inventory, member_coupon 모두 일치 | REPEATABLE_READ 한 스냅샷에서 조회, 원본 수정 없음, SUCCESS processed_count=0 | 02:00, 대상일은 D-1 |
| B-198 | 검증 INVENTORY_COUNT | 같은 실행 | COUPON_VERIFY | INVENTORY_COUNT | 회차 issue_quantity <> 재고 행 수 | COUPON_CONSISTENCY_MISMATCH ERROR 로그, 불일치 수 가산 | 02:00 |
| B-199 | 검증 INVENTORY_FIRST / INVENTORY_LAST | 같은 실행 | COUPON_VERIFY | INVENTORY_FIRST, INVENTORY_LAST | 재고 sequence_no 최소가 1 아님 또는 최대가 issue_quantity 아님 | 각 회차 ERROR 로그 | 02:00 |
| B-200 | 검증 ISSUED_INVENTORY | 같은 실행 | COUPON_VERIFY | ISSUED_INVENTORY | 재고 ISSUED 인데 같은 coupon_code 회원 쿠폰 없음 또는 회차 다름 | ERROR 로그 | 02:00 |
| B-201 | 검증 ISSUED_COUPON | 같은 실행 | COUPON_VERIFY | ISSUED_COUPON | 회원 쿠폰의 재고가 없거나 ISSUED 아님 또는 회차 다름 | ERROR 로그 | 02:00 |
| B-202 | 검증 DAILY_COUNTER | 같은 실행 | COUPON_VERIFY | DAILY_COUNTER | coupon_daily_limit(D-1).issued_count <> D-1 created_at 기준 REMOVED 제외 발급 수, 또는 한도 행 없음 | ERROR 로그 | 02:00 |
| B-203 | 검증 USAGE_HISTORY / USAGE_STORE | 같은 실행 | COUPON_VERIFY | USAGE_HISTORY, USAGE_STORE | USED 인데 사용 이력 수 <> 1, 미사용인데 이력 있음, 이력 store_id <> 회차 store_id | ERROR 로그 | 02:00 |
| B-204 | 검증 COUPON_START_TIME / INVENTORY_TIME | 같은 실행 | COUPON_VERIFY | COUPON_START_TIME, INVENTORY_TIME | 회원 쿠폰 또는 재고의 usable_start_at/usable_end_at 이 회차와 다름 | ERROR 로그 | 02:00 |
| B-205 | 검증 STORE_EVENT_COUNT | 같은 실행 | COUPON_VERIFY | STORE_EVENT_COUNT | 같은 영업일 한 매장에 회차 2개 이상 | ERROR 로그 | 02:00 |
| B-206 | 검증 EXPIRATION_STATUS | 같은 실행 | COUPON_VERIFY | EXPIRATION_STATUS | ISSUED 인데 usable_end_at <= 검사 시각, 또는 EXPIRED 인데 usable_end_at > 검사 시각 | ERROR 로그 | 02:00 |
| B-207 | 검증 불일치 1,000건 초과 | 같은 실행 | COUPON_VERIFY | - | 불일치 1,000건 이상 | (유형, 대상 ID) 커서로 페이지를 이어 읽어 중복 없이 모두 출력, SUMMARY 로그, processed_count=불일치 수, 상태는 SUCCESS | 02:00 |
| B-208 | 검증 일시 실패 후 자동 재시도 | 조회 중 예외 | COUPON_VERIFY | retry_count 1~2 | DB 오류 | 모든 RuntimeException 을 30초, 1분 뒤 최대 2회 재시도, 성공하면 SUCCESS | 02:00 이후 |
| B-209 | 검증 재시도 소진 | 3회 연속 예외 | COUPON_VERIFY | FAILED | 계속 오류 | failAttempt 로 FAILED 후 알림, COUPON_BATCH_FAILED 로그, 작업과 영업일만 담은 예외를 다시 던져 SCHEDULER_FAILED 와 실패 지표로 남김. 다음 생존 신호에 batch_execution_failed{job_name=COUPON_VERIFY} = 1 | 02:00 이후 |

## 03:00

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-210 | 카카오 unlink 재시도 성공 | cron 0 0 3, claim(MEMBER_KAKAO_UNLINK_RETRY, D) | MEMBER_KAKAO_UNLINK_RETRY | - | kakao_unlink_failure resolved=false, processing=false, 회원 WITHDRAWN | 행 잠금 후 processing=true, 카카오 unlink 성공 -> 행 삭제, KAKAO_UNLINK_RETRY_SUCCESS, 작업 SUCCESS | 매일 03:00 |
| B-211 | unlink 대상 없음 | 같은 실행 | MEMBER_KAKAO_UNLINK_RETRY | - | 미해결 행 없음 | 호출 없음, SUCCESS | 03:00 |
| B-212 | unlink 일시 실패(횟수 증가) | unlink 가 5xx, 429, 401, 403, 타임아웃 | MEMBER_KAKAO_UNLINK_RETRY | KAKAO_UNLINK_RETRY_FAILED | attempt_count 0~3 | processing=false, attempt_count+1, 다음 날 다시 대상 | 03:00 |
| B-213 | unlink 한도 소진 EXHAUSTED | 일시 실패로 attempt_count 가 5 도달 | MEMBER_KAKAO_UNLINK_RETRY | EXHAUSTED | attempt_count=4 | resolved=true, stop_reason=EXHAUSTED, ERROR 로그, 이후 후보에서 빠짐 | 03:00 |
| B-214 | unlink 영구 거부 REJECTED | 카카오 400 또는 404 | MEMBER_KAKAO_UNLINK_RETRY | REJECTED | 미해결 행 | attempt_count 유지, resolved=true, stop_reason=REJECTED | 03:00 |
| B-215 | 서킷 열림 | CallNotPermittedException | MEMBER_KAKAO_UNLINK_RETRY | CIRCUIT_OPEN 로그 | 카카오 서킷 OPEN | processing 해제만, attempt_count 유지, 다음 날 재시도 | 03:00 |
| B-216 | 재가입으로 재활성된 회원 | 호출 직전 재확인 | MEMBER_KAKAO_UNLINK_RETRY | DISCARDED_REACTIVATED 로그 | 회원 상태가 WITHDRAWN 아님 | 카카오 호출 없이 행 삭제 | 03:00 |
| B-217 | 이미 선점 또는 해결된 행 | 재확인 | MEMBER_KAKAO_UNLINK_RETRY | - | resolved=true 또는 processing=true | 건너뜀 | 03:00 |
| B-218 | 성공 후 행 삭제 실패 | markSucceeded DB 오류 | MEMBER_KAKAO_UNLINK_RETRY | KAKAO_UNLINK_RETRY_CLEANUP_FAILED | unlink 성공 | 행이 processing=true 로 남아 자동 재호출 안 됨(운영 해제 필요), 다음 행 계속, 작업 SUCCESS | 03:00 |
| B-219 | 실패 기록 자체 실패 | markFailed DB 오류 | MEMBER_KAKAO_UNLINK_RETRY | KAKAO_UNLINK_RETRY_MARK_FAILED | 호출 실패 | 그 행만 멈추고 다음 행 계속, processing 남음 | 03:00 |
| B-220 | 한 번에 100건 상한 | 같은 실행 | MEMBER_KAKAO_UNLINK_RETRY | - | 미해결 행 100건 초과 | created_at 오래된 순 100건만 처리, 나머지는 다음 날 | 03:00 |
| B-221 | unlink 같은 날 재실행 | 같은 D 로 다시 cron | MEMBER_KAKAO_UNLINK_RETRY | ALREADY_CLAIMED 로그 | 행 존재 | 건너뜀 | 03:00 |
| B-222 | unlink 후보 조회 실패 | loadPending 예외 | MEMBER_KAKAO_UNLINK_RETRY | FAILED | DB 오류 | FAILED 후 알림, 예외 재던짐, 자동 재시도 없음(수동 :retry) | 03:00 |
| B-223 | 쿠폰 회차 준비 정상 | cron 0 */10 3-9, CAMPAIGN_START_SCHEDULED(D) SUCCESS 확인 뒤 claim(COUPON_PREPARE, D) | COUPON_PREPARE | - | campaign start_date <= D <= end_date, ACTIVE 또는 PAUSED(OWNER/NO_POINTS) | 캠페인마다 한 트랜잭션: 캠페인 FOR UPDATE, coupon_event(D) 생성, 재고 issue_quantity 개 AVAILABLE(sequence 1..N, UUID 코드) 생성, processed_count=생성 회차 수 | 매일 03:00 |
| B-224 | 준비 회차 상태 ACTIVE / PAUSED | 같은 실행 | COUPON_PREPARE | - | 잠근 캠페인 ACTIVE / PAUSED | 회차 status ACTIVE / PAUSED, statusChangedAt=캠페인 값 | 03:00 |
| B-225 | 준비 MENU 할인 스냅샷 | 같은 실행 | COUPON_PREPARE | - | discount_target_type=MENU, 메뉴가 같은 매장 | 메뉴명, 가격, 할인가 스냅샷 저장 | 03:00 |
| B-226 | 준비 건너뜀(이미 회차 있음) | 재시도 또는 재실행 | COUPON_PREPARE | - | (campaign, D) 회차 존재 | 0 반환, 중복 생성 없음 | 03:00 |
| B-227 | 준비 건너뜀(상태 변경) | 잠금 후 재확인 | COUPON_PREPARE | - | 조회 뒤 ENDED/CANCELLED 등으로 바뀜 또는 기간 밖 | 0 반환 | 03:00 |
| B-228 | 준비 대상 제외 PAUSED(ADMIN) | 후보 조회 | COUPON_PREPARE | - | PAUSED, paused_reason=ADMIN | findServableOn 에서 빠져 회차 없음 | 03:00 |
| B-229 | 준비 대상 없음 | 같은 실행 | COUPON_PREPARE | - | 기간 안 캠페인 없음 | SUCCESS processed_count=0 | 03:00 |
| B-230 | 준비 데이터 오류 | 매장 없음, 메뉴 없음, 메뉴 매장 불일치, 스냅샷 검증 실패 | COUPON_PREPARE | IllegalStateException/IllegalArgumentException | 잘못된 캠페인 1건 | 그 캠페인 트랜잭션 롤백, 앞 회차는 커밋 유지, 30초/1분 뒤 전체 재시도 2회(완료 회차 건너뜀), 계속 실패하면 FAILED | 03:00 |
| B-231 | 준비 후보 10,000건 초과 | 후보 조회 | COUPON_PREPARE | IllegalStateException | servable 캠페인 10,001건 이상 | 재시도 후 FAILED | 03:00 |
| B-438 | 준비가 캠페인 시작을 기다림 | cron 0 */10 3-9, 09:00 전 | COUPON_PREPARE | COUPON_PREPARE_WAITING 로그 | CAMPAIGN_START_SCHEDULED(D) 가 SUCCESS 아님(묶음 실패, 늦은 시작) | claim 안 함, 회차 없음. 시작 단계가 성공한 뒤 첫 주기에 claim 하고 B-223 대로 준비 | 03:00 ~ 08:50 |
| B-439 | 준비가 캠페인 시작 없이 돎 | 09:00 이후 첫 주기 | COUPON_PREPARE | COUPON_PREPARE_WITHOUT_CAMPAIGN_START 경고 로그 | CAMPAIGN_START_SCHEDULED(D) 가 여전히 SUCCESS 아님 | claim 뒤 B-223 대로 준비, 그때 ACTIVE/PAUSED 인 캠페인만 회차 생성. 뒤에 시작한 캠페인은 그날 회차 없음 | 09:00 이후 |
| B-232 | 준비 세대 불일치 | 다른 서버가 이어받은 뒤 낡은 시도 | COUPON_PREPARE | attempt no longer current | owner 또는 attempt_no 변경 | assertCurrentAttempt 예외로 그 트랜잭션 롤백, 낡은 시도는 행을 닫지 못함 | 03:00 |

## 04:00

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-233 | 이벤트 로그 보존 정상 삭제 | cron 0 0 4, claim(EVENT_LOG_RETENTION, D) | EVENT_LOG_RETENTION | - | event_log occurred_at < (D - 13개월) 00:00 | 1,000행씩 커밋, 청크 사이 100ms 대기, 합계로 SUCCESS | 매일 04:00 |
| B-234 | 이벤트 로그 대상 없음 | 같은 실행 | EVENT_LOG_RETENTION | - | 기준 이전 행 없음 | SUCCESS processed_count=0 | 04:00 |
| B-235 | 이벤트 로그 경계 | 같은 실행 | EVENT_LOG_RETENTION | - | occurred_at = 기준 시각 정확히 | 남음(strict <) | 04:00 |
| B-236 | 이벤트 로그 중단 | 청크 대기 중 인터럽트 | EVENT_LOG_RETENTION | FAILED | 대량 행 | IllegalStateException -> FAILED, 지운 청크는 유지, 다음 실행이 이어서 삭제 | 04:00 |
| B-237 | 이벤트 로그 같은 날 재실행 | 같은 D cron | EVENT_LOG_RETENTION | ALREADY_CLAIMED 로그 | 행 존재 | 건너뜀 | 04:00 |

## 쿠폰 시각 작업

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-242 | 발급 오픈 이벤트 발행 | cron 0 0 11, claim(COUPON_OPEN, D) | COUPON_OPEN | - | coupon_event(D) status=ACTIVE | 회차마다 잠금 후 CouponIssueOpenedEvent(id "coupon-issue-opened:{id}", 발생 D 11:00) 발행 -> 분석 ISSUE_OPEN 기록, processed_count=발행 수. 회차 상태는 바꾸지 않음 | 11:00 <= now < 14:00 |
| B-243 | 오픈 건너뜀(비활성 회차) | 같은 실행 | COUPON_OPEN | - | 회차 PAUSED/SCHEDULED/ENDED | 이벤트 없음, 0 가산 | 11:00 |
| B-244 | 오픈 늦은 재실행 | 이어받기 또는 :retry 로 14:00 이후 또는 다른 날 실행 | COUPON_OPEN | - | 행 FAILED 후 재실행 | 모든 회차 0, SUCCESS processed_count=0(오픈 이벤트 누락) | now >= 14:00 또는 date <> 오늘 |
| B-245 | 오픈 재시도 중복 이벤트 | 일부 회차 처리 후 예외로 재시도 | COUPON_OPEN | retry_count | 회차 다수 | 같은 이벤트 ID, 발생 시각으로 재발행, 분석이 멱등키로 중복 제거 | 11:00~14:00 |
| B-246 | 발급 마감 기록 | cron 0 0 14, claim(COUPON_CLOSE, D) | COUPON_CLOSE | - | coupon_event(D) n건 | 상태 변경 없이 COUPON_ISSUE_CLOSED 로그, processed_count=회차 수 | now >= 14:00 |
| B-247 | 마감 회차 없음 | 같은 실행 | COUPON_CLOSE | - | 회차 0건 | SUCCESS processed_count=0 | 14:00 |
| B-248 | 마감 시각 전 실행 | 14:00 전 재실행 또는 미래 date | COUPON_CLOSE | IllegalStateException | - | 모든 오류 2회 재시도 후 FAILED | now < 14:00 |
| B-249 | 품절 판정(작업 아님) | POST /v1/coupon-events:getStatus | API 시각 판정 | - | AVAILABLE 재고 0 | 시각과 재고로 계산: now>=14:00 CLOSED, now<11:00 또는 회차 SCHEDULED 이면 SCHEDULED, 재고 0 SOLD_OUT, 그 외 OPEN. 오픈/마감 작업은 이 값을 바꾸지 않음 | 11:00, 14:00 경계 |
| B-250 | 쿠폰 만료 정상 | cron 0 */5, ISSUED 이고 usable_end_at <= now 인 회원 쿠폰의 영업일마다 | COUPON_EXPIRE | - | 해당 영업일 행 없음 | claim 후 쿠폰마다 잠금 재확인 -> EXPIRED, CouponExpiredEvent 발행(분석 EXPIRE), 쿠폰 단위 커밋, processed_count=만료 수 | 5분마다 |
| B-251 | 만료 대상 없음 | 같은 cron | COUPON_EXPIRE | - | 만료 대상 쿠폰 없음 | 영업일 목록 비어 실행 이력 생성 안 함 | 5분마다 |
| B-252 | 만료 같은 날 추가 대상 | 다음 5분 실행 | COUPON_EXPIRE | - | 이전 행 SUCCESS, 새 만료 대상 생김 | rerun 으로 SUCCESS 행을 RUNNING 재점유(attempt_no+1, retry_count 0), 남은 쿠폰만 처리 | 5분마다 |
| B-253 | 만료 과거 영업일 누락분 | 서버 중단 후 | COUPON_EXPIRE | - | 과거 영업일 ISSUED 쿠폰이 시간 지남 | 과거 날짜도 조회해 그 영업일 행으로 처리 | 5분마다 |
| B-254 | 만료 잠금 후 상태 변경 | 사용 확정과 경합 | COUPON_EXPIRE | - | 잠근 뒤 USED/REMOVED 이거나 종료 전 | 0, 변경 없음 | 5분마다 |
| B-255 | 만료 RUNNING 행 | 같은 cron | COUPON_EXPIRE | - | 그 영업일 행 RUNNING | 건너뜀, 공통 이어받기에 맡김 | 5분마다 |
| B-256 | 만료 FAILED 행 | 같은 cron | COUPON_EXPIRE | - | 그 영업일 행 FAILED | 자동 재점유 안 함, 수동 :retry 필요(그동안 그 날 쿠폰 ISSUED 유지) | 5분마다 |
| B-257 | 쿠폰 작업 공통 재시도 | 스케줄러 경로 예외 | COUPON_PREPARE/QUEUE_PREPARE/OPEN/CLOSE/EXPIRE/VERIFY | retry_count, FAILED | 모든 RuntimeException | 같은 attempt 로 30초, 1분 대기 후 최대 2회, DB retry_count 상한 공유, 대기 중 임대 잃으면 중단, 소진 시 failAttempt 뒤 메시지와 원인을 뺀 예외를 다시 던짐, 만료는 모든 영업일을 돈 뒤 던짐 | 각 시각 |
| B-258 | 쿠폰 작업 같은 날 재실행 | 같은 D cron | COUPON_PREPARE/QUEUE_PREPARE/OPEN/CLOSE/VERIFY | - | 행 존재(SUCCESS/FAILED/남의 RUNNING) | claim false -> 아무것도 안 함 | 각 시각 |
| B-259 | 쿠폰 작업 이어받기 | 2분 넘게 갱신 없는 RUNNING | COUPON_* | - | 남의 RUNNING 행 | takeOver(attempt_no+1) 후 runCounting -> 내부 재시도(모든 오류)와 실행기 재시도(일시 오류) 같은 상한 | 1분 스캔 |
| B-422 | 발급 큐 미리 준비 | cron 0 55 10 (Asia/Seoul), claim(COUPON_QUEUE_PREPARE, D) | COUPON_QUEUE_PREPARE -> CouponQueuePreparationService.prepare | - | coupon_event(D) ACTIVE 또는 PAUSED, AVAILABLE + ISSUED 수 = issue_quantity, Valkey 큐 없음 | 회차 id 1,000건씩, 회차마다 트랜잭션: assertCurrentAttempt, 회차 잠금, AVAILABLE 순번과 ISSUED 수로 큐 생성(state READY, expiresAt=D 14:00+1h), processed_count=만든 회차 수. 11:00 첫 발급 요청이 복구를 기다리지 않음 | 10:55 |
| B-423 | 큐 준비 건너뜀 | 같은 실행 | CouponSequenceRecoveryService.prepare | - | 회차 SCHEDULED/ENDED, 또는 큐가 이미 READY/SOLD_OUT, 또는 expiresAt 지남(늦은 재실행) | 0 가산, 진행 중인 큐 덮어쓰지 않음 | 10:55 |
| B-424 | 큐 준비 회차 실패 | 같은 실행 | CouponQueuePreparationService.prepare | COUPON_QUEUE_PREPARE_FAILED 로그 | 재고 수가 issue_quantity 와 다름(IllegalStateException) 또는 Valkey 오류 | 그 회차 롤백, WARN, 0 가산, 다음 회차 계속, 작업 SUCCESS. 차단은 걸지 않아 첫 발급 요청의 recover 가 다시 만듦 | 10:55 |
| B-425 | 큐 준비 대상 없음 | 같은 실행 | COUPON_QUEUE_PREPARE | - | coupon_event(D) 0건 | SUCCESS processed_count=0 | 10:55 |
| B-426 | 큐 준비 세대 불일치 | 다른 서버가 이어받은 뒤 낡은 시도 | BatchAttemptGuard.assertCurrentAttempt | attempt no longer current | owner 또는 attempt_no 변경 | 회차 catch 밖의 예외라 남은 회차 처리 중단, 낡은 시도는 행을 닫지 못함 | 10:55 |

## 재조회 워커

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-260 | 재조회 승인 확정 | fixedDelay PT1M, outbox 선점 | PaymentRecheckWorker | - | payment UNKNOWN, outbox PENDING, next_retry_at <= now, PG 조회 APPROVED, orderId와 금액 일치 | payment APPROVED(승인 시각 없으면 now), point_account 없으면 생성, CHARGE 원장(REALTIME), outbox RESOLVED, 재예약 대기 행 PENDING | 1분 주기 |
| B-261 | 재조회 실패 확정 | PG 조회 FAILED | PaymentRecheckWorker | - | UNKNOWN | payment FAILED(사유 "코드: 메시지"), outbox RESOLVED, 충전 없음 | 1분 주기 |
| B-262 | 재조회 취소 확정 | PG 조회 EXPIRED 또는 CANCELED | PaymentRecheckWorker | - | UNKNOWN | payment CANCELLED, outbox RESOLVED, 충전 없음 | 1분 주기 |
| B-263 | 재조회 미확정 | PG 조회 PENDING, NOT_FOUND, 조회 예외(PgNotSent/PgUnknown) | PaymentRecheckWorker | MISS | outbox PENDING, attempt_count < 4 | payment UNKNOWN 유지, attempt_count+1, 다음 시각 = 2m,5m,10m,30m(이후 30m) 에 지터 ±10% | 1분 주기 |
| B-264 | 재조회 금액/주문 불일치 | APPROVED 인데 orderId 또는 amount 다름 | PaymentRecheckWorker | PAYMENT_INQUIRY_MISMATCH 로그 | UNKNOWN | 승인하지 않고 MISS 처리 | 1분 주기 |
| B-265 | 재조회 한도 소진 | MISS 로 attempt_count 가 5 도달 | PaymentRecheckWorker | FAILED_PERMANENT | attempt_count=4 | outbox FAILED_PERMANENT, PAYMENT_RECHECK_EXHAUSTED ERROR, 더 선점 안 함, 관리자 :recheck 로 확정 | 첫 1분 후 약 48분 |
| B-266 | 재조회 대상 없음 | 주기 실행 | PaymentRecheckWorker | - | 시각 된 PENDING 없음 | 0건, 로그 없음 | 1분 주기 |
| B-267 | 다른 경로가 먼저 확정 | 웹훅이나 관리자 재조회 | PaymentRecheckWorker | - | payment APPROVED/FAILED/CANCELLED | PG 호출 없이 현재 상태 반환, 결과 기록 메서드도 잠금 후 확정이면 무변경 | 1분 주기 |
| B-268 | 두 서버 동시 선점 | 두 배치 서버 | PaymentRecheckWorker | - | PENDING 다수 | FOR UPDATE SKIP LOCKED, 최대 20건, next_retry_at 을 now+5분으로 미뤄 중복 조회 없음. batch_execution_log 미사용 | 1분 주기 |
| B-269 | 처리 중 예외 | 결과 기록 중 예외 또는 결제 행 없음 | PaymentRecheckWorker | BILLING-004 등 | 선점됨 | 그 건만 error 지표, 다음 건 계속, 5분 선점 만료 후 재대상 | 1분 주기 |

## 후보 예산 갱신

1시간마다 도는 작업이고 batch_execution_log 를 쓰지 않는다. 충전 재예약은 이벤트로 바로 반영되고(B-137) 이 작업은 이벤트 없이 바뀐 값을 메운다.

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-427 | 후보 예산 1시간 갱신 | cron 0 0 * * * * (Asia/Seoul), 배치 서버만 | CandidateBudgetRefreshJob.refresh -> CandidateBudgetService.refresh(오늘) | - | ad_candidate(D), D 계획 있음, DB 를 직접 고쳐 예약액이 늘어남 | 후보 campaign_id 를 5,000건씩 BudgetQueryService.getProgress 로 읽어 reserved_amount, unit_price 를 500건씩 덮어씀, 늘어난 예약액이 피드 예산 규칙에 반영. 후보의 예약액보다 작은 값은 쓰지 않음(재예약보다 먼저 읽은 낡은 값). batch_execution_log 미사용 | 1시간마다 |
| B-428 | 갱신할 후보 없음 | 같은 cron | CandidateBudgetService.refresh | - | ad_candidate(D) 0건(00:00 적재 전, 또는 묶음 실패) | 0 반환, 정산 호출 없음 | 1시간마다 |
| B-429 | 계획 없는 후보 | 같은 cron | CandidateBudgetService.refresh | - | 후보는 있으나 D budget_daily_plan 없음 | reserved_amount=0, unit_price=0 으로 덮어씀, 노출 상한에 걸려 피드에서 빠짐 | 1시간마다 |
| B-430 | 정산 조회 실패 | 같은 cron | CandidateBudgetService.refresh | ADSERVING_BUDGET_REFRESH_FAILED 로그 | getProgress 예외 | WARN(fallback=KEEP_PREVIOUS, campaignCount), adserving_budget_unavailable_total 증가, 기존 값 유지, 예외 안 올림, 다음 1시간 갱신에 다시 시도 | 1시간마다 |
| B-431 | 두 서버 동시 갱신 | 두 배치 서버 같은 cron | CandidateBudgetRefreshJob | - | 스케줄러 켜진 서버 2대 | 점유 없이 둘 다 실행, 같은 값 덮어써 결과 같음 | 1시간마다 |

## 배치 공통(멱등/인계/재시도)

| ID | 시나리오 | 단계/트리거 | API 또는 작업 | 오류 코드 | 필요한 데이터 상태 | 기대 결과 | 시각 조건 |
|---|---|---|---|---|---|---|---|
| B-270 | 같은 작업+날짜 재시도 차단 | claim upsert(ON DUPLICATE KEY) | BatchExecutionService.claim | - | (job, date) 행 SUCCESS 또는 FAILED | 점유 false, 재실행 안 함(재실행은 관리자 수동만) | 같은 영업일 |
| B-271 | 점유 경합 일시적 오류 | upsertClaim 교착/락 대기 | BatchExecutionService.claim | - | 두 서버 동시 upsert | 일시적 오류면 1회 재시도로 승패 결정 | 동시 |
| B-272 | 성공 단계 건너뛰기 | runStep begin | BatchExecutionService.begin | ALREADY_DONE | 단계 행 SUCCESS | 건너뛰고 다음 단계 | 재개 시 |
| B-273 | 생존 신호 | 30초마다 | DailyJobScheduler.sendHeartbeat -> renewOwned, releaseAbandoned | - | 내 소유 RUNNING 행 | updated_at 갱신(스케줄러 풀 > 1 이어야 묶음 중에도 동작), 돌다 만 행은 소유자를 ABANDONED 로 바꿈, 오늘 묶음 행이 FAILED 면 batch_daily_bundle_failed = 1. 00:10 부터는 SUCCESS 가 아니면 1 이고, 행이 없으면 이전 영업일의 묶음 기록이 있을 때만 1. 그 밖에는 0. 묶음 밖 작업은 가장 최근 영업일 행이 FAILED 면 batch_execution_failed{job_name} = 1, 그 밖에는 0 | 30s fixed delay |
| B-274 | 멈춘 묶음 인계 | 1분마다 takeOverStale | DailyJobScheduler.takeOverStale | - | 남의 RUNNING 행, updated_at < now-2분 | 소유자 변경, attemptNo+1, takenOver 알림, 묶음이면 runBundle 재개(SUCCESS 단계 건너뜀) | 1m fixed delay, 2분 경과 |
| B-275 | 멈춘 단계 행 인계 | takeOverStale | Kind.STEP | - | 단계 행 stale | 소유자만 바꾸고 직접 실행 안 함, 묶음 재개 시 begin 이 내 RUNNING 으로 보고 STARTED | 2분 경과 |
| B-276 | 멈춘 묶음 밖 작업 인계 | takeOverStale | Kind.STANDALONE -> runner.resume | - | DAILY_AGGREGATION, BILLING_PG_VS_CHARGE_RECON, EVENT_LOG_RETENTION 등 StandaloneJob | runCounting(date, attemptNo) 재실행, 세대 기준으로 닫음 | 2분 경과 |
| B-277 | 재개 경로 없는 행 인계 | takeOverStale | Kind.UNKNOWN | FAILED | 예: BILLING_DAILY_RELEASE 가 RUNNING 으로 멈춤 | "다시 돌릴 경로가 없다" 사유로 FAILED + 알림 | 2분 경과 |
| B-278 | 단계 시작 불가 | begin BLOCKED, retry 실패 | BatchJobRunner.runStep | FAILED | 단계 행이 남의 RUNNING(아직 stale 아님) 또는 행 없음 | 묶음 FAILED "<단계> 단계를 시작할 수 없다" | 실행 중 |
| B-279 | 일시적 오류 자동 재실행 | 단계 예외 isTransient | BatchJobRunner.retryOrFail | - | TransientDataAccessException, DataAccessResourceFailureException, SocketTimeout, 이름에 Timeout | recordRetry(retry_count+1) 후 30초, 1분 대기, renew 확인 뒤 그 단계만 재실행 | 같은 실행 |
| B-280 | 자동 재실행 상한 | 3번째 일시적 실패 | recordRetry 0건 | FAILED | retry_count = 2 (chk_batch_retry) | 단계 FAILED, 묶음 FAILED + 알림 | 같은 실행 |
| B-281 | 비일시적 오류 | 단계 예외 | BatchJobRunner | FAILED | 제약 위반, IllegalStateException 등 | 재실행 없이 FAILED | 즉시 |
| B-282 | 대기 중 임대 상실 | backoff 뒤 renew 0건 | BatchJobRunner.retryOrFail | - | 대기 중 다른 서버가 이어받음 | 재실행하지 않고 종료, 행은 건드리지 않음 | 대기 중 |
| B-283 | 늦게 깨어난 서버의 닫기 | close 조건 불일치 | BatchExecutionService.close | - | 행 소유자 또는 세대가 바뀜 | 0건, 알림 없음(이어받은 쪽이 판정) | 인계 후 |
| B-284 | 실패 사유 길이 | fail | BatchExecutionService.shorten | - | 사유 > 500자 | 500자로 잘라 저장 | - |
| B-285 | 관리자 묶음 수동 재실행 | POST /v1/admin/batch-executions/DAILY_0000/{D}:retry | BatchExecutionRetryService.retry -> takeOverStale -> runner.resume | - | (DAILY_0000, D) FAILED, 실패 단계 행 FAILED | 묶음 행 RUNNING(소유자 RETRY_REQUESTED, attemptNo+1, retry_count 0), 감사 로그. 배치 서버가 다음 스캔(1분마다)에 집어(attemptNo+1) runBundle, 실패 단계는 begin BLOCKED -> restartFailed 로 다시 실행 | 요청 시 |
| B-286 | 단계 이름 수동 재실행 | POST .../BILLING_RESERVE/{D}:retry | BatchExecutionRetryService | OPS-001 | Kind.STEP | 422 NOT_RETRYABLE_JOB(묶음으로만 재실행) | - |
| B-287 | 알 수 없는 이름 수동 재실행 | POST .../BILLING_DAILY_RELEASE/{D}:retry | BatchExecutionRetryService | OPS-001 | Kind.UNKNOWN | 422 | - |
| B-288 | 실행 기록 없음 | 수동 재실행 | BatchExecutionRetryService | OPS-002 | (job, date) 행 없음 | 404 | - |
| B-289 | FAILED 아님 | 수동 재실행 | BatchExecutionRetryService | OPS-003 | 행 RUNNING 또는 SUCCESS | 409 | - |
| B-290 | 동시 두 번 재실행 | 수동 재실행 경합 | restartFailed 조건부 UPDATE | OPS-003 | 같은 FAILED 행에 동시 요청 | 하나만 202/성공, 뒤 요청 409 | 동시 |
| B-291 | 배치 서버가 없을 때 수동 재실행 | 재실행을 커밋한 뒤 집을 서버 없음 | BatchExecutionRetryService.retry | - | (job, date) FAILED, 배치 서버 0대 | 응답은 성공, 행은 소유자 RETRY_REQUESTED 인 RUNNING 으로 남음. 배치 서버가 뜨면 다음 스캔에 집어 실행 | 요청 시 |
| B-292 | 실행 상태를 기록하지 못함 | runBundle 또는 runner.resume 이 예외를 던짐 | BatchJobRunner -> BatchExecutionService.abandon | - | 재실행이나 실패를 기록하는 UPDATE 가 연결 오류로 실패 | SCHEDULER_FAILED 로그, 이어받기였으면 같은 스캔의 나머지 행은 마저 돎. DB 가 돌아오면 생존 신호가 묶음 행과 단계 행의 소유자를 ABANDONED 로 바꾸고, 다음 스캔에 배치 서버 한 대가 집어(내놓은 서버 포함) SUCCESS 가 아닌 단계부터 다시 돎 | DB 복구 뒤 30초(내놓기)와 1분(스캔) 안 |
| B-433 | 시작하지 못한 00:00 묶음 | 1분마다 takeOverStale | DailyJobScheduler.takeOverStale -> requestNotStarted -> runner.resume | - | 00:00 에 DB 가 끊겼거나 배치 서버가 없어 (DAILY_0000, 오늘) 행 없음, 이전 영업일의 묶음 기록 있음 | 소유자 NOT_STARTED 로 행을 만들고 배치 서버 한 대가 집어(attemptNo 2) 첫 단계부터 돎. 이전 영업일의 기록이 없으면 만들지 않음 | DB 복구나 배치 서버 기동 뒤 1분 안, 시각 제한 없음 |
| B-293 | 수동 재실행 후 이어받기 | 재개 중 서버 다운 | takeOverStale | - | 재실행 행 RUNNING, 2분 경과 | 다른 서버가 attemptNo+1 로 이어받아 재실행 | 2분 경과 |
| B-294 | 세대 확인 | StandaloneJob 결과 공개 트랜잭션 | BatchAttemptGuard.assertCurrentAttempt | - | 행 잠금 후 소유자/attemptNo 비교 | 다르면 IllegalStateException 으로 롤백 | 공개 시 |
