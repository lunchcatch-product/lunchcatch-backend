# 결제·포인트·정산 (billing) 배치와 내부 흐름 설계

이 문서에서 "NN행"은 요구사항 명세서(`V51_런치캐치_요구사항명세서.xlsx`) 기능 명세서 시트의 행 번호다. 다른 문서가 쓰는 FR 번호는 이 행 번호에서 3을 뺀 값이다(98행 = FR-095). 비기능, 비즈니스 규칙, 도메인 정의처럼 다른 시트의 행은 시트 이름을 함께 적었다.

HTTP가 아니라 **모듈 간 호출·이벤트·배치**다. 점주·관리자 API는 `billing-api-spec.md`에서 다룬다.

| 근거 | 기준 |
| --- | --- |
| 요구사항 | V51 **98행**(하루 예산 배분과 예산 소진 진행률), **103행**(노출 차감 및 원장 기록), **51행**(잔액 부족 시 게재 중단), **49행**(충전 후 재예약) |
| 참조만 하는 행 | 캠페인 47·48행, 광고 서빙 99·100행, 운영 102행(스케줄러)·104행(감사 로그) |
| 저장 구조 | `billing/V1__billing_init.sql`의 `budget_daily_plan`, `deduction_result`, `point_ledger` |
| 도메인 규칙 | 저장소 `docs/architecture/런치캐치_도메인_구조와_의존성_설계.md` 2.2(조회 인터페이스), 2.4(명령 인터페이스와 이벤트) |

점주·관리자 API의 계약은 [billing API 명세](../../api-spec/billing-api-spec.md)가, 그 API를 서버가 처리하는 방식은 [billing API 설계](./billing-api-design.md)가 갖는다. 노출 차감부터 대사까지의 구조는 [구조와 동작 설계](./billing_구조와_동작_설계.md)가 갖는다.

**저장 구조가 요구사항과 다르면 마이그레이션을 따른다.** 기준은 `src/main/resources/db/migration/billing/`의 마이그레이션이다. 그 밖의 스키마 사본은 사람이 손으로 맞추는 것이라 기준으로 삼지 않는다.

---

## 목록

| # | 이름 | 행 | 성격 |
| --- | --- | --- | --- |
| I-01 | 노출 차감 → 판정 기록 | 103 (참조 99·100) | 광고서빙이 `billing.contract.PointDeductor` 직접 호출 |
| I-02 | 00:00 예약·해제 작업 | 98, 102 (3)(4)(5), 51 | 운영 스케줄러에 등록하는 배치 |
| I-03 | 충전 직후 재예약 | 48, 49, 51 | 주기 스케줄러(재예약 아웃박스) |
| I-04 | 결제 재조회 워커(아웃박스) | 22, 49 | 주기 스케줄러 |
| I-05 | 정산 대사 배치 2종 | 102, 103 | 배치 |
| I-06 | 예산 소진 진행률 조회 | 98 | 광고서빙이 `billing.contract.BudgetQueryService` 호출 |
| I-07 | 캠페인 상태 변경 수신 | 51, 103 | `campaign.contract.CampaignStatusChangedEvent` 리스너 |
| I-08 | 분석 집계 조회 | analytics 설계 | 분석의 일별 집계 배치가 `billing.contract.BillingStatsQueryService` 호출 |

### 정산이 쓰는 다른 도메인의 공개 기능

| 방향 | 인터페이스 | 무엇 |
| --- | --- | --- |
| billing → campaign | `campaign.contract.CampaignQueryService` | 00:00 예약 대상과 다음 영업일 적용 하루 예산, 충전 재예약 대상(`PAUSED(NO_POINTS)` 캠페인), 환불 거부 조건의 집행 중 캠페인 |
| billing → campaign | `campaign.contract.CampaignFundingUpdater` | 예약 결과와 판정 반영. 잔액 부족이면 `PAUSED(NO_POINTS)`, 재개 판정이면 `ACTIVE`로 **상태만** 바꾼다 |
| billing → campaign | `campaign.contract.CampaignQueryService.findAllById` | 포인트 조정이 닫으려는 캠페인 대상 대사 건의 캠페인 점주 확인(`billing-api-design.md` 「포인트 조정」) |
| billing → campaign | `campaign.contract.CampaignQueryService.findByIdForUpdate` | 충전 직후 재예약(I-03)이 캠페인마다 원장을 쓰기 전에 그 캠페인을 다시 잠그고 최신 상태를 확인한다 |
| billing → owner | `owner.contract.OwnerStatusQuery.findStatus` | 포인트 조정 대상 점주가 있는지 확인 |
| billing → ops | 운영의 설정값 조회 기능 | 노출 단가(아래 I-02 참고) |
| adserving → billing | `billing.contract.PointDeductor` | I-01 |
| adserving → billing | `billing.contract.BudgetQueryService` | I-06 |
| analytics → billing | `billing.contract.BillingStatsQueryService` | I-08 |
| campaign → billing | `CampaignStatusChangedEvent` | I-07 |

**정산은 도메인 간 이벤트를 발행하지 않는다.** 충전 직후 재예약(I-03)도 이벤트를 쓰지 않고 billing 안의 재예약 아웃박스로 넘긴다.

현재 구현이 사용하는 공개 계약은 다음과 같다. 메서드 시그니처의 기준은 각 도메인의 `contract`다.

| 인터페이스 | 메서드 | 쓰는 곳 |
| --- | --- | --- |
| `CampaignQueryService` | `findServableOn(businessDate)` | 00:00 예약 대상을 광고 서빙과 같은 조건으로 읽는다 |
| `CampaignQueryService` | `findByOwnerIdAndStatusIn(ownerId, statuses)` | I-03의 `PAUSED(NO_POINTS)` 조회 |
| `CampaignQueryService` | `hasLiveCampaign(ownerId)`, `findOwnerIdsWithLiveCampaign(ownerIds)` | 환불 가능 여부와 목록의 집행 중 여부를 읽는다 |
| `CampaignQueryService` | `findByIdForUpdate(campaignId)` | 충전 재예약 직전에 캠페인을 다시 잠그고 상태를 확인한다 |
| `CampaignFundingUpdater` | `applyFundingJudgement(FundingJudgement)` | 00:00 판정과 I-03 재개를 반영한다 |
| `PlatformSettingQueryService` | `getImpressionUnitPrice()` | 00:00 단가 스냅샷을 읽는다 |

---

# 노출 하나가 거치는 두 단계 판정

노출 1건은 **서로 다른 도메인에서 두 번** 판정된다. 두 판정은 묻는 것이 다르고 서로를 덮어쓰지 않는다. 같은 노출이 1단계에서 `VALID`이면서 2단계에서 `NOT_BILLED_BUDGET`인 조합은 정상이고 흔하다.

| | 1단계 — 유효한 노출인가 | 2단계 — 과금할 수 있는가 |
| --- | --- | --- |
| 판정 주체 | 광고 서빙 | 정산 |
| 시점 | 노출 적재 시 | 같은 트랜잭션 안(I-01) |
| 저장 위치 | `impression_log.validity`, `impression_log.invalid_reason` | `deduction_result.billing_status` |
| 묻는 것 | 이 노출을 **집계에 넣어도 되는가** | 이 노출에 **포인트를 뺄 수 있는가** |
| 값 | `VALID` / `INVALID`(+사유) | `BILLED` / `NOT_BILLED_BUDGET` / `NOT_BILLED_PAUSED` |

## 1단계 — 광고 서빙의 유효성

| 값 | 사유 | 언제 |
| --- | --- | --- |
| `VALID` | — | 서빙 토큰이 살아 있고, 서빙을 받은 회원이 노출을 보고했다 |
| `INVALID` | `EXPIRED_OR_UNKNOWN` | 서빙 토큰을 확인할 수 없다 (아래) |
| `INVALID` | `NOT_OWNER` | 서빙을 받은 회원과 노출을 보고한 회원이 다르다 |

`EXPIRED_OR_UNKNOWN` 하나가 **서로 다른 세 상황**을 덮는다. 저장된 값만으로는 셋을 구분할 수 없다.

| 상황 | 실제로 일어난 일 |
| --- | --- |
| TTL 만료 | 서빙 후 30분이 지나 캐시의 `serve_id`가 사라졌다 |
| 위조·오염 | 발급한 적 없는 `serve_id`가 올라왔다 |
| 재전송 | 이미 노출로 쓴 `serve_id`를 다시 보냈다. 1 서빙 1 노출이라 첫 노출에서 키를 지우므로, 두 번째부터는 만료와 똑같이 보인다 |

읽는 쪽 주의: **여러 캠페인에서 같은 시각에 함께 치솟으면 부정 노출보다 장애를 먼저 의심한다.** 캐시 재시작이나 클라이언트 재시도 폭주가 같은 모양으로 보인다.

## 2단계 — 정산의 과금 여부

| 값 | 언제 | 어디서 |
| --- | --- | --- |
| `BILLED` | 당일 소진 + 단가 ≤ 그날 예약액 | I-01 |
| `NOT_BILLED_BUDGET` | 그날 예약액에 도달 | I-01 |
| `NOT_BILLED_PAUSED` | 캠페인이 중단된 뒤 도착 | I-01, I-07의 중단 표시를 본다 |
| `NOT_BILLED_NO_PLAN` | 노출을 받은 날에 그 캠페인의 계획이 없음 | I-01 |
| `NOT_BILLED_SOLD_OUT` | 품절 상태에서 난 노출 | **정산이 쓰지 않는다.** 차감을 부르지 않으므로 광고서빙이 `impression_log.sold_out`에 남기고 리포트가 `serve_id`로 조인한다 |

## 두 판정이 집계에서 만나는 규칙

| 규칙 | 근거 |
| --- | --- |
| **미과금 노출도 유효 노출이다.** 예산을 넘겨 과금되지 않은 노출은 노출 수에 들어간다 | V51 103행 |
| 예산을 넘긴 노출은 `invalid_reason`이 아니라 `deduction_result.billing_status = NOT_BILLED_BUDGET`에 남는다 | 저장 구조 |
| 무효 노출(1단계 `INVALID`)은 차감을 부르지 않으므로 `deduction_result`에 행이 생기지 않는다 | I-01 |
| **429(요청 한도 초과)는 두 단계 어디에도 없다.** 서빙이 거절된 요청이라 `serve_id`가 없고, `impression_log`는 `serve_id`가 PK의 일부이며 `displayed_at`과 좌표 2개가 NOT NULL이라 행을 만들 수 없다 | 저장 구조, V51 28행·비기능 38행이 429를 노출과 따로 둠 |

---

# I-01. 노출 차감 → 판정 기록

광고 서빙의 노출 수집 v2는 노출 저장을 커밋한 뒤 `@Scheduled` 릴레이가 밀린 유효 노출을 모아 `billing.contract.PointDeductor.deductAll`을 트랜잭션 없이 호출한다. 노출 수집 v1은 요청 트랜잭션 안에서 단건 `deduct`를 부르고 정산은 `REQUIRED`로 그 트랜잭션에 참여한다. 노출 저장과 릴레이 전달은 [광고 서빙 노출 수집 v2 설계](../adserving/impression/adserving-impression-v2-design.md)가 소유한다.

```
PointDeductor.deduct(serveId, campaignId, businessDate)
PointDeductor.deductAll(List<DeductionRequest(serveId, campaignId, businessDate)>)
  → List<DeductionOutcome(serveId, status, failed)>   한 번에 MAX_BATCH_SIZE(1,000)건까지
  owner_id 와 단가는 budget_daily_plan 에서 읽는다
```

**묶음 차감(`deductAll`)은 묶음 전체를 한 트랜잭션으로 처리하고, 실패하면 그 묶음만 점주별 트랜잭션으로 다시 처리한다(#1049).** 묶음 안의 노출마다 아래 1~7 을 적용하되 DB 와 Valkey 왕복은 묶음 단위로 한다. 노출마다 받은 영업일로 마감을 검사하므로 목록 안에 영업일이 섞여도 된다.

| 묶음 단위로 하는 일 | 방법 |
|---|---|
| 마감 확인 | 묶음의 (영업일, 캠페인) 계획 행을 캠페인 ID 순으로 한 문장에서 공유 잠금(`FOR SHARE`)으로 읽는다 |
| 소진 판정 | 노출마다의 판정 Lua 를 파이프라인 한 번으로 보낸다. 해시가 없는 캠페인은 다시 만든 뒤 그 노출만 한 번 더 보낸다 |
| 판정 기록 | `deduction_result` 를 여러 행 `INSERT` 한 문장으로 쓴 뒤 그 `serve_id` 들을 다시 읽는다. `created_at` 이 이 호출의 시각인 행만 새로 넣은 것이고, 나머지는 저장된 첫 판정을 돌려준다 |
| 롤백 때 되돌리기 | 이번 호출이 새로 판정한 노출의 처리 표시와 소진을 파이프라인 한 번으로 되돌린다 |

| 정한 것 | 이유 |
|---|---|
| 점주를 계획의 점주로, 계획이 없으면 캠페인의 점주로 정한다 | 단건 차감이 판정에 적는 점주와 같은 출처다. 점주별로 다시 처리할 때 묶는 기준이다 |
| 묶음 전체를 한 트랜잭션으로 처리한다 | 노출 한 건마다 DB 왕복 넷과 점주마다 커밋이 들어 릴레이가 초당 약 20건에 머물렀다(#997). 차감은 계정 행을 잠그지 않고 계획 행만 캠페인 ID 순으로 공유 잠금하므로, 여러 점주를 한 트랜잭션에 묶어도 해제와 잠금 순서가 엇갈리지 않는다 |
| 한 트랜잭션이 실패하면 그 묶음만 점주별 트랜잭션으로 다시 처리하고, 거기서 실패한 점주 묶음의 노출들을 실패로 돌려준다. 예외를 올리지 않는다 | 한 노출의 실패가 다른 점주의 과금까지 되돌리지 않는다. 실패는 드물어 대부분은 한 번에 커밋된다. 실패한 노출은 릴레이가 다음 주기에 다시 넘기고 `serveId` 멱등이 중복 과금을 막는다. 롤백된 묶음의 소진은 6 의 되돌리기가 되돌린다 |
| 정산의 DB 나 Valkey 에 닿지 못하면(`DataAccessResourceFailureException`, `QueryTimeoutException`) 예외를 올린다. 점주 묶음의 트랜잭션을 열지 못하는 것(`CannotCreateTransactionException`, 커넥션 풀 고갈)도 같다 | 모든 묶음이 같은 이유로 실패할 장애라 묶음별 실패로 돌려주면 점주마다 커넥션 대기(3초)를 되풀이하고, 릴레이가 노출마다 시도 횟수를 올려 상한에 금방 닿는다. 릴레이는 아무것도 표시하지 않고 같은 묶음을 다시 넘긴다. 예외 전에 커밋된 묶음은 다시 받을 때 첫 판정을 돌려준다. 계획 잠금 대기 초과는 그 계획을 해제와 다툰 것이라 묶음 실패로 두고 점주별로 다시 처리한다 |
| 캠페인 자체가 없는 노출은 묶음에 넣지 않고 그 노출만 실패로 돌려준다 | 단건 차감이라면 예외를 던질 노출이다. 묶음에 넣으면 같은 점주의 다른 노출까지 함께 실패한다 |
| 돌려주는 목록에는 넘긴 노출마다 결과가 하나씩 있고 순서는 보장하지 않는다. 판정이 커밋된 노출은 `status`, 실패한 노출은 `failed` 다 | 릴레이가 보낸 목록과 결과를 대조하지 않아도 되고, 결과가 빠진 것이 실패인지 결함인지 가르지 않아도 된다. 실패를 `DeductionStatus`에 섞지 않는 이유는 그 값이 `deduction_result`의 판정과 같아서다. 실패 원인은 정산의 `billing_deduct_batch_failed_total`(`reason`)과 WARN 로그로 본다 |
| 한 번에 1,000건까지 받고 넘으면 `IllegalArgumentException`을 던진다 | 노출 목표가 초당 1,000건이라 1초 묶음이 이 크기다. 상한이 없으면 릴레이가 밀렸다 풀릴 때 수만 건이 한 호출로 온다. 릴레이가 나눠 부른다. 상한은 호출 한 번의 크기를 묶을 뿐 처리량을 정하지 않는다. 밀린 노출을 아래 회복 목표(초당 3,000건)로 비우면 릴레이가 1초에 세 번 나눠 부른다 |
| 트랜잭션 안에서 부르면 `IllegalStateException`을 던진다 | 실패한 묶음을 점주별 트랜잭션으로 다시 처리하려면 정산이 트랜잭션을 직접 열어야 한다. 호출자 트랜잭션에 참여하면 한 점주의 실패가 전체를 되돌린다 |

`businessDate`는 **노출 요청을 서버가 받은 날(KST)**이다. 카드 서빙일이나 릴레이 처리일로 바꾸지 않는다. **마감은 날짜가 아니라 그 캠페인의 그날 예약이 해제됐는가로 판정한다(#1049).** 정산은 그날 계획 행을 공유 잠금(`FOR SHARE`)으로 읽고 `released_at` 이 비어 있으면 과금을 승인한다. 해제가 끝난 계획(`released_at` 이 있음)의 노출은 `NOT_BILLED_CLOSED`로 기록한다. 오늘 예산으로 옮기거나 이미 해제한 예약액에서 차감하지 않는다. 23:59에 받은 노출을 00:01에 처리해도 해제 전이면 전날 예산으로 과금하고, 해제 뒤면 전날의 마감 미과금이다.

계획 행의 공유 잠금은 트랜잭션 종료까지 유지한다. 해제는 같은 계획 행에 배타 잠금을 얻은 뒤 소진을 계산하고 `released_at` 을 적으므로, 해제 전에 승인한 차감은 커밋이나 롤백이 끝난 뒤 해제액에 반영된다. 해제를 기다린 차감은 잠금을 얻은 뒤 `released_at` 을 보고 마감 미과금으로 판정한다. 그래서 해제 전에 도착한 노출은 모두 과금하고 해제가 더 돌려주는 일도 없다. 차감은 점주 계정 행을 잠그지 않는다. 차감은 원장과 사용 가능한 잔액을 바꾸지 않아 충전, 조정, 환불 승인과 순서를 맞출 필요가 없다.

계획이 없는 노출은 해제할 예약이 없으므로 날짜로 판정한다. 영업일의 다음 날 00:00 이 지났으면 `NOT_BILLED_CLOSED`, 아니면 `NOT_BILLED_NO_PLAN` 이다. 영업일이 어제보다 앞선 노출도 `released_at` 을 보지 않고 마감으로 본다. 해제는 다음 날 00:00 에 끝나고 릴레이는 어제 00:00 이후의 노출만 넘긴다.

1. 원자 연산으로 `당일 소진 + 단가 ≤ 그날 적용 하루 예산(예약액)`을 검사한다. 검사와 차감은 나눌 수 없는 하나의 동작이다.
2. 판정을 `deduction_result`(`UNIQUE(serve_id)`)에 기록한다.

| 판정 | 언제 |
| --- | --- |
| `BILLED` | 검사 통과 |
| `NOT_BILLED_BUDGET` | 그날 예약액에 도달 |
| `NOT_BILLED_PAUSED` | 캠페인이 중단된 뒤 도착 (I-07의 중단 표시를 본다) |
| `NOT_BILLED_NO_PLAN` | 노출을 받은 날에 그 캠페인의 계획 행이 없음. 00:00 예약이 그 캠페인의 계획을 만들기 전이거나 전날 집행이 끝난 캠페인이다. serve TTL이 30분이라 자정 직후 30분 안에서만 생긴다 |
| `NOT_BILLED_CLOSED` | 정산이 계획 행을 공유 잠금으로 읽었을 때 그 계획의 해제가 끝남(`released_at` 이 있음). 계획이 없으면 노출 영업일의 다음 날 00:00 이 지남 |

`NOT_BILLED_NO_PLAN`은 계획이 없으니 `owner_id`를 캠페인(`CampaignQueryService.findAllById`)에서, 단가를 운영 단가(`PlatformSettingQueryService.getImpressionUnitPrice`)에서 읽어 판정 행에 남긴다. 과금하지 않아 카운터는 건드리지 않는다. 행을 남겨야 광고 서빙의 유효 노출 수가 판정 합에 품절 뒤 노출을 더한 값과 같다. 캠페인 자체가 없으면 예외다.

**조건:** 노출 인정 시간은 광고 서빙의 serve 기록 TTL(1800초)이 정한다. 정산에는 이 값이 없다. 그래서 `NOT_BILLED_NO_PLAN`이 생기는 범위(자정 직후 TTL 만큼)와 장중 중단 뒤 미과금이 생기는 범위(I-07)는 이 TTL에 기댄다. TTL을 바꾸면 이 범위도 함께 바뀐다. 광고 서빙은 같은 조건을 `adserving_구조와_동작_설계.md`에 적는다.

`NOT_BILLED_SOLD_OUT`은 차감을 부르지 않으므로 여기 없다. 광고서빙이 `impression_log.sold_out`에 기록하고 리포트가 `serve_id`로 조인한다.

3. `BILLED` 판정이 확정 과금이다. 판정 행의 `unit_price` 가 과금액이고 `owner_id`는 `budget_daily_plan.owner_id`다. **원장(`point_ledger`)에는 쓰지 않는다.** V51 103행의 "원장 기록" 은 따르지 않는다. 이유와 지난 `DEDUCT` 행의 처리는 [구조와 동작 설계 3장](./billing_구조와_동작_설계.md#소진의-정본은-판정이다)이 갖는다.
4. 멱등: `UNIQUE(serve_id)` 위반은 **이미 처리된 건으로 보고 성공 처리**하며, 판정 기록 1건과 카운터 증가 1회만 남는다.
5. 예약액에 도달하면 **차감만 중단한다.** 노출은 노출 상한(예약액 ÷ 단가 × 1.05, 광고서빙 99행)까지 계속되고 캠페인 상태는 바뀌지 않는다.
6. DB 쓰기가 실패하면 정산 트랜잭션을 롤백한다. 묶음 차감에서는 묶음 전체가 롤백되고 위 규칙대로 점주별로 다시 처리한다. v2의 노출 저장은 이미 커밋돼 남고 릴레이가 다시 호출한다. 정산에 별도 `ledger_outbox`는 두지 않는다. 롤백되면 카운터의 새 처리 표시와 소진을 되돌린다. 보상 실패는 다음 날 00:00 카운터 대조(I-05)가 불일치로 기록한다. 마감 뒤 재호출은 기존 DB 판정이 있으면 그대로 반환하고, 없으면 마감 미과금으로 남긴다. 마감 미과금은 카운터를 바꾸지 않는다.
7. **이 경로는 잔액을 읽지 않는다.** 그날 예약액이 이미 잔액에서 빠져 있어 잔액은 음수가 될 수 없다.

**성능 목표는 세 층으로 둔다.** 비기능 요구사항 17행의 초당 10,000건은 노출이 들어오는 목표(초당 1,000건, [광고 서빙 구조와 동작 설계](../adserving/adserving_구조와_동작_설계.md)의 처리량 계산)와 맞지 않는다. 그래서 참고값으로만 둔다.

| 층 | 기준 | 근거 |
|---|---|---|
| 합격선 | 노출이 초당 1,000건 들어오는 동안 릴레이 발행 지연 p99 5초 이하 | 품질 문서의 [아웃박스 발행 지연](../../software-quality/qa-data-integrity-guideline.md) 5초다. 앱의 릴레이 기준(`relay-default`)과 같다 |
| 회복 목표 | 밀린 노출을 비우는 처리량 초당 3,000건 | 아래 계산이다 |
| 개선 방향 | 상한을 두지 않는다. 회복 목표를 넘긴 뒤에는 처리량을 20% 넘게 올리는 후보만 한다 | 밀린 노출이 00:00 해제를 넘기면 `NOT_BILLED_CLOSED` 가 된다. 빨리 비울수록 그 손실이 생길 수 있는 시간이 짧아진다 |

회복 목표는 차감이 멈춘 시간에서 나온다. 차감만 멈춘 동안에도 노출은 초당 1,000건 들어온다. 처리량이 초당 C건이면 T분 동안 밀린 노출을 비우는 데 T × 1,000 ÷ (C − 1,000) 분이 걸린다. DB 가 멈추면 노출 저장도 멈춰 밀림이 쌓이지 않는다.

| 차감이 멈추는 경우 | 복구 | 멈추는 시간 |
|---|---|---|
| 배치 서버 한 대의 장애, 배포 | 자동이다. 릴레이 점유가 30초 안에 다른 배치 서버로 넘어간다 | 30초 이하. 지금 처리량으로도 몇 분 안에 비운다 |
| 배치 서버 두 대의 장애 | 자동이다. 오토스케일링 그룹이 새 서버를 띄운다 | 5 ~ 10분으로 본다. 재지 않았다 |
| Valkey 장애, 정산 DB 오류, 릴레이 결함 | 경보를 받은 사람이 고친다 | 30 ~ 60분 |

초당 3,000건은 마지막 경우의 밀림을 멈춘 시간의 절반에 비운다. 측정 방법과 회차별 결과는 [묶음 차감 부하 시험](./loadtest/billing_묶음_차감_부하_시험.md)이 갖는다.

---

# I-02. 00:00 예약·해제 작업

운영 도메인 스케줄러(102행)에 등록하는 작업이다. 단계 `@Order`는 102행 단계 번호 × 10이다. 해제는 다음 날 00:00 예약 단계가 맡는다. 실행 이력은 운영의 `batch_execution_log`에 `UNIQUE(job_name, business_date)`로 남는다.

00:00 작업은 순서 의존이 있어 **앞 단계가 실패하면 뒤 단계를 실행하지 않고 중단**한다. 다만 (4) 전일 대조는 실패해도 다음 단계로 넘어가고([00시 대사가 실패했을 때](#00시-대사가-실패했을-때)), (5) 예약과 (6) 판정은 일부만 실패하면 다음 단계로 넘어간다([예약과 판정이 일부만 실패했을 때](#예약과-판정이-일부만-실패했을-때)). 묶음은 실패한 작업명과 사유를 기록해 관리자에게 알리고 **실패한 단계부터 수동으로 재실행**할 수 있다. 배치 서버는 2대이고, 실행 중인 서버의 생존 신호(`updated_at`, 30초 주기)가 2분 넘게 끊기면 다른 서버가 이어받아 **끝나지 않은 단계부터** 다시 실행한다(`owner_id`가 이어받은 서버로 바뀐다). 일시적 오류(교착, 락 대기 초과, 연결 오류, Valkey 시간 초과)는 30초·1분 간격으로 최대 2회 자동 재실행한다(`retry_count`). 00:00 `RELEASE`도 이 재실행에 맡기고, 그래도 실패하면 `FAILED`, 알림, 대사 불일치 기록으로 끝낸다.

## 00:00 작업

정산이 구현하는 단계는 (3)(4)(5)이고, (6)은 정산이 판정해 캠페인이 상태에 반영한다. 나머지는 다른 도메인 소유다.

| 단계 | 작업 | 내용 |
| --- | --- | --- |
| (3) | 예산 초기화 | 당일 소진 카운터·예약액 키 초기화. 점주가 바꿔 둔 하루 예산 설정값이 있으면 이때 적용한다(98행, 45행) |
| (4) | 전일 카운터↔판정 대조 | `CAMPAIGN_SPEND_VS_LEDGER`(I-05) |
| (5) | 예약 | ① 전날 남은 예약을 `RELEASE`(전날의 정식 해제다. 아래 「해제」) ② 집행 기간 안의 `ACTIVE`·`PAUSED(OWNER)`·`PAUSED(NO_POINTS)` 캠페인마다 `min(설정 하루 예산, 잔액)`을 `RESERVE(−)`로 기록하고 `budget_daily_plan`(`owner_id`, `unit_price`, `daily_budget` = 그날 예약액)을 만든 뒤 예약액 카운터를 세팅. **잔액이 모든 캠페인 합보다 작으면 캠페인 ID 오름차순으로 앞에서부터 채운다**(V51 34행의 동률 기준과 같은 순서). 잔액이 0이 된 뒤의 캠페인은 예약액 0으로 계획 행만 만들고 (6)에서 `NO_POINTS`로 판정된다 |
| (6) | 잔액 부족 판정 | 예약액 < 단가이면 `NO_POINTS`. **대상은 `ACTIVE`와 `PAUSED(NO_POINTS)`만이다** — `PAUSED(OWNER)`는 점주의 재개 요청 때 48행 규칙으로 판단한다 |
| (7) | 시간대별 목표 계산 | 정산 단계가 아니다. 광고서빙이 진행률을 조회할 때마다 그날 예약액을 가중치로 나눠 계산한다(I-06) |

00:00 묶음의 세 단계는 운영의 `DailyJob`으로 돈다. (3) 예산 초기화는 전용 작업이 없고 (5) 예약이 해시를 준비한다.

| 단계 | 작업명 | `@Order` | 구현 |
| --- | --- | --- | --- |
| (4) 전일 카운터↔판정 대조 | `BILLING_SPEND_RECON_PREV` | 40 | `PreviousDaySpendReconciliationJob` |
| (5) 예약 | `BILLING_RESERVE` | 50 | `DailyReservationJob` |
| (6) 잔액 부족 판정 | `BILLING_FUNDING_JUDGE` | 60 | `FundingJudgementJob` |

## 00시 대사가 실패했을 때

(4) 전일 대조가 실패해도 (5) 예약으로 넘어가고 묶음은 끝까지 돈 뒤 `FAILED`로 닫는다(#1507). 대조는 불일치를 기록만 하고 예약과 후보 적재가 그 결과를 읽지 않는다. 멈추면 그날 광고가 나가지 않는다.

**대조는 해제 뒤에 다시 돌려도 결과가 같다.**

- 전날 대조는 계획의 예약액(`daily_budget`), 판정의 `BILLED` 합, Valkey 카운터를 읽는다. 해제는 `released_at`만 적고 `daily_budget`을 바꾸지 않는다.
- 해제 뒤에 커밋되는 차감은 `NOT_BILLED_CLOSED`라 `BILLED` 합도 늘지 않는다.
- 이틀 전 대조는 이미 끝난 해제를 읽어 오늘 예약과 상관없다.
- 같은 날을 다시 대조해도 불일치 행은 종류와 캠페인마다 하나다.

**실패한 날의 영업일로, 실패한 다음 날까지 다시 돌린다.** 관리자가 그날 묶음을 다시 돌리면 대조만 다시 돈다.

- 대조하는 날짜는 영업일의 하루 전과 이틀 전이다. 다음 날 정기 실행은 실패한 날에 보려던 전날을 카운터와 견주지 않는다.
- 전날 카운터는 만든 때부터 사흘 뒤에 만료된다. 만료된 뒤에 돌리면 카운터와의 대조는 건너뛰고 초과 소진만 확인한다.

## 예약과 판정이 일부만 실패했을 때

점주 하나의 해제나 예약이 실패해도 나머지 점주를 예약하고, 캠페인 하나의 판정 통보가 실패해도 나머지를 통보한다(#1544). 단계는 `FAILED`로 남고 묶음은 후보 적재까지 이어간다.

| 실패한 것 | 그 대상에 생기는 일 |
| --- | --- |
| 전날 해제 | 그 점주는 오늘 예약도 하지 않는다. 풀리지 않은 예약 때문에 잔액이 모자라게 읽혀 예약액이 작게 굳는다. 그 날짜의 `BILLING_DAILY_RELEASE`도 남기지 않아 분석의 전날 집계가 미뤄진다 |
| 오늘 예약 | 그 점주의 캠페인은 계획이 없다. 과금되지 않고, 후보의 예약액이 0이라 피드에 나가지 않는다. 판정도 건너뛴다 |
| `NO_POINTS` 통보 | 캠페인이 `ACTIVE`로 남는다. 예약액이 단가보다 작아 과금되지 않는다 |
| `RESUME` 통보 | 캠페인이 `PAUSED(NO_POINTS)`로 남아 광고가 나가지 않는다 |

**모든 점주에 걸리는 실패는 지금처럼 묶음을 멈춘다.** 단가 오류, 캠페인 조회 실패, 예약 뒤 상태 확인 실패, DB나 Valkey에 닿지 못한 실패다.

다시 돌리면 해제와 예약을 마친 점주는 건너뛰고 실패한 점주만 처리한다. 이어서 판정과 후보 적재도 다시 돈다.

## 해제

장중에 해제하는 작업은 두지 않는다. 서빙이 하루 종일이라 장중에도 차감이 들어와, 그때 해제하면 이미 돌려준 예산에서 차감된다.

해제는 다음 날 00:00 묶음이 한다. 평소에는 (4) 전일 대조가 먼저 돌고 (5) 예약이 전날 캠페인별 (그날 `RESERVE` 합 − 그날 판정의 `BILLED` 단가 합)이 양수이면 `RELEASE(+)`를 기록한 뒤 오늘 예약을 한다. 해제는 점주 계정 행을 배타 잠금한 뒤 그 점주의 전날 계획 행들을 캠페인 ID 순으로 배타 잠금(`FOR UPDATE`)하고 소진을 읽는다. 그리고 남은 금액과 관계없이 계획마다 `released_at` 을 적는다(#1049). I-01의 차감이 계획 행에 공유 잠금을 유지하므로, 해제 전에 승인한 차감은 커밋이나 롤백이 끝난 뒤 해제액에 반영된다. 해제 뒤 도착한 전날 노출은 I-01의 마감 미과금으로 남기므로 이미 돌려준 예약액에서 빠지지 않는다. 릴레이가 전날 노출을 모두 처리할 때까지 해제를 미루지는 않는다.

`released_at` 을 더하는 마이그레이션은 `RELEASE` 원장이 있는 계획만 그 원장의 시각으로 채운다. `RELEASE` 가 있으면 해제가 끝난 것이다. 해제 전이거나 해제가 실패한 계획을 채우면 그 뒤 도착한 노출이 마감 미과금이 되므로 비워 둔다. 남은 금액이 0 이라 `RELEASE` 가 없는 계획도 비워 두지만, 예약을 다 써서 더 오는 노출은 예산 미과금이 된다. 해제 성공을 운영의 실행 기록(`batch_execution_log`)으로 보지 않는다. 다른 도메인의 테이블이다.

해제할 날짜는 `released_at` 이 비어 있고 `RELEASE` 가 없으며 남은 금액이 양수인 계획에서 찾는다(`findUnreleasedBusinessDatesBefore`). `released_at` 이 있는 계획은 소진을 세기 전에 뺀다. 빼지 않으면 지난 계획 전부의 소진을 날마다 다시 세어, 시간이 계획이 쌓인 기간에 비례해 는다(#84). 해제는 `RELEASE` 와 `released_at` 을 한 트랜잭션에서 적으므로 해제가 실패한 계획은 `released_at` 이 비어 있고, 며칠이 지나도 이 조회가 찾는다.

예약 단계는 날짜마다 해제를 마치는 즉시 `(BILLING_DAILY_RELEASE, 그 날짜)`를 `SUCCESS`로 남기고, 전날은 남은 해제액이 없어 미해제 날짜 목록에 없어도 같은 시점에 남긴다. 분석의 01:00 집계가 이 행으로 원천이 확정됐는지 본다. 이름은 13:30 작업의 것을 그대로 써서 분석 코드는 바뀌지 않는다. 한 점주라도 해제하지 못한 날짜에는 남기지 않는다. 표시는 오늘 예약의 성공과 무관하므로 오늘 예약이 실패해도 해제가 끝난 날짜의 표시는 늦어지지 않는다. 표시가 `FAILED`로 남았으면 다시 열어 닫고, 다른 서버가 실행 중인 행은 성공으로 닫지 않는다. 남은 해제액이 0인 계획은 해제할 것이 없어 처리를 마친 것으로 보고 미해제 날짜로 다시 찾지 않는다.

점주에게는 미소진 예약이 잔액으로 돌아오는 시각이 그날 13:30에서 다음 날 00:00으로 늦어진다.

## 판정 통보

```
CampaignFundingUpdater: { campaignId, ownerId, businessDate,
                          judgement: NO_POINTS | RESUME | OK, cause: DAILY | RECHARGE,
                          reservedAmount, unitPrice, configuredDailyBudget, todaySpend }
```

**정산이 캠페인을 직접 호출한다.** V51 `검증 시나리오` 27행이 "판정이 정산의 직접 호출로 바로 끝나므로 유실이 없다"로 못 박았다(이벤트 발행이 아니다). 51행의 필수 데이터가 캠페인 ID, 점주 ID, 그날 예약액, 노출 단가, 설정 하루 예산, 당일 소진이므로 네 금액을 함께 넘긴다. 캠페인은 이 값을 보관하지 않고 판정 근거 표시·로그용으로만 받는다.

## 단가와 하루 예산 하한의 출처

(5)에서 `budget_daily_plan.unit_price`에 찍을 값은 **운영 도메인의 `platform_setting`에서 읽는다.** `point_policy`는 이 값들을 갖지 않는다(V51 `도메인 정의` 14행이 "플랫폼 설정값(노출 단가, 최소와 부트스트랩 하루 예산 포함)"을 운영 소유로 둔다). 운영은 모든 도메인이 읽는 하위 계층이라 의존 간선이 늘지 않는다(도메인 규칙 5).

| `setting_key` | 값 | 출처 |
| --- | --- | --- |
| **`IMPRESSION_UNIT_PRICE`** | 기본 10 (1포인트 = 1원) | `미결정 사항` #2 — **값은 미결정**(팀장) |
| `MIN_DAILY_BUDGET` | 1000 | `미결정 사항` #13 결정 완료 |
| `BOOTSTRAP_DAILY_BUDGET` | 3000 | `미결정 사항` #13 결정 완료 |

- **정산이 읽는 것은 `IMPRESSION_UNIT_PRICE` 하나다.** 나머지 둘은 점주의 하루 예산 설정·추천 화면이 쓰는 값이다(캠페인 45행).
- `setting_value`는 정수 문자열로 저장하고 `PlatformSettingQueryService.getImpressionUnitPrice()`가 읽는다. `DailyReservationService`는 반환된 단가가 0 이하면 예약을 중단한다. 예약 시점에 읽은 단가가 그날 계획의 스냅샷이 된다.
- **`setting_key`에 CHECK를 걸지 않는다.** [마이그레이션 규칙](../../../src/main/resources/db/migration/migration.md)이 "값이 자주 늘어나는 열에 CHECK를 걸면 값 하나를 더할 때마다 테이블 복사가 일어난다"고 경고한다. 그래서 **오타를 DB가 막아주지 않는다.** 키 이름이 어긋나면 조회가 빈 결과를 돌려주고 조용히 실패한다.
- **그래서 키를 못 찾으면 예약 작업을 중단한다.** 0이나 `null`로 진행하면 예약액이 전부 0이 되어 모든 캠페인이 `NO_POINTS`로 전이한다. 예외를 던져 `batch_execution_log`에 `FAILED`와 사유를 남기고 뒤 단계를 실행하지 않는다. 단가가 0 이하이거나 정수로 파싱되지 않는 경우도 같다.
- **단가의 "익일 적용"은 별도 장치가 필요 없다.** `platform_setting`에 `effective_date`가 없지만, 00:00 배치가 그 시점의 현재 값을 읽어 `budget_daily_plan.unit_price`에 스냅샷하므로 오늘 바꾼 값이 내일부터 적용된다(`비즈니스 규칙` 11행). 점주 하루 예산이 (3)단계에서 적용되는 것과 같은 메커니즘이다.

## 그 밖의 규칙

- `RELEASE`와 정기 `RESERVE`는 `payment_id`가 `NULL`이고, 멱등은 생성 컬럼 `day_reserve_dedup_key`(캠페인×영업일×유형) UNIQUE가 맡는다.
- `RESERVE` 계산의 잔액은 전날 `RELEASE`(00:00 보정분 포함) 이후 원장에서 계산한 잔액(전환 전에 남은 `DEDUCT` 행 제외)이다. **이월은 없다.**
- 예약액이 `0`이면 원장에 기록하지 않고(`RESERVE`는 음수만 허용) `budget_daily_plan.daily_budget = 0`으로 두고 판정만 통보한다. V2의 CHECK는 `daily_budget >= 0`이다.
- `RESERVE`·`RELEASE`는 `source=RECONCILIATION`으로 기록한다(배치 컨텍스트).
- 당일 소진 카운터에 장애가 나면 판정으로 재구성한다. 재구성은 대조 작업이 계산해 정산이 자기 카운터에 직접 반영한다. 장애 직후 당일 카운터를 수동으로 다시 만드는 경로는 없다.

---

# I-03. 충전 직후 재예약

승인 확정, 웹훅, 재조회 워커 어디서든 `CHARGE`가 확정되면 같은 트랜잭션에 재예약 대기 행을 남기고, 재예약 워커가 그 행을 집어 재예약한다.

`CHARGE` 행이 **새로 만들어진** 트랜잭션에서는 경로와 관계없이 대기 행을 남긴다. 승인 확정(`POST /v1/owner/payments/{paymentId}:confirm`), 웹훅, 재조회 워커가 승인 확정 로직을 하나의 서비스 메서드(`PaymentResultService.approve`)로 공유하고 그 안에서 남긴다. 이미 `APPROVED`라 새 `CHARGE`가 없으면 남기지 않는다. **`LEDGER_CORRECTION`이 만든 `CHARGE` 보정은 과거 영업일 값을 고치는 것이므로 남기지 않는다.**

```
recharge_reservation_outbox { payment_id, business_date, status, attempt_count, next_retry_at, last_error }
```

`business_date`는 충전한 영업일이다. 워커는 그 결제의 점주와 금액으로 아래 순서를 부른다.

캠페인 여럿을 캠페인 ID 오름차순으로 채우고, 각 캠페인은 원장을 쓰기 전에 다시 잠근다.

1. `CampaignQueryService.findByOwnerIdAndStatusIn`로 이 점주의 `PAUSED(NO_POINTS)` 캠페인 중 집행 기간 안인 것을 캠페인 ID 오름차순으로 읽는다. 없으면 끝.
2. 서빙이 하루 종일이라 시각 제한은 없다. 00:00 예약 전이라 그날 계획이 없는 캠페인은 건너뛰고 그 예약이 충전 뒤 잔액으로 배분한다. `released_at` 이 있는 계획도 건너뛴다. 시계가 늦은 서버가 이미 해제한 전날 계획을 늘리면 그 몫을 해제할 곳이 없다. 00:00 예약과 겹쳐도 둘 다 점주 계정 행을 먼저 잠가 차례로 돈다.
3. 점주 계정 행을 잠그고 잔액을 읽는다.
4. **캠페인마다, 원장을 쓰기 전에 그 캠페인을 `CampaignQueryService.findByIdForUpdate`(#378)로 다시 잠그고 최신 상태를 확인한다.** `PAUSED(NO_POINTS)`가 아니면(1에서 읽은 뒤 다른 트랜잭션이 이미 재개했거나 관리자·점주가 중단했거나 종료됐으면) 건너뛰고 남은 잔액을 다음 캠페인에 넘긴다. `CampaignStatusService.resumeFromFunding`도 같은 방식으로 잠그고 재확인하지만 그건 캠페인 자신의 상태 전이만 지켜줄 뿐, billing이 그보다 먼저 쓰는 아래 6의 원장과 `daily_budget` 증가는 지켜주지 못해 이 확인이 따로 필요했다(리뷰로 발견).
5. `새 예약액 = min(설정 하루 예산, 기존 예약액 + 남은 잔액)`. 기존 예약액은 그 계획 행의 `daily_budget`에서 읽는다.
6. 늘어난 만큼만 `RESERVE(-delta, payment_id, campaign_id)`를 기록하고 `budget_daily_plan.daily_budget`과 당일 소진 해시의 예약액(`billing_day_reserve_increase.lua`, 해시가 있고 지금 값보다 큰 값일 때만 올린다)을 새 값으로 갱신한다. **멱등은 결제×캠페인 생성 컬럼 UNIQUE(`uk_point_ledger_recharge_reserve_dedup`, `payment_id|campaign_id`)로, 한 결제로 캠페인 여럿을 재예약할 수 있다.** 결제당 한 줄만 허용하는 `uk_point_ledger_payment_entry`는 `entry_type <> 'RESERVE'`로 좁혀 CHARGE 전용으로 남겼다(`V6__billing_recharge_reserve_dedup.sql`).
7. **재개 판정은 정산이 한다**(새 예약액 ≥ 단가). `CampaignFundingUpdater`에 `cause=RECHARGE`로 통보하면 캠페인이 상태만 `ACTIVE`로 바꾼다. 관리자가 중단한 캠페인(`PAUSED(ADMIN)`)과 집행 기간이 끝난 캠페인은 재개하지 않는다(51행 예외).

6 과 7 사이에 공개 이벤트 `RechargeReservedEvent`(캠페인, 영업일, 새 예약액, 단가)를 같은 트랜잭션으로 발행한다. 광고 서빙이 그 캠페인의 당일 광고 후보에 새 예약액을 바로 두어, 7 에서 재개된 후보가 옛 예약액의 노출 상한에 걸리지 않는다(#1540). 소진 해시의 예약액은 커밋 뒤에야 바뀌어 받는 쪽이 정산을 다시 읽지 않도록 값을 싣는다.

재개된 캠페인의 진행률은 광고서빙이 늘어난 예약액으로 계산한다(I-06, #828).

자리는 `billing.reservation.job.RechargeReservationWorker`이고 `RechargeReservationRetryService.reserveDue`가 행마다 `RechargeReservationService` 하나만 부른다. 결제 재조회 워커(I-04)와 같은 모양이다.

- **처리**: 워커가 1분마다 `status=PENDING AND next_retry_at ≤ now`인 행을 배치 크기(20)만큼 `FOR UPDATE SKIP LOCKED`로 선점하고, 다음 시각을 선점 유지 시간(5분) 뒤로 민 채 커밋한다. 재예약과 결과 기록은 선점 트랜잭션 밖에서 각자의 트랜잭션으로 한다. 승인이 남긴 행의 첫 시각은 승인 시각이라 다음 워커 실행이 바로 집는다. 선점한 행이 배치 크기만큼이면 같은 실행에서 다시 선점해 빌 때까지 처리한다. 실행 시간의 상한(50초, `max-run-time`)은 행마다 보고, 닿으면 선점한 행이 남아 있어도 멈춘다. 계정 잠금 대기가 길면 배치 하나가 선점 유지 시간을 넘길 수 있어서다. 남은 행은 선점이 만료된 뒤 다시 대상이 된다. 승인마다 행이 생기므로 한 번에 배치 크기만 처리하면 분당 20건을 넘는 충전에서 재개가 계속 밀린다. 로컬 부하 시험에서 1624건을 비우는 데 80분이 걸렸다. 배치 크기 20은 결제 재조회가 PG 읽기 타임아웃(10초)을 기준으로 잡은 값이고, 재예약은 DB 안에서 끝나 20건에 0.5초 안팎이 걸린다.
- **재시도**: 재예약이 실패하면 행을 닫지 않고 `attempt_count + 1`, `next_retry_at`을 백오프로 민다. 간격은 1, 2, 5, 10분이고 그 뒤로는 10분을 유지한다. 간격은 그 행이 실패한 횟수로 정하므로, 오래 실패한 행이 새로 들어온 행을 밀어내지 않는다. 실패는 WARN `BILLING_RECHARGE_RESERVE_FAILED`와 지표 `billing.recharge.reservation{result=failed}`로 남긴다.
- **끝**: 성공하면 `DONE`이다. 충전한 영업일이 지난 행은 재예약하지 않고 `EXPIRED`로 닫고 ERROR `BILLING_RECHARGE_RESERVE_EXPIRED`와 `billing.recharge.reservation{result=expired}`를 남긴다. 그날 캠페인을 다시 켤 기회는 지났고 00:00 예약(I-02)이 그 잔액을 새 날 예산으로 배분한다. 돈의 결과를 모르는 일이 아니라서 사람이 처리할 것은 없다. 그래서 횟수 상한을 두지 않고 영업일이 행의 수명을 하루로 묶는다.
- **겹침**: 워커와 00:00 예약이 겹쳐도 막지 않는다. 둘 다 점주 계정 행을 먼저 잠가 차례로 돌고(2, 3), 재예약은 잠근 뒤의 잔액과 계획으로 다시 계산한다(5). 00:00 예약 전이면 계획 행이 없어 건너뛴다(2). 선점이 만료돼 같은 행을 다시 처리해도 결제×캠페인 UNIQUE(6)가 같은 예약을 두 번 쓰지 않게 막는다.
- **받아들이는 것**: 충전 뒤 캠페인 재개가 워커 주기만큼, 최대 1분 남짓 늦어진다.

커밋 뒤 리스너(`AFTER_COMMIT`)에서 재예약하지 않는 이유는 커넥션이다. Spring은 커밋 뒤 콜백을 승인의 커넥션을 반납하기 전에 부른다. 거기서 `REQUIRES_NEW`로 재예약하면 승인 하나가 커넥션 둘을 함께 쥔다. 풀이 차면 승인끼리 서로의 커넥션을 기다리다 `connection-timeout`으로만 풀린다. 로컬 부하 시험에서 초당 13건에 요청 실패율이 40.7%까지 올랐다(#1100). 리스너가 실패한 재예약을 다시 시도하지 않는 것도 고르지 않은 이유다. 실패하는 때는 대부분 DB가 느린 순간이라, 점심 전에 한 번 실패하면 그날 점심 노출을 놓친다.

해시 반영(6)이 실패해도 지우지 않고 ERROR로만 남긴다. 다른 해시 미러(상태 변경)는 실패하면 지워 DB 정본으로 다시 만들게 한다. 여기서는 예약액이 실제보다 작게 보여 과금이 일찍 멈추는 쪽으로 남기는 선택이다.

---

# I-04. 결제 재조회 워커 — 아웃박스

`payment_reconciliation_outbox`는 결과를 아직 확정하지 못한 결제를 확정하기 위한 재시도 큐다. 대상은 PG 응답이 불명확한 결제(`UNKNOWN`)와, 결제 식별자를 적었지만 결과를 기록하지 못해 `REQUESTED`로 남은 결제다. 두 경우는 원인이 다르다. 그래도 워커는 결제 식별자로 PG에 묻고 그 결과를 기록하는 같은 일을 하므로 큐를 나누지 않는다.

워커와 관리자 재조회가 사용하는 조회 식별자는 [결제 승인 결과의 재조회](./billing_구조와_동작_설계.md#결제-승인-결과의-재조회)를 따른다.

- **적재**: `PaymentResultService.assignPgTid`가 결제 식별자를 적는 트랜잭션에서 `status=PENDING`, `attempt_count=0`, `max_retry`, `next_retry_at`을 채워 넣는다. 승인 확정과 웹훅이 이 메서드를 함께 쓴다. `UNKNOWN` 전환은 그 행을 그대로 쓰고 행이 없을 때만 만든다. 결제당 1행(`UNIQUE(payment_id)`).
- **삭제**: 승인 요청이 PG에 닿지 않은 것이 확실하면(`PgNotSentException`) 결제가 아직 `REQUESTED`일 때 그 행을 지운다. 점주가 다시 승인하면 행을 새로 만든다. 처리는 [billing API 설계](./billing-api-design.md#결제-주문과-승인-확정)를 따른다.
- **첫 조회 시각**: 최초 조회 지연(1분)은 승인 확정이 PG 응답을 기다리는 읽기 타임아웃(10초)보다 길다. 그래서 정상 승인 확정이 행을 닫기 전에 워커가 그 행을 집지 않는다.
- **처리**: 주기 스케줄러가 `status=PENDING AND next_retry_at ≤ now`인 건을 `(status, next_retry_at)` 인덱스로 가져와 PG 조회 API를 호출한다. 여러 인스턴스가 같은 건을 집지 않도록 행 잠금(`SKIP LOCKED`)을 쓴다.

| PG 조회 결과 | 처리 |
| --- | --- |
| 승인 | `payment` → `APPROVED` + `CHARGE` 기록 + 아웃박스 `RESOLVED` + 재예약 대기 행(I-03) |
| 실패·취소 | `payment` → `FAILED` / `CANCELLED`, 충전 없음, 아웃박스 `RESOLVED` |
| 여전히 불명 | `attempt_count + 1`, `next_retry_at`을 지수 백오프로 미룸, `last_checked_at`·`last_error` 갱신. 결제가 `REQUESTED`면 `UNKNOWN`으로 바꾼다. 관리자 재조회가 `UNKNOWN`만 받기 때문이다. 그 사이 다른 승인 요청이 미전송으로 행을 지웠으면 행을 다시 만든다 |
| `attempt_count ≥ max_retry` | `FAILED_PERMANENT`. ERROR 로그(`event=PAYMENT_RECHECK_EXHAUSTED`)와 메트릭 `billing.payment.recheck.exhausted`로 알린다. 관리자 재조회 API로 사람이 재확정 |

PG 호출에는 타임아웃과 서킷브레이커를 적용한다. 시작값은 연결 3초, 읽기 10초, 최근 10건 중 50% 실패면 열림, 30초 뒤 반개방이다. 워커의 기본 주기는 1분이고 최초 조회 지연은 1분, 이후 간격은 2·5·10·30분이며 ±10% 지터를 준다. 기본 `max_retry`는 5다. 설정 키는 `billing.toss.*`, `resilience4j.circuitbreaker.instances.tossPayment`, `billing.payment.recheck.*`다. 결제는 호출 수가 적어 시간 창으로 두면 최소 호출 수를 못 채워 서킷이 열리지 않으므로 건수 창을 쓴다. 읽기 타임아웃을 짧게 두면 결과를 모르는 `UNKNOWN` 결제가 늘어난다.

워커는 `FOR UPDATE SKIP LOCKED`로 처리할 행을 잡고 `next_retry_at`을 선점 시간(5분) 뒤로 민 채 바로 커밋한다. PG 호출은 트랜잭션 밖에서 하고 결과는 별도 트랜잭션으로 기록한다. 한 건이 실패해도 나머지 건은 계속 처리한다. 백오프는 첫 간격 1분 뒤 2·5·10·30분이고 ±10% 지터를 준다. 결과 매핑은 `APPROVED`(주문·금액 일치) 승인, `FAILED` 실패, `EXPIRED`/`CANCELED` 취소이며 `PENDING`, `NOT_FOUND`, 조회 실패, 불일치는 미확정으로 다음 시각으로 미룬다. 관리자 `:recheck`로 미확정이면 아웃박스의 `last_checked_at`과 `last_error`만 갱신하고 시도 횟수는 올리지 않는다. 메트릭은 `billing.payment.recheck{result=approve|fail|cancel|miss|error}`다. 실행은 `lunchcatch.scheduler.enabled`일 때만 한다(배치 프로필).

조회 결과는 `PaymentGatewayInquiryResult.Status`의 `APPROVED`, `FAILED`, `EXPIRED`, `CANCELED`, `PENDING`, `NOT_FOUND`다. 만료와 실패는 서로 다른 값이다. 연결 실패나 서킷 오픈의 `PgNotSentException`, 그 밖의 조회 실패인 `PgUnknownException`은 미확정으로 처리한다.

---

# I-05. 정산 대사 배치 2종

`PG_VS_CHARGE`는 **01:30(전일분) 1회**만 실행한다. 00:00 에 돌면 워터마크 5분 때문에 전일 마지막 5분 결제가 빠지고 00:00 묶음과 부하가 겹친다. 이 대사는 V51 102·103행에 없는 **설계상 추가 대사**다. `CAMPAIGN_SPEND_VS_LEDGER`는 **00:00(전일분)** 한 번 실행하고 당일 대조는 없다. 서빙이 하루 종일이라 장중에 카운터를 다시 만들지 않는다. 전일 대조는 서빙 중에 돌지만 대상인 전날에는 00:00 뒤에 차감이 없다. `SPEND_VS_IMPRESSION`은 폐기했다. 노출 로그와는 대조하지 않는다.

| `check_type` | 비교 | 자동 복구 |
| --- | --- | --- |
| `PG_VS_CHARGE` | PG 조회 결과(건별) ↔ `payment`(`APPROVED`) + 원장 `CHARGE` (`pg_tid` 기준 1:1). 대상은 전일 생성분 | 승인인데 `CHARGE`가 없으면 `CHARGE` 보정 기록(`LEDGER_CORRECTION`, `source=RECONCILIATION`) |
| `CAMPAIGN_SPEND_VS_LEDGER` | 당일 소진 카운터 ↔ 판정의 그 캠페인·영업일 `BILLED` 단가 합 (판정과 카운터만 비교). 원장 `DEDUCT` 와 대조하던 때의 이름이다. 관리자 API 의 `checkType` 으로 나가는 공개 계약이라 이름은 그대로 둔다(#1287) | 없음. 그날이 끝나 카운터를 고쳐도 쓰일 곳이 없어 기록만 한다 |
| `CAMPAIGN_OVERSPEND` | 그날 예약액(`budget_daily_plan.daily_budget`) ↔ 판정의 그 캠페인·영업일 `BILLED` 단가 합. 합이 예약액을 넘으면 기록한다. 해제가 끝난 날은 `BILLED` 단가 합과 `RELEASE` 합의 합이 예약액을 넘으면 기록하며, 이 대조는 이틀 뒤 00:00 전일 대사 단계가 한다(자정 직전 시작한 차감이 해제 뒤에 커밋된 경우) | 없음. 카운터 재구성으로는 보이지 않는 초과 소진(장애 설계 L-2, L-4)이라 사람이 본다 |

`CAMPAIGN_OVERSPEND`는 위 "2종"에 더한 세 번째 `check_type`이다. `CAMPAIGN_SPEND_VS_LEDGER`는 해시를 판정으로 다시 만들면 두 값이 같아져 초과 소진이 보이지 않아서, 한 종류에 두 의미를 담지 않으려고 따로 뒀다. `PG_VS_CHARGE`는 `PgChargeReconciliationScheduler`(작업명 `BILLING_PG_VS_CHARGE_RECON`)가 01:30(Asia/Seoul)에 독립 `@Scheduled`로 돌리며 00:00 묶음에 들어 있지 않다. 비교 규칙은 아래와 같다(#391).

- 우리 쪽 주장은 `payment.status`가 `APPROVED`일 때만 그 금액이고 PG 쪽 주장은 PG 상태가 `APPROVED`일 때만 PG 응답 금액이다. 둘이 같고 0보다 크고 원장에 `CHARGE`가 없으면 `LEDGER_CORRECTION`으로 빠진 `CHARGE`를 기록하고 닫힌 채 남긴다.
- 둘이 다르면(금액이 다르거나 한쪽만 승인으로 보면) 자동 복구 없이 미해결 불일치만 남긴다. 둘이 같아도 원장 `CHARGE`의 금액이나 점주가 결제와 다르면 같은 방식으로 불일치를 남긴다.
- PG가 `PENDING`이면 아직 결론이 나지 않아 재검증 대기 행(`pg_charge_reconciliation_pending`)으로 남기고 다음 실행이 다시 조회한다. PG 응답의 주문번호가 결제와 다르면 보정하지 않고 같은 대기 행으로 남긴다.
- 조회가 실패하면 그 결제만 짧게 1회 재시도하고 그래도 실패하면 불일치로 기록하지 않고 재검증 대기 행으로 남긴다. "불일치"가 아니라 "확인 못 함"이라서 ERROR 로그와 지표를 남기고 다음 실행이 다시 조회한다. 대기 행은 비교와 필요한 기록을 마친 뒤에 지운다.
- 대상은 [전날 00:00, 실행일 00:00)에 생성된 결제와 재검증 대기 행의 결제다. 시각 직전 결제는 따로 빼지 않는다. 그 결제의 PG 상태가 확정 전이면 위 `PENDING` 처리로 다음 실행에 다시 본다.

- 신뢰 순서는 **PG > 과금 판정 > 원장 > 캐시**다. 어긋나면 위쪽 기준으로 아래쪽을 맞춘다.
- `PG_VS_CHARGE`는 PG의 거래 목록 API를 쓰지 않고, **전일(KST) 생성된 `payment` 중 `pg_tid`가 있는 건을 PG 결제 조회 API로 하나씩 조회**해 PG 상태 ↔ `payment.status` ↔ 원장 `CHARGE`를 비교한다. 그래서 **PG에는 있는데 우리 `payment`에 행이 없는 승인은 탐지하지 못한다.** 승인 시도 전에 `pg_tid`를 먼저 커밋하므로(`billing-api-spec.md` 승인 확정 3단계) 정상 흐름에서는 행이 남는다. 그런 승인까지 잡아야 하면 그때 PG 거래 목록 조회를 추가한다.
- 시각 직전에 생성된 결제를 워터마크로 빼지 않는다. PG 상태가 확정 전인 결제는 재검증 대기 행으로 남겨 다음 실행에 다시 본다.
- 결과는 `settlement_mismatch`에 쌓이고 `job_execution_id`가 운영의 `batch_execution_log.id`를 가리킨다.
- **과과금은 자동 복구하지 않는다.** 관리자가 `ADJUST`로 정정하고 그 건을 `MANUAL_ADJUSTMENT`로 닫는다. 금액을 바로잡을 필요가 없으면 `NO_ADJUSTMENT_REQUIRED`로 닫는다. 건마다 받는 조정액은 `billing-api-design.md` 「포인트 조정」이 갖는다. 서로 다른 `serve_id`가 같은 노출을 중복 과금한 건도 자동 탐지되지 않으며 같은 방식으로 정정한다.
- 같은 `(check_type, target_id, business_date)`는 1건만 기록한다. V2의 UNIQUE를 기준으로 upsert하여 재실행·재탐지로 중복되지 않게 한다.

확정 과금은 판정 기록 `BILLED` 하나뿐이고 원장에 `DEDUCT` 를 쓰지 않는다([구조와 동작 설계 3장](./billing_구조와_동작_설계.md#소진의-정본은-판정이다)). 소진 대조는 노출 로그를 읽지 않고 판정과 카운터만 본다(103행 예외). 카운터는 판정과 따로 Valkey 에서 늘어나는 값이라 판정이 틀린 경우를 이 대조가 잡는다. 판정과 원장 `DEDUCT` 를 맞대던 분석의 V-1 점검은 두 사본이 판정 하나가 되어 지웠다(#1249).

---

# I-06. 예산 진행 값 조회

98행이 "당일 소진 실시간 카운터와 그날 예약액은 정산이 단독으로 소유한다. 다른 도메인은 자기 카운터를 만들지 않고 **정산이 제공하는 조회 기능으로 읽는다**"고 한다. 광고서빙이 99행의 후보 제외·배분 순서에 쓰는 값이라 HTTP가 아닌 모듈 조회로 연다.

```
billing.contract.BudgetQueryService
  getProgress(campaignIds, businessDate)
    -> [ { campaignId, reservedAmount, unitPrice, todaySpend } ]
```

`unitPrice`를 함께 내려주는 것은 광고서빙이 노출 상한(예약액 ÷ 단가 × 1.05)을 계산하기 때문이다(99행).

| 값 | 계산 |
| --- | --- |
| `reservedAmount` | 그날 예약액 = `budget_daily_plan.daily_budget` (= 그 캠페인·영업일 `RESERVE` 합) |
| `todaySpend` | 당일 소진 카운터. **`BILLED`만 센다.** 원본은 판정의 `BILLED` 단가 합 |

시간대별 목표와 진행률은 광고서빙이 이 값으로 계산한다. 가중치, 분 단위 비례, 계획이 0일 때의 값은 [adserving 구조와 동작 설계](../adserving/adserving_구조와_동작_설계.md) 4장 "예산 소진 진행률"이 갖는다. 페이싱 가중치는 배정 알고리즘과 함께 바뀌고 결제나 환불 규정과는 함께 바뀌지 않아 광고서빙이 갖는다.

- 소비 기준(1.0 미만 우선, 1.2 초과 시 배분 슬롯 제외, 신규 캠페인 ×0.8)은 광고서빙이 갖는다. 정산은 숫자만 준다(`비즈니스 규칙` 30·34·35행).
- 원장 `SUM`이 아니라 카운터만 읽는다. 광고서빙이 부르는 시점은 [adserving 구조와 동작 설계](../adserving/adserving_구조와_동작_설계.md) 5장이 갖는다.

---

# I-07. 캠페인 상태 변경 수신

저장소 `docs/architecture/런치캐치_도메인_구조와_의존성_설계.md` 2.4의 이벤트 표가 `CampaignStatusChangedEvent`를 **campaign → billing**으로 두고, 정산이 받아서 할 일을 "**과금 판정의 중단 여부 변경**"으로 적는다.

```
수신: campaign.contract.CampaignStatusChangedEvent { campaignId, businessDate, servable, changedAt }
자리: billing 내부 listener/. 발행자와 같은 트랜잭션(@EventListener)
```

1. `changedAt`이 저장된 값보다 **늦을 때만** 반영한다. 2.4의 "수신은 중복과 순서에 상관없이 같은 결과가 나오게 작성한다" 규칙이고, 같은 문단이 "**정산은 중단 표시와 함께 시각을 저장**"이라고 요구한다.
2. 중단으로 바뀌면 그날 차감 경로가 `NOT_BILLED_PAUSED`를 판정한다(103행 "중단 이후 도착"). 이미 내려간 카드의 노출이 serve 기록 TTL 30분 동안 들어오므로 **장중 전이 뒤 최대 30분간 미과금 노출이 발생한다.** 이 노출은 점주에게 과금하지 않는다.
3. 재개로 바뀌어도 시간대별 목표를 다시 계산하지 않는다. 목표는 광고서빙이 조회할 때마다 그날 예약액으로 계산한다(I-06). 48행의 "지난 시간대는 그대로 두고 남은 시간대만 새 예약액 기준으로"와 달리 지난 시간대도 새 예약액으로 나뉜다.

## 중단 상태의 저장과 구현 범위

`budget_daily_plan.paused`와 `status_changed_at`은 V2 마이그레이션에 반영돼 있다. `BudgetPlanStatusService`는 DB의 중단 상태를 발행자와 같은 트랜잭션에서 바꾸고 커밋 뒤 Valkey에 반영한다.

- 캠페인×영업일 행이 00:00에 이미 만들어지고(`ACTIVE`·`PAUSED(OWNER)`·`PAUSED(NO_POINTS)` 대상), `NOT_BILLED_PAUSED` 판정이 필요한 범위와 정확히 겹친다.
- 차감 핫패스가 같은 행에서 `unit_price`·`owner_id`를 이미 읽으므로 **조회가 늘지 않는다.**
- `deduction_result`에는 둘 수 없다 — `serve_id` 단위 판정 기록이라 캠페인 단위 상태를 담는 자리가 아니다.
- 이 컬럼은 장중에 갱신된다. `daily_budget`도 충전 재예약 때 늘어나므로 계획 행 전체를 읽기 전용 스냅샷으로 보지 않는다.
- 대안은 별도 `campaign_pause_state`(campaign_id PK) 테이블이다. 영업일과 무관한 현재 상태를 들고 싶을 때 맞지만, 조회가 한 번 늘고 캠페인 상태를 정산이 복제 보관하는 모양이 되어 소유 원칙과 헷갈린다.

반영된 DDL은 billing 마이그레이션 `V2__billing_pause_mismatch_date_and_indexes.sql`에 있다.


---

# I-08. 분석 집계 조회

분석의 일별 집계 배치가 영업일마다 부르는 읽기 전용 조회다. HTTP가 아니라 모듈 조회이고 집계 SQL은 정산이 소유한다. 분석은 합계와 건수만 받고 소진액(판정의 `BILLED` 단가 합 − 양수 `ADJUST` 합)은 분석이 계산한다. `ledgerSums` 의 소진 합은 원장이 아니라 판정에서 구한다. 영업일에 귀속하는 기준과 정정 대상 영업일의 규칙은 [구조와 동작 설계 5장](./billing_구조와_동작_설계.md#집계-조회의-영업일-귀속)이 갖는다.

```
billing.contract.BillingStatsQueryService
  ledgerSums(businessDate)             -> [ { ownerId, campaignId, 유형별 합계 } ]
  billingCounts(businessDate)          -> [ { campaignId, BILLED, NOT_BILLED_BUDGET, NOT_BILLED_PAUSED, NOT_BILLED_NO_PLAN 건수 } ]
  dailyBudgets(businessDate)           -> [ { campaignId, dailyBudget, unitPrice } ]
  dailyTotals(businessDate)            -> { unspentBalance, ledgerSum, mismatchCount }
  unspentChange(from, to)              -> 첫날부터 끝날까지 기록된 미소진 변동의 합
  correctionTargetDates(recordedDate)  -> [ 정정 대상 영업일 ]
```

| 메서드 | 분석이 쓰는 곳 |
|---|---|
| `ledgerSums` | 매출, 점주별 소진, 캠페인 리포트 |
| `billingCounts` | 캠페인 리포트, 미과금 지표 |
| `dailyBudgets` | 캠페인 리포트 |
| `dailyTotals` | 플랫폼 현황(그날 말 미소진 잔액, 원장 대조, 불일치 건수). 앞서 집계한 날이 없을 때만 미소진 잔액을 쓴다 |
| `unspentChange` | 플랫폼 현황의 미소진 잔액. 앞서 집계한 날의 값에 그다음 날부터 그날까지의 변동을 더해 원장 전체를 더하지 않는다 |
| `correctionTargetDates` | 재집계 대상 찾기. 그날 기록된 양수 정정이 가리키는 과거 영업일을 `aggregation_pending_date`(`ADJUSTED`)에 남긴다 |

- 미소진 잔액은 원장 `CHARGE + REFUND + ADJUST` 의 누적 합에서 판정 `BILLED` 단가의 누적 합을 뺀 값이다. 판정은 기록 시각으로 센다. 점주 잔액에 예약 중 포인트를 더한 값과 같다. 원장 대조용 합계는 그날 기록된 같은 네 값의 합이라 전날 말 값에 더하면 그날 말 값이 된다.
- 쿼리 비용은 [구조와 동작 설계 11장](./billing_구조와_동작_설계.md#11-성능)이 갖는다.

---

# 검증 기준

| 항목 | 기준 |
| --- | --- |
| 정정 뒤 광고 비용 | 판정의 `BILLED` 단가 합 − 같은 대상 영업일의 양수 `ADJUST` 합이다. 과오 차감 정정은 원래 영업일의 광고 비용에서 뺀다. 정정으로 과금 노출 수 자체를 줄이지 않는다 |
| 해제 정합성 | 캠페인·영업일별 `RELEASE` = `RESERVE` − 판정의 `BILLED` 단가 합 (절댓값 기준) |
| 상한 | 판정의 `BILLED` 단가 합 ≤ 그날 예약액. 예약액 초과 차감 0건, 잔액 음수 0건 |
| 멱등 | 같은 `serve_id`의 판정 기록 1건, 카운터 증가 1회 |
| 성능 | 노출이 초당 1,000건 들어오는 동안 릴레이 발행 지연 p99 5초 이하, 밀린 노출은 초당 3,000건으로 비운다(I-01 의 성능 목표) |

상세 시나리오는 요구사항 명세서의 `검증 시나리오` 시트를 따른다.

---

# 아직 정해지지 않은 것

없다.
