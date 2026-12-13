# analytics 배치 설계

analytics가 등록하는 일별 집계, 퍼널 이벤트 수신, 이벤트 로그 보존 작업을 정의한다. HTTP 계약은 [analytics API 명세](../../api-spec/analytics-api-spec.md)가 갖고 공통 구조는 [analytics 구조와 동작 설계](./analytics_구조와_동작_설계.md)가 갖는다.

## I-01. 일별 집계 배치

### 실행

| 항목 | 내용 |
|---|---|
| 실행 시각 | 01:00 KST `@Scheduled`. 00:00 묶음 밖에서 실행한다 |
| 작업명 | `DailyAggregation.JOB_NAME`을 따른다. 소유 위치는 [구조와 동작 설계](./analytics_구조와_동작_설계.md#규칙을-두는-곳)가 갖는다 |
| 대상 날짜 | 전일, 전전일, `aggregation_pending_date`에 남은 날짜, 정산의 해제 완료 표시(`BILLING_DAILY_RELEASE`)가 `SUCCESS`인데 집계(`DAILY_AGGREGATION`)가 `SUCCESS`가 아닌 날짜를 오래된 순서로 처리한다. 마지막 조건이 여러 날 중단되어 미처리 기록마저 남지 않은 날짜를 찾는다 |
| 보존 범위 | 현재 날짜에서 13개월 안의 날짜만 집계한다 |
| 날짜 점유 | 실행 기록이 없으면 `claim`, FAILED면 `retry`, SUCCESS면 `rerun`, RUNNING이면 건너뛴다 |
| 수동 재집계 | A-05는 실행 행을 요청 표식으로 넘기기만 한다. 배치 서버의 이어받기가 집어 같은 실행기로 집계한다 |
| 이어받기 | `StandaloneJob`으로 등록한다. 이어받은 서버와 관리자 수동 재실행이 넘겨준 날짜와 세대로 그 날짜만 집계한다 |
| 실패 | 날짜를 미처리 목록에 남기고 실행 기록을 FAILED로 닫는다 |

Spring Batch는 사용하지 않는다. 각 단계는 평범한 서비스이고 `DailyAggregationRunner`가 순서대로 부른다. 실행 점유와 이어받기는 [운영 배치 설계](../ops/런치캐치_배치_운영.md)를 따른다.

### 모으기와 공개

하루 결과는 모으기와 공개로 나눈다.

1. 모으기는 트랜잭션 없이 원천 도메인의 집계 조회 contract와 `event_log`를 읽어 메모리에 결과를 만든다.
2. 일시적 실패만 트랜잭션 밖에서 기다린 뒤 하루 결과를 처음부터 다시 모은다.
3. 공개는 한 트랜잭션에서 analytics 테이블의 하루 결과를 교체한다.
4. 검증 단계가 등식을 확인한 뒤 성공하면 미처리 날짜를 지운다.

공개 트랜잭션은 원천 도메인의 집계 조회를 호출하지 않는다. ops의 실행 세대 확인과 성공 기록만 함께 묶는다.

단계 여럿이 같은 원천 조회를 쓴다. 단계는 그 조회를 원천 서비스가 아니라 `AggregationSources`로 부르고, 실행기는 한 시도의 모으기 앞뒤로 그 읽기 범위를 열고 닫는다(#1257). 범위 안에서는 (조회, 영업일)마다 처음 한 번만 읽고 단계들이 그 결과를 나눠 쓴다. 같은 조회를 단계마다 다시 부르면 하루치 노출과 원장을 그 횟수만큼 다시 읽기 때문이다. 재시도는 범위를 새로 열어 처음부터 다시 읽는다. 범위는 스레드마다 따로라 같은 서버에서 다른 시도의 결과를 쓰지 않는다. 단계는 받은 목록을 고치지 않는다.

| 조회 | 나눠 쓰는 단계 |
|---|---|
| `AdservingStatsQueryService.campaignStats` | `CampaignReportStep`, `FraudMetricsStep`, `FunnelMetricsStep`, `NotBilledMetricsStep` |
| `BillingStatsQueryService.billingCounts` | `CampaignReportStep`, `NotBilledMetricsStep`, `SettlementConsistencyStep` |
| `BillingStatsQueryService.dailyBudgets` | `CampaignReportStep`, `SettlementConsistencyStep` |
| `BillingStatsQueryService.ledgerSums` | `CampaignReportStep`, `SettlementConsistencyStep`, `SettlementMetricsStep` |
| `CouponStatsQueryService.dailyCampaignStats` | `CampaignReportStep`, `FunnelMetricsStep` |

### 실행 세대

`acquire`는 claim, retry, rerun이 성공한 직후 실행 기록을 다시 읽어 그 시도의 세대(`attemptNo`)를 돌려준다. 세 호출이 세대를 돌려주지 않아서다. 잡은 행은 `updated_at`이 지금이라 2분 안에는 이어받기에 걸리지 않으므로 그때 읽은 세대가 이 시도의 세대다. 실행기는 이 값을 끝까지 들고 가고 중간에 다시 읽지 않는다.

모으기 단계 사이와 공개 직전에는 지금처럼 `renew`로 소유를 확인한다. 다른 서버가 이어받았으면 여기서 멈춘다. 같은 서버가 새 세대를 잡은 경우는 소유자가 같아 `renew`가 통과한다. 그래서 실행 기록과 미처리 날짜에 쓰는 일은 모두 `BatchAttemptGuard.assertCurrentAttempt`로 세대를 확인한 트랜잭션에서 한다(#587). 세대 확인은 실행 행을 잠그므로 커밋할 때까지 다른 서버가 이어받지 못한다.

| 쓰는 일 | 세대 확인과 한 트랜잭션에 묶는 것 |
|---|---|
| 공개 | 하루 결과 교체, 검증, 성공 기록(`succeed`), 미처리 날짜 삭제 |
| 실패 기록 | `fail`, 미처리 날짜 기록 |
| 재실행 기록 | `recordRetry` |

세대가 맞지 않으면 그 트랜잭션을 롤백하고 실행 기록과 미처리 날짜를 건드리지 않은 채 `LEASE_LOST`로 끝낸다. 성공 기록을 공개와 같은 트랜잭션에 넣은 이유는 [장애 처리 설계](./analytics_장애_처리_설계.md#애플리케이션-ops-실행-점유)에 있다.

### 수동 재집계와 이어받기

수동 재집계(A-05)를 받은 API 서버는 집계하지 않는다(#1238). 실행기의 `request`가 `acquire`와 같이 행의 상태로 고르되 소유자를 ops 의 요청 표식(`RETRY_REQUESTED`)으로 둔다. 행이 없으면 `requestClaim`, FAILED나 SUCCESS면 `requestRerun`이고 RUNNING이면 넘기지 못해 409다. 요청 표식과 감사 로그를 한 트랜잭션에 커밋하고 202로 끝난다. 배치 서버의 이어받기 스캔(1분마다)이 그 행을 집어 아래 `StandaloneJob` 경로로 그 날짜만 집계한다. 정기 실행의 `runDate`가 하는 원천 해제 성공 확인은 거치지 않는다.

API 서버에서 집계하지 않는 이유는 요청용 시간 제한(쿼리와 트랜잭션 5초)이다. 그날 노출 100만 건 규모에서 노출 집계가 약 15초, 정산 합계가 약 16초 걸려 API 서버의 재집계로는 복구되지 않았다(#1238). 관리자 배치 재실행(#1231)과 같은 길이라 새 폴링이나 점유 장치를 두지 않는다. 요청과 이어받기에서 세대가 한 번씩 올라 세대가 2 오른다. 배치 서버가 하나도 없으면 요청 표식인 행이 `RUNNING`으로 남는다.

접수한 API 서버는 요청의 trace_id 아래에 `ANALYTICS_RECALCULATION_REQUESTED`로 영업일과 실행 행 ID를 남긴다. 배치 서버 쪽의 `BATCH_MANUAL_RETRY_STARTED`와 `ANALYTICS_DAILY_AGGREGATION_RESUMED`는 새 trace_id로 열리므로 두 쪽 로그는 영업일로 이어 본다.

`DailyAggregationJob`은 `StandaloneJob`으로도 등록한다. ops의 이어받기와 관리자 수동 재실행(`POST /v1/admin/batch-executions/DAILY_AGGREGATION/{영업일}:retry`)이 넘겨준 날짜와 세대로 그 날짜만 `aggregate`한다. 날짜를 다시 잡지 않고 01:00 전체 실행(`runAll`)도 부르지 않는다. A-05 의 수동 재집계도 이 경로로 들어온다. 원천 해제 성공 확인은 거치지 않는다.

* 집계가 실행 행을 처리 건수와 함께 먼저 닫는다. 이어서 ops가 부르는 건수 없는 `succeed`는 행이 이미 `RUNNING`이 아니라서 무시된다.
* 실행권을 잃어도 `run`은 예외를 던지지 않는다. ops는 넘겨준 실행 세대(`attemptNo`)를 조건으로 행을 닫으므로 같은 서버가 잡은 새 세대의 행은 바뀌지 않는다(#591).

### 단계 구성

| 단계 | 산출 테이블 | 원천 | 순서 |
|---|---|---|---|
| `SettlementMetricsStep` | `daily_settlement_analytics` | `BillingStatsQueryService` | 100 |
| `MemberMetricsStep` | `daily_member_analytics` | `MemberStatsQueryService`, `event_log` | 200 |
| `StoreMetricsStep` | `daily_store_analytics` | `StoreStatsQueryService`, `CampaignStatsQueryService` | 300 |
| `FunnelMetricsStep` | `daily_funnel_analytics` | 광고 서빙·쿠폰 집계 조회, `event_log` | 400 |
| `InvalidMetricsStep` | `daily_invalid_analytics` | `AdservingStatsQueryService` | 500 |
| `NotBilledMetricsStep` | `daily_campaign_not_billed_analytics` | 정산·광고 서빙 집계 조회 | 510 |
| `FraudMetricsStep` | `daily_campaign_fraud_analytics` | `AdservingStatsQueryService` | 520 |
| `CampaignReportStep` | `campaign_daily_report`, 사유·시간대·슬롯, `campaign_daily_report_history` | 정산·광고 서빙·쿠폰 집계 조회, `event_log`, `CampaignQueryService.findAllById` | 600 |
| `MemberUsageStep` | `daily_member_usage` | `CouponStatsQueryService.dailyMemberStats`, `event_log` | 700 |
| `SettlementConsistencyStep` | 지표와 구조화 로그 | 정산 집계 조회와 공개한 매출 행 | 900 |

A-04와 A-08을 구현하지 않으므로 `daily_segment_analytics`와 `daily_owner_spend`를 채우는 단계는 두지 않는다. 두 테이블은 폐기하지 않고 남긴다. A-03의 전용 테이블과 퍼널 단계의 기준은 [API 설계의 퍼널 절](./analytics-api-design.md#퍼널)을 따른다. 캠페인 연결 정보의 원본 설계는 `CampaignQueryService.findAllById`이며 없는 집계 조회 메서드를 전제로 만들지 않는다.

원천 도메인의 집계 조회가 아직 없으면 해당 단계는 구현하지 않는다. analytics가 다른 도메인의 contract 타입이나 행 단위 원본을 먼저 만들지 않는다.

### 다른 도메인 읽기

- 다른 도메인은 그 도메인의 `contract`에 공개된 `{Domain}StatsQueryService`로만 읽는다.
- 원천 도메인이 자기 테이블을 `GROUP BY`하고 analytics에는 묶은 record만 반환한다.
- analytics는 캠페인 ID와 영업일을 키로 여러 원천의 결과를 메모리에서 합친다.
- 다른 도메인의 엔티티, 저장소, 테이블 이름을 analytics 코드에 두지 않는다.
- 도메인을 넘는 JPQL 조인과 네이티브 조인을 사용하지 않는다.
- analytics의 네이티브 쿼리는 analytics가 소유한 테이블만 읽고 쓴다.

### 날짜 귀속

다른 도메인의 값은 원천 도메인의 집계 조회가 아래 기준으로 묶어 반환한다.

| 값 | 영업일 기준 |
|---|---|
| RESERVE, RELEASE | 원장의 `business_date` |
| 소진(판정의 `BILLED` 단가 합) | 차감 판정의 `business_date` |
| CHARGE, REFUND | 기록 시각의 KST 날짜 |
| ADJUST | 정정 대상 영업일(`point_ledger.adjust_target_date`). 캠페인이 없는 조정과 그 컬럼을 두기 전에 기록된 행은 기록 시각의 KST 날짜 |
| 미소진 잔액 | 영업일 다음 날 00:00 이전에 실제 기록된 원장 `CHARGE`, `REFUND`, `ADJUST` 의 누적 합에서 같은 때까지 기록된 판정 `BILLED` 단가 합을 뺀 값. 점주 잔액에 예약 중 포인트를 더한 값과 같다 |
| 노출 | 서빙한 영업일 |
| 퍼널 이벤트 | `event_log.occurred_at`의 KST 날짜 |
| 쿠폰 발급, 사용, 만료, 확정 할인액 | 쿠폰 도메인이 정한 영업일 |
| 그날 말 상태 | 영업일 23:59:59.999999 기준 |

### billing 집계 조회의 메서드

billing은 `BillingStatsQueryService`를 공개했고 `SettlementMetricsStep`과 `SettlementConsistencyStep`이 사용한다. 귀속 기준과 합계의 정의는 [billing 구조와 동작 설계](../billing/billing_구조와_동작_설계.md#집계-조회의-영업일-귀속)가 소유한다.

| 메서드 | 돌려주는 것 | 쓰는 단계 |
|---|---|---|
| `ledgerSums(영업일)` | 점주와 캠페인별 `CHARGE`, `RESERVE`, 소진(판정의 `BILLED` 단가 합, 음수), `RELEASE`, `REFUND`와 양수·음수 `ADJUST` 합 | `CampaignReportStep` |
| | | `SettlementConsistencyStep` |
| | | `SettlementMetricsStep` |
| `billingCounts(영업일)` | 캠페인별 `BILLED`, `NOT_BILLED_BUDGET`, `NOT_BILLED_PAUSED`, `NOT_BILLED_NO_PLAN`, `NOT_BILLED_CLOSED` 건수 | `CampaignReportStep` |
| | | `NotBilledMetricsStep` |
| `dailyBudgets(영업일)` | 캠페인별 그날 적용 하루 예산과 단가 | `CampaignReportStep` |
| `dailyTotals(영업일)` | 그날 말 미소진 잔액, 원장 대조용 합계, 원장 불일치 건수 | `SettlementMetricsStep`은 앞서 저장한 날이 하나도 없을 때만 미소진 잔액을 쓴다. 나머지 필드는 현재 단계에서 검증에 사용하지 않으며 A-07 응답에도 없다 |
| `unspentChange(첫날, 끝날)` | 첫날 00:00 부터 끝날 다음 날 00:00 전까지 기록된 원장 `CHARGE`, `REFUND`, `ADJUST` 의 합에서 같은 때 기록된 판정 `BILLED` 단가 합을 뺀 값 | `SettlementMetricsStep`이 가장 최근에 저장한 날의 미소진 잔액에 더한다 |
| `correctionTargetDates(기록 영업일)` | 그날 기록된 양수 `ADJUST`가 가리키는 정정 대상 영업일 | 재집계 대상 찾기 |

- 합계의 부호는 저장 부호 그대로다. `RESERVE`, 소진, `REFUND`와 음수 `ADJUST`는 0 이하다. 소진액 계산은 `SpendFormula`가 한 곳에서 한다.
- `correctionTargetDates`는 그날 집계 뒤에 과거 영업일을 다시 집계할 날짜를 찾는 입력이다. 반환된 날짜를 `aggregation_pending_date`에 `ADJUSTED`로 남겨 다음 실행이 다시 집계하게 한다. 기록 영업일과 같은 날짜가 섞여 올 수 있어 같은 날은 거른다.
- 정정은 영업일 합계에서는 정정 대상 영업일에, 미소진 잔액과 `dailyTotals.ledgerSum`에서는 기록한 날에 들어간다. 그래서 기록한 날의 `ledgerSum`과 대상 영업일의 `ledgerSums`는 서로 다른 몫이다.
- 끝나지 않은 영업일을 넘겨도 billing은 막지 않고 그 시점까지 기록된 값을 돌려준다.

### 늦게 기록된 마감 미과금

정산은 노출 영업일 D 의 다음 날 00:00 뒤에 처음 처리하는 노출을 `NOT_BILLED_CLOSED`로 남긴다. 그래서 D 의 마감 미과금은 D+1 01:00 집계가 끝난 뒤에도 늘 수 있다. 정산의 예약 해제를 릴레이가 끝날 때까지 미루지 않는다(#1014).

| 기록된 때 | 반영 |
|---|---|
| D+1 01:00 전 | D+1 01:00 의 전일 집계가 담는다 |
| D+1 01:00 ~ D+2 01:00 | D+2 01:00 의 전전일 재집계가 담는다. 확정된 리포트의 유효, 미과금 노출이 바뀌어 `LATE_EVENT` 변경 이력이 남는다 |
| D+2 01:00 뒤 | 정기 실행은 다시 보지 않는다. 관리자 수동 재집계(A-05)나 ops 재실행으로 반영한다 |

마감 미과금은 과금하지 않으므로 과금 노출과 소진액은 바뀌지 않는다. 바뀌는 것은 유효 노출과 미과금 노출, 사유별 건수다.

### 공개 규칙

`daily_*` 지표는 `replace`로 그날 행을 교체한다. 리포트는 `CampaignReportStep`(#625)이 아래 ID·자식 규칙을 따른다. 확정된 행의 공개 지표가 바뀌면 변경 이력을 남긴다. 규칙은 [API 설계](./analytics-api-design.md)의 캠페인 리포트 절이 소유한다(#632).

- `daily_*` 테이블은 영업일 행을 지우고 새 결과를 넣는다.
- `campaign_daily_report`는 ID를 유지하며 갱신한다. 자식 3개 테이블은 지우고 다시 넣는다.
- 리포트 행의 캠페인은 예산, 과금 판정, 노출·무효 노출·찜, 쿠폰, 원장과 이벤트 기록에서 모은다. 광고 서빙 집계에 패스만 있는 결과는 리포트의 행 생성과 노출 대조에 사용하지 않는다. 다른 원천에 해당 캠페인이 있으면 행은 유지한다. 찜과 패스 수는 `event_log`에서 읽는다.
- 같은 날짜를 다시 실행해도 결과가 같아야 한다.
- 공개 트랜잭션 동안 조회가 빈 결과를 보지 않아야 한다.
- 소진액은 `판정의 BILLED 단가 합 - 캠페인에 연결된 양수 ADJUST 합`이고 음수를 허용한다.
- 플랫폼 소진액은 `캠페인 소진액 합 - 캠페인 없는 양수 ADJUST 합`과 같아야 한다.
- 등식이 어긋나면 지표와 구조화 로그를 남기고 값을 자동으로 고치지 않는다.

## I-02. 퍼널 이벤트 수신

서버에서 발생하는 퍼널 이벤트는 발생 도메인의 `contract`가 소유한다. analytics는 커밋 뒤 비동기로 받아 `event_log`에 기록한다.

| 이벤트 | 발행 도메인 | `event_type` |
|---|---|---|
| `SwipedEvent` | adserving | `wish`, `pass` |
| `CouponIssueOpenedEvent` | coupon | `issue_open` |
| `CouponIssuedEvent` | coupon | `issue` |
| `CouponRedeemedEvent` | coupon | `redeem` |
| `CouponExpiredEvent` | coupon | `expire` |

화면 조회 이벤트 `poster_open`, `map_view`, `wishlist_view`는 A-13 HTTP 요청으로 받는다.

현재 수신자는 광고 서빙과 쿠폰의 다섯 이벤트 타입을 받는다. `SwipedEvent`가 wish와 pass를 나눠 쓰므로 서버 이벤트 유형은 여섯 개다. 유효 노출(`ImpressionServedEvent`)은 받지 않는다. 그 이유는 구조와 동작 설계의 "퍼널 이벤트 수신과 비동기 기록"이 갖는다. 원본에서 제외한 알림 발송 이벤트는 수신 메서드가 없고, 스키마의 `notification_sent` 값만으로 구현됐다고 보지 않는다. 기록 스레드와 실패·거절 지표의 상세는 PR #459가 보완하는 구조와 동작 설계의 "퍼널 이벤트 수신과 비동기 기록"이 갖는다.

- 리스너는 `@TransactionalEventListener(AFTER_COMMIT)`으로 받고, 전용 기록 스레드가 이벤트를 묶어 쓴다.
- 퍼널 기록은 유실을 허용한다. 돈과 맞아야 하는 건수는 원천 도메인의 집계 조회로 센다.
- 같은 `event_id`는 한 건만 저장하고 중복은 오류 없이 무시한다.
- `issue_open`은 회원이 없는 시스템 이벤트라 `member_id`가 없다.
- `coupon_event_id`는 발급 회차를 가리킨다. `member_coupon_id`는 발급된 쿠폰을 가리킨다.
- `issue_open`은 `coupon_event_id`만 필수다. `issue`는 두 쿠폰 식별자가 모두 필수다.
- `redeem`, `expire`는 `member_coupon_id`가 필수이고 `coupon_event_id`는 선택이다.
- `wish_id`는 `wish`에 필수이고 `wishlist_view`에는 선택이다. 다른 유형에는 둘 수 없다.
- `occurred_at`이 수신 시각보다 미래면 수신 시각으로 보정한다.
- 정정 이벤트 유형은 두지 않는다.

## I-03. 이벤트 로그 보존

`event_log`는 파티셔닝하지 않는다. MySQL은 파티션 키를 모든 UNIQUE 키에 포함하도록 요구하므로 `occurred_at`으로 파티셔닝하면 `event_id` 단독 멱등성을 DB 제약으로 지킬 수 없다.

`EventLogRetentionJob`이 매일 04:00 KST에 13개월보다 오래된 행을 1000건씩 삭제한다. 작업명은 `EVENT_LOG_RETENTION`이고 `batch_execution_log`의 점유를 이긴 서버만 돈다. 01:00 집계가 끝난 뒤의 새벽이며 서빙 휴지 구간이 없어졌으므로 시각 자체에 대한 의존은 없다.

삭제 선은 오늘에서 `DailyAggregationRunner.RETENTION_MONTHS`를 뺀 날짜의 00:00이다. 재집계를 허용하는 가장 오래된 영업일(`oldestRetained`)과 같은 날짜라서, 재집계할 수 있는 날짜의 원본 이벤트는 지워지지 않는다. 청크 사이에는 짧게 쉬어 이벤트 기록 쓰기와 락을 다투는 시간을 줄이고, 청크마다 자기 트랜잭션으로 커밋한다.

작업은 `StandaloneJob`으로도 등록돼 있어 멈춘 실행을 다른 서버가 이어받을 수 있다. 삭제는 멱등이라 이어받아 다시 돌려도 남은 행만 지운다. `daily_member_usage`는 누적 계약을 위한 집계라 이 삭제 대상에서 제외한다.
