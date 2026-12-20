# analytics API 설계

[analytics API 명세](../../api-spec/analytics-api-spec.md)의 응답을 어떻게 만들고 저장하는지 정의한다. 도메인 공통 구조는 [analytics 구조와 동작 설계](./analytics_구조와_동작_설계.md)가 갖고 배치 실행은 [analytics 배치 설계](./analytics-batch-design.md)가 갖는다.

## 1. 적용 범위

| 묶음 | API |
|---|---|
| 관리자 대시보드 | A-01부터 A-03, A-05, A-06 |
| 매출 | A-07 |
| 부정 관리 | A-09, A-10 |
| 관리자 캠페인 리포트 | A-14 |
| 회원 사용 통계 | A-12 |
| 이벤트 수집 | A-13 |
| 점주 캠페인 퍼널 | 확정된 캠페인 리포트의 기간 합 |
| 점주 캠페인 리포트 | 점주용 리포트와 변경 이력 조회 |

A-11 피드 요청 제한 초과 집계는 구현하지 않는다. 요청 제한은 adserving의 운영 지표로 관측하고 회원별 429 건수는 analytics 테이블에 저장하지 않는다.

A-04 카테고리·지역별 분해와 A-08 점주별 상위 소진도 구현하지 않는다. 요구사항의 선택 데이터이고, 가게에 지역 값이 없어 지역 분해를 만들 수 없다.

## 2. 공통 원칙

- 배치 지표 조회 API는 analytics의 집계 테이블만 읽는다.
- 일별 집계 배치만 원천 도메인의 집계 조회 contract를 부른다.
- 배치 지표 조회는 다른 업무 도메인을 부르지 않는다. 리포트 소유 확인도 리포트 행의 `owner_id`로 한다(#394). 점주 캠페인 퍼널도 같다(#1499). 배치에서는 `CampaignReportStep`이 같은 메서드로 리포트 행에 저장할 점주와 가게를 읽는다(#426, #625).
- 확정 리포트의 노출, 발급, 사용 건수는 퍼널 이벤트 로그가 아니라 원천 도메인의 집계 조회에서 온다.
- `event_log`는 활성 회원과 퍼널 분석에 사용한다. 원천 업무의 확정 건수와 일치한다고 보장하지 않는다.
- 모든 영업일과 시계열 버킷은 `Asia/Seoul` 기준이다.

## 3. 시계열 규약

이 절은 배치 지표 조회에 적용한다. 점주 캠페인 퍼널의 요청과 계산 규약은 [API 명세](../../api-spec/analytics-api-spec.md#점주-캠페인-퍼널)를 따른다.

| `period` | 최대 범위 | 버킷 |
|---|---|---|
| `DAILY` | 92일 | 영업일 |
| `WEEKLY` | 53주 | 월요일부터 일요일 |
| `MONTHLY` | 13개월 | 달력 월 |

`from`이 `to`보다 늦거나 최대 범위를 넘으면 `ANALYTICS-001`이다. 결과가 없는 버킷도 응답에 포함하고 값은 0으로 채운다. 비율의 분모가 0이면 `null`이다.

누적 값은 버킷 마지막 날 값을 쓰고 건수와 금액은 합산한다. 일평균 값은 일별 값을 더한 뒤 포함한 영업일 수로 나눈다. 비율과 단가는 합산된 분자와 분모로 다시 계산한다.

시계열 항목의 상태는 `BatchExecutionQueryService`가 반환한 `DAILY_AGGREGATION` 실행 기록으로 만든다. 성공한 날짜는 `FINAL`, 아직 확정되지 않은 날짜는 `IN_PROGRESS`다. `aggregatedAt`은 마지막 성공 시각이다.

실행과 조회가 함께 사용하는 작업 식별자의 소유 위치는 [구조와 동작 설계](./analytics_구조와_동작_설계.md#규칙을-두는-곳)를 따른다.

## 4. API와 저장 원천

| API | analytics 저장 원천 | 배치 원천 |
|---|---|---|
| A-01 회원 지표 | `daily_member_analytics` | `MemberStatsQueryService`, `AdservingStatsQueryService`, `event_log` |
| A-02 가게 지표 | `daily_store_analytics` | `StoreStatsQueryService`, `CampaignStatsQueryService` |
| A-03 퍼널 | 전용 `daily_funnel_analytics` | `AdservingStatsQueryService`, `CouponStatsQueryService` |
| A-05 재집계 | 운영 실행 기록, `aggregation_pending_date` | `DailyAggregationRunner` |
| A-06 실행 이력 | 운영 `batch_execution_log` | `BatchExecutionQueryService` |
| A-07 매출 | `daily_settlement_analytics` | `BillingStatsQueryService` |
| A-09 무효 노출 | `daily_invalid_analytics` | `AdservingStatsQueryService` |
| A-10 캠페인 경고 | `daily_campaign_fraud_analytics` | `AdservingStatsQueryService` |
| A-12 회원 사용 통계 | `daily_member_usage` | `CouponStatsQueryService`, `MemberStatsQueryService`, `AdservingStatsQueryService` |
| A-13 이벤트 수집 | `event_log` | HTTP 요청 |
| 점주 캠페인 퍼널 | `campaign_daily_report`, 운영 실행 기록 | 캠페인 리포트 집계 |
| A-14 관리자 캠페인 리포트 | `campaign_daily_report` | `CampaignReportStep` |
| 점주 캠페인 리포트 | `campaign_daily_report`와 자식 4종 | 캠페인 리포트 집계 |

## 5. 대시보드

### 점주 일별 리포트 조회

[점주 일별 리포트 API 명세](../../api-spec/analytics-api-spec.md#점주-일별-리포트)의 조회는 `OwnerReportQueryService`가 맡는다. `OwnerReportQueryRepository`는 `campaign_daily_report`의 `(owner_id, business_date)` 인덱스로 로그인한 점주의 기간 내 행을 읽는다. 다른 도메인은 호출하지 않는다.

소유 확인은 [아키텍처 설계 2.2](../../architecture/런치캐치_도메인_구조와_의존성_설계.md#22-그래프)에 따라 리포트에 저장된 `owner_id`로 한다. `owner_id`가 없는 기존 행은 반환하지 않는다.

조회는 저장된 일별 지표를 그대로 반환하고 응답 항목의 소진액을 합산한다. 요청마다 집계하거나 원천 데이터로 보완하지 않는다.

확정(`FINALIZED`)된 행만 반환한다(#895). 명세는 아직 집계되지 않은 날의 항목을 만들지 않는다고 정했고, 화면은 항목이 없는 오늘을 "집계 중" 으로 그린다. 앱은 당일을 집계하지 않아 `AGGREGATING` 행을 쓰지 않지만, 데이터나 다른 기능이 그 행을 넣어도 0 으로 나가지 않게 조회에서 거른다.

그 행은 `CampaignReportStep`이 채운다(9장).

### 회원 지표

신규, 탈퇴, 누적, 정지 회원은 `MemberStatsQueryService`가 영업일 기준으로 계산한다. 활성 회원은 광고 서빙에서 그 영업일에 유효 노출을 받거나 스와이프한 회원과 그날 `event_log`에 노출과 스와이프가 아닌 이벤트를 남긴 회원을 합쳐 중복을 제거해 센다(#1498, #33). 정지 회원은 집계할 때 `SUSPENDED` 상태이고 그날 말까지 정지된 회원이다.

### 가게 지표

신규 가게는 그날 최종 등록한 가게다. 누적 가게는 그날 말까지 최종 등록한 가게 수다. 폐업이나 점주 상태와 무관하게 최종 등록 이력은 누적에 남는다. 카테고리는 현재 값을 사용하며 과거 분류 이력은 두지 않는다.

### 퍼널

유효·무효 노출은 `AdservingStatsQueryService`, 발급·사용은 `CouponStatsQueryService.dailyCampaignStats`의 확정 건수를 사용한다. 찜은 `AdservingStatsQueryService`의 캠페인별 `wishCount` 를 더한다(#33).

A-03은 전용 `daily_funnel_analytics`에 영업일당 한 행으로 저장한다. `FunnelMetricsStep`이 `FunnelAnalyticsRepository`로 저장하고 `FunnelQueryService`가 조회한다. 이전의 캠페인 리포트 합산안은 채택하지 않는다. 캠페인을 확인할 수 없는 무효 노출도 플랫폼 합계에 들어가야 하고 캠페인 리포트 구현을 선행 조건으로 만들 필요가 없기 때문이다.

이 단계는 노출과 찜을 광고 서빙 집계 조회에서, 발급·사용을 쿠폰 집계 조회에서 받는다. 광고 서빙의 `swipe_log`가 재집계 한계와 같은 13개월을 보관해 지난 날짜를 다시 집계해도 찜 수가 0으로 덮이지 않는다(#33). 찜 수는 그날 피드 카드에서 찜한 건수라 현재 찜 목록 개수와 다르다.

전용 테이블은 `V6__analytics_funnel.sql`이 만든다. 처음에는 V4 였지만 V5 가 먼저 병합되어 개발 DB 에 적용된 뒤라 V6 으로 옮겼다. V4 는 비워 둔다.

처음에는 `daily_segment_analytics`를 원천으로 적었다. 이 테이블은 A-04(카테고리·지역별 분해)를 위해 `(category_code, region)`을 키로 만든 것이고 `region`이 NOT NULL이다. 가게에 지역 값을 두지 않기로 해서(#364) 쓸 수 없다. A-04용 `daily_segment_analytics`와 A-08용 `daily_owner_spend`는 채우는 단계가 없어 비어 있지만 폐기하지 않고 남겨 둔다.

## 6. 매출과 소진액

`SpendFormula`는 아래 계산을 한 곳에서 제공한다.

```text
캠페인 소진액 = 판정의 BILLED 단가 합 - 캠페인에 연결된 양수 ADJUST 합
플랫폼 소진액 = 캠페인 소진액 합 - 캠페인 없는 양수 ADJUST 합
```

소진액은 정정액이 차감액보다 크면 음수가 될 수 있다. 0으로 자르지 않는다. 매출과 캠페인 리포트가 같은 계산을 사용한다.

`unspentBalance`는 기간 마지막 날의 미소진 잔액이다. 충전, 소진, 조정, 환불은 기간 합계다. 예약과 해제는 API 응답에 포함하지 않고 정합성 검증에만 사용한다.

## 7. 부정 관리

무효 노출 사유는 `EXPIRED_OR_UNKNOWN`, `NOT_OWNER` 두 가지다. 미과금 노출은 무효 노출이 아니라 유효 노출 안의 과금 상태다.

`daily_invalid_analytics`에는 (캠페인, 회원, 사유) 행만 저장한다. A-09의 필터와 사유별 합계는 조회할 때 `GROUP BY`로 합산한다. 플랫폼, 캠페인, 회원 합계 행은 두지 않는다. 합계 행을 섞어 더하면 이중으로 계산되기 때문이다.

집중 경고는 캠페인과 영업일 단위로 판정한다.

```text
validCount >= minimumImpressions
topMembersShare > concentrationShare
```

설계의 초기 설정은 상위 5명, 점유율 0.5, 최소 유효 노출 100건이며 analytics의 설정값으로 둔다. 설정은 `AnalyticsFraudProperties`이고 범위를 벗어나면 기동이 실패한다. 판정은 `FraudMetricsStep`이 영업일마다 한다. 기간 조회는 하루라도 집중 경고가 있으면 `true`이고 `topMembersShare`는 기간 중 가장 높은 하루 값이다.

무효 비율은 `invalidCount / validCount`로 계산한다(요구사항 BR-054). `validCount`가 0이면 `null`이다. 비율은 1을 넘을 수 있다.

```text
invalidCount >= minimumInvalidCount
AND (validCount == 0 OR invalidCount / validCount > 0.20)
```

최소 무효 건수의 초기 설정은 100건이며 analytics의 설정값이다. 없는 캠페인 ID와 정상 만료가 만드는 소량의 무효로 경고가 쏟아지지 않게 하는 값이다. 유효가 0이고 무효가 있는 캠페인도 같은 경고로 띄우고 비율만 `null`이다. 기간 조회는 합계로 판정한다.

유효 100·무효 21이면 비율은 21%라 경고한다. `invalidCount / (validCount + invalidCount)`였다면 약 17.4%라 경고하지 않았다. 분모가 바뀌면 같은 데이터의 경고 여부가 바뀌므로 화면 계약의 최종 확인(R-25)은 남아 있다.

날짜별로 판정하므로 한 달에 걸쳐 조금씩 나눠 소진시키는 공격은 놓칠 수 있다. 기간 전체의 회원별 노출을 보관하지 않기 때문이다. 화면은 무효 비율 경고와 함께 본다.

A-09와 A-10의 `from`, `to`는 필수이고 기간은 최대 31일이다. A-10은 `daily_campaign_fraud_analytics`를 캠페인마다 기간 합계 한 행으로 읽은 뒤 서비스에서 경고를 판정하고 정렬하고 쪽을 나눈다. 무효 비율 식을 SQL에 한 번 더 쓰지 않으려는 선택이다. 경고가 걸린 캠페인은 많아야 수천이라 메모리에서 처리한다. 비율이 없는 경고(유효 노출 0)는 `invalidRatio` 내림차순에서 맨 앞에 둔다. 응답에 `storeId`는 없다. 분석이 가게를 소유하지 않고 화면이 쓰지 않는다.

## 8. 회원 사용 통계

`daily_member_usage`는 영업일과 회원별 찜 수, 사용 수, 확정 할인액을 저장한다. 사용 수와 확정 할인액은 유실 가능한 퍼널 이벤트가 아니라 `CouponStatsQueryService`가 반환한 쿠폰 확정 기록으로 계산한다. 찜 수는 `AdservingStatsQueryService.memberWishCounts` 로 받는다(#33).

A-12 설계는 회원의 모든 일별 행을 합산한다. `daily_member_usage`는 13개월 삭제 대상에서 제외하고 탈퇴 회원 행도 유지한다. 탈퇴 회원의 행은 지우지 않는다. 회원 도메인이 탈퇴 회원 ID 목록을 내주지 않고 요구사항에 삭제 규칙이 없으며, 탈퇴 회원은 로그인하지 못해 A-12를 볼 수 없다.

`MemberUsageStep`(`@Order(700)`)이 `CouponStatsQueryService.dailyMemberStats`의 `usedCount`와 `discountAmount`, `AdservingStatsQueryService.memberWishCounts`의 그날 찜 수를 `member_id`로 합쳐 `daily_member_usage`에 회원마다 한 행을 쓴다. 사용도 찜도 없는 회원은 행이 없다. 다시 집계하면 그날 행을 지우고 넣는다.

A-12(`MemberUsageStatsQueryService`)는 본인의 `daily_member_usage` 전체 행을 날짜 범위 없이 합산하고 행이 없으면 세 값을 `0`으로 내린다. 자기 집계 표만 읽고 다른 도메인을 부르지 않는다. 가게 상세에서 한 찜은 `swipe_log`에 들어가지 않아 피드 카드의 찜만 센다.

## 9. 캠페인 리포트

`CampaignReportStep`(`@Order(600)`, #625)이 `campaign_daily_report`와 자식 테이블 셋(사유, 시간대, 슬롯)을 채운다. 컬럼별 원천은 아래와 같다.

| 값 | 원천 |
|---|---|
| 하루 예산, 단가 | `BillingStatsQueryService.dailyBudgets` |
| 과금액, 정정액, 소진액 | `BillingStatsQueryService.ledgerSums`의 캠페인별 소진 합(판정의 `BILLED` 단가 합, 부호를 뒤집는다)과 양수 `ADJUST` 합. 소진액은 `SpendFormula`로 계산하고 음수를 허용한다 |
| 과금 노출, 미과금 사유 넷 | `BillingStatsQueryService.billingCounts`(`BILLED`, `NOT_BILLED_BUDGET`, `NOT_BILLED_PAUSED`, `NOT_BILLED_NO_PLAN`, `NOT_BILLED_CLOSED`) |
| 쿠폰 소진 뒤 노출, 무효 사유, 시간대, 슬롯 | `AdservingStatsQueryService.campaignStats` |
| 찜 | `AdservingStatsQueryService.campaignStats`의 `wishCount`(#33) |
| 패스 | `AdservingStatsQueryService.campaignStats`의 `passCount`. 점주 캠페인 퍼널만 읽는다(#1499, #33) |
| 발급, 사용 | `CouponStatsQueryService.dailyCampaignStats` |
| 점주와 가게 | `CampaignQueryService.findAllById`로 읽어 행에 저장한다(#426). 조회는 이 값으로 소유를 확인한다 |

* 대상 캠페인은 위 원천 중 하나라도 그날 값이 있는 캠페인이다. 없는 원천은 0으로 채운다.
* `findAllById`가 돌려주지 않은 캠페인 ID는 행을 만들지 않는다. 무효 노출(`EXPIRED_OR_UNKNOWN`)은 요청이 보낸 캠페인 ID라 없는 캠페인일 수 있고, 점주를 모르는 행은 어느 점주에게도 보이지 않는다.
* **유효 노출은 과금 노출과 미과금 노출의 합으로 저장한다.** 미과금은 정산의 네 사유와 쿠폰 소진 뒤 노출이다. 영업일 마감 뒤 판정(`NOT_BILLED_CLOSED`)은 과금 노출과 소진액에는 넣지 않는다. 표의 CHECK가 `유효 = 과금 + 미과금`을 요구해서, 광고 서빙의 `validCount`를 그대로 넣으면 원천끼리 어긋난 날 공개가 거부되고 그날 집계 전체가 실패한다. 어긋난 캠페인 수는 `analytics_consistency_violations{check="CAMPAIGN_REPORT_VALID_IMPRESSION"}`과 `CAMPAIGN_REPORT_VALID_IMPRESSION_MISMATCH` 로그로 남기고 값을 고치지 않는다. 시간대와 슬롯은 광고 서빙 값 그대로라 그날은 합이 유효 노출과 다를 수 있다.
* `budget_spend_rate`는 `소진액 ÷ 하루 예산`을 소수점 여섯 자리로 반올림한다. 하루 예산이 0이면 0으로 저장하고 조회가 `null`로 내린다.
* 사유, 시간대, 슬롯은 건수가 0이면 행이 없다.
* 슬롯은 광고 서빙이 붙인 이름표를 그대로 받아 이름표마다 한 행으로 남긴다. 이름표 목록을 알지 않아 피드 구성이 바뀌어도 집계 코드와 표를 바꾸지 않는다. 표의 CHECK 는 이름표의 모양만 막는다(V7).

리포트 행은 지우지 않고 `(campaign_id, business_date)`로 갱신해 ID를 유지한다. 자식 표는 그날 리포트에 딸린 행을 지우고 다시 넣는다. 집계가 끝나면 리포트는 `FINALIZED`다. `finalized_at`은 처음 확정한 시각으로 두고 다시 집계해도 바꾸지 않는다. 당일은 집계하지 않으므로 행이 없다.

확정 뒤 공개 지표가 바뀌면 `CampaignReportStep`이 변경 전후 JSON과 사유를 `campaign_daily_report_history`에 남긴다(#632). 공개 트랜잭션 안에서 덮어쓰기 전의 확정 행을 읽어 새 값과 비교한다.

* 패스 수는 공개 지표가 아니다. 일별 응답에 없는 값이라 패스 수만 바뀐 재집계는 이력을 남기지 않는다.
* 공개 지표는 리포트 본문의 13개다. 하루 예산, 단가, 과금액, 정정액, 소진액, 소진율, 유효, 과금, 미과금, 무효 노출, 찜, 발급, 사용이다. 사유별, 시간대, 슬롯 건수는 비교하지 않는다. 점주에게 보이지 않는 시간대 변화만으로 차수가 오르지 않게 한다.
* 변경 전후 JSON은 13개를 모두 담고 키는 일별 응답 필드 이름이다. 한 차수만 읽어도 그때의 상태 전체를 복원할 수 있다. 소진율은 저장된 값 그대로라 하루 예산이 0이면 `0`이다.
* 차수는 그 리포트의 마지막 차수에 1을 더한 값이다. 같은 날짜는 실행 행을 잡은 시도 하나만 공개하므로 차수가 겹치지 않는다.
* 처음 확정하는 행과 값이 같은 재집계는 이력을 남기지 않는다. #632 이전에 다시 집계된 날짜는 변경 전 값이 남지 않는다.
* 사유는 실행 사유가 아니라 바뀐 값으로 가른다. 실행 사유를 넘기려면 `AggregationStep`과 실행기를 바꿔야 하고, ops 관리자 재실행과 이어받기가 같은 `DailyAggregationJob.run`으로 들어와 수동 실행을 다 가르지도 못한다. 명세의 `reason`은 값 목록이 없는 자유 문자열이다.

| 사유 | 언제 |
|---|---|
| `LATE_EVENT` | 정정액 밖의 공개 지표만 바뀌었다. 늦게 확정된 원천이 반영된 것이다. 집계 뒤에 기록된 마감 미과금이 전전일 재집계로 들어온 경우가 그 예다 |
| `OVERCHARGE_REVERSAL` | 정정액(`refunded_amount`)이 바뀌었다. 과거 과금의 양수 ADJUST가 반영된 것이다 |
| `MANUAL_RECALCULATION` | 남기지 않는다. 수동 재집계로 바뀐 값도 위 둘 중 하나로 남는다 |

리포트의 연결 정보를 위한 새 집계 contract는 만들지 않는다. 연결 정보는 집계 수치가 아니라 리포트 행에 저장할 값이라 `CampaignStatsQueryService`에 메서드를 더하지 않는다(#426). 배치가 집계 조회가 아닌 `CampaignQueryService`를 부르는 예외는 [아키텍처 설계 2.1 규칙 4](../../architecture/런치캐치_도메인_구조와_의존성_설계.md#21-의존-규칙)가 소유한다.

### A-14 관리자 캠페인 리포트

`CampaignReportQueryService`가 `campaign_daily_report`의 확정(`FINALIZED`)된 행을 캠페인마다 `SUM(spent_amount)`, `SUM(valid_impression_count)`로 합한다. 집계 중인 행은 확정 전 값이라 합하지 않는다(#895). 기간이 없으면 그 캠페인의 모든 행을 합한다. `(campaign_id, business_date)` 유일 키가 조건을 받는다. 결과를 요청 순서로 다시 늘어놓고 행이 없는 캠페인은 0으로 채운다. `todayStatus`는 당일을 집계하지 않으므로 늘 `IN_PROGRESS`다. 다른 도메인은 부르지 않는다.

`campaignIds`는 문자열로 받아 서비스가 나누고 검사한다. 스프링이 목록 변환에 실패하거나 필수 파라미터가 빠지면 전역 처리기가 `COMMON-003`으로 답하는데 명세는 `COMMON-002`로 정했기 때문이다.

### 상세 캠페인 리포트

리포트 행의 `owner_id`로 소유를 확인한다(#394). 기간에 집계 행이 있고 소유 점주가 다르면 `403`, 집계 행이 없으면 빈 `items`다. 점주 일별 리포트는 요청에 캠페인 ID를 받지 않고 로그인한 점주의 모든 행만 읽는다. 점주 캠페인 퍼널도 같은 방법으로 소유를 확인한다.

정정이 가리키는 원래 영업일은 `SettlementMetricsStep`이 미처리 목록에 남긴다. 다음 실행에서 `CampaignReportStep`이 그 날짜의 리포트 값을 다시 쓰고, 정정액이 바뀌었으면 `OVERCHARGE_REVERSAL` 이력을 남긴다.

주와 월 응답은 건수와 금액을 합산한다. `budgetSpendRate`와 `costPerVisit`은 합산 값으로 다시 계산한다. `impressionUnitCost`는 주와 월 응답에서 `null`이다. 기간 안 마지막 확정 시각을 사용하고 하루라도 변경 이력이 있으면 변경됨으로 표시한다.

## 10. V2 저장 구조

| 변경 | 규칙 |
|---|---|
| `event_log.campaign_id`, `store_id` nullable | `map_view`, `wishlist_view`, `issue_open` 외 유형은 둘 다 필수 |
| `event_log.member_id` nullable | `issue_open`만 회원 없이 저장 가능 |
| 쿠폰 식별자 분리 | `coupon_event_id`, `member_coupon_id`를 유형별 CHECK로 제한 |
| `daily_settlement_analytics.positive_adjust_amount` | 소진액 계산에 사용하는 양수 ADJUST 합 |
| 소진액 CHECK 변경 | `daily_owner_spend`, `daily_segment_analytics`의 소진액에 음수를 허용 |
| 캠페인 리포트 차원 | `owner_id`, `store_id`와 `(owner_id, business_date)` 인덱스 추가 |
| `daily_campaign_fraud_analytics` | 캠페인과 영업일별 집중 경고 원천 |
| `daily_member_usage` | 회원과 영업일별 사용 통계 |
| `aggregation_pending_date` | 성공할 때까지 다시 처리할 영업일과 사유 |

`aggregation_pending_date.reason`은 `FAILED`, `SOURCE_NOT_READY`, `RERUN_UNAVAILABLE`, `ADJUSTED`만 허용한다.

`issue_id`는 새 쿠폰 식별자의 양쪽 쓰기와 읽기 전환이 끝날 때까지 유지한다. 기존 V1 행과 새 식별자를 사용하는 행을 함께 허용한다.

V2는 `campaign_daily_report.owner_id`와 `store_id`를 nullable로 추가했다. 기존 행은 `owner_id`가 비어 있을 수 있다. 점주 일별 조회는 로그인한 점주의 `owner_id`로 거르므로 소유 점주가 없는 행을 반환하지 않는다.

## 11. 성능

- 배치 지표 조회 API는 다른 도메인을 호출하지 않고 미리 계산한 집계 테이블을 읽는다.
- 관리자 목록은 요청당 최대 100건이고 캠페인 ID 일괄 조회는 최대 100개다.
- 배치는 원천 도메인에서 하루치로 묶은 결과만 받아 메모리에서 합친다.
- 공개 트랜잭션은 외부 호출 없이 analytics 테이블을 교체하는 시간만 유지한다.

### 점주 캠페인 퍼널

`CampaignFunnelController`는 인증한 점주 ID와 조회 조건을 `CampaignFunnelQueryService`에 전달한다. 서비스는 `BatchExecutionQueryService.findSucceededBusinessDates`로 기간 안에서 `DAILY_AGGREGATION`이 성공한 마지막 영업일을 찾아 종료일을 그날로 자른다. `CampaignReportQueryRepository.sumFunnel`이 `(campaign_id, business_date)` 유일 키로 그 범위의 확정 행을 최대 31행 읽어 다섯 숫자를 합하고 서비스가 비율을 계산한다.

* 종료일을 리포트 행이 아니라 실행 기록으로 자른다. 그날 활동이 없던 캠페인은 행이 없고, 일별 집계는 정산의 그날 확정 뒤에만 돌아 01:00보다 늦을 수 있다.
* 기간 가운데 집계가 실패한 날이 있으면 그날은 확정 행이 없어 0으로 들어간다. 응답 범위는 마지막 성공일까지라 그 날을 따로 알리지 않는다. 미처리 날짜는 다음 집계 실행이 다시 잡는다.
* 다섯 숫자가 모두 영업일 기준이라 같은 날까지 센다. 패스율의 분자와 분모가 다른 날까지 세어지지 않는다.
* 소유는 리포트 행의 `owner_id`로 확인한다. 그 점주의 행만 합하고 다른 점주의 행이 하나라도 있으면 `403`이다. `owner_id`가 비어 있는 V2 이전 행은 합하지도 세지도 않는다.

이전에는 `analytics.event`가 요청 때마다 `event_log`를 조건부 COUNT로 읽고 `CampaignQueryService.findAllById`로 소유를 확인했다(#509). 유효 노출을 `event_log`에 쓰지 않으려고(#1500) 원천을 리포트로 옮겼다. 노출, 발급, 사용의 뜻이 이벤트 수에서 원천 도메인의 확정 건수로 바뀌었고 오늘 값은 더 이상 보이지 않는다.

`AnalyticsSecurityConfig`가 이 경로의 OWNER 역할을 검사한다. `CampaignSecurityConfig`의 넓은 캠페인 경로에서는 이 경로만 제외해 보안 체인의 등록 순서에 의존하지 않는다.

## 12. 아직 정하지 못한 것

없다.
