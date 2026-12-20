# micro DB 노출 유입 한계 시험 결과

`db.t4g.micro` 가 정산 릴레이의 합격선(발행 지연 p99 5초)을 지키며 받을 수 있는 노출 유입을 계단으로 올려 잰다(#1502). 목표를 정하지 않고 DB 쪽 한계를 재서 트래픽 모델(#1419)에 넘긴다. `event_log` 쓰기를 줄인 뒤의 재측정은 [event_log 쓰기 감소 뒤 노출 유입 한계 시험 결과](./event_log_쓰기_감소_뒤_노출_유입_한계_시험_결과.md)(#1503)이고, 이 결과와 계단마다 맞댄다.

## 1. 조건

| 항목 | 값 |
|---|---|
| 시나리오 | `feed_impression`. 피드를 받고 받은 카드마다 노출을 보낸다. 피드 하나가 카드 약 10장이라 초당 피드 x 10 이 초당 노출이다 |
| 계단 | 초당 노출 150, 300, 500, 750(초당 피드 15, 30, 50, 75). 300, 150, 500, 750 순서로 돌았다. 300 이 깨져 그 아래를 찾으려고 150 을 더했다 |
| 회차 모양 | 데우기 4분, 램프업 1분, 유지 5분. 계단마다 `reset` 과 `prepare` 로 시작한다 |
| API 서버 | 묶지 않고 오토스케일링을 켠 채 잰다. 비교 상대가 없는 합격선 측정이다 |
| 환경 | 계단 전체를 새로 띄운 환경 하나에서 돈다. DB 의 EBS 대역폭 잔고가 30% 아래로 내려간 뒤의 계단은 무효로 둔다 |
| 판정 | 유지 구간의 릴레이 발행 지연 p99(`outbox_relay_publish_delay_seconds`, `relay="adserving.impression"`)가 5초 이하면 그 계단을 지킨 것으로 본다. 깨진 뒤에도 무너지는 모양을 보려고 750 까지 돌았다 |

## 2. 계단 요약

micro DB 의 한계는 초당 노출 300 과 500 사이다. 150 은 지켰고, 300 은 처리량은 따라갔지만 후보 예산 갱신이 도는 동안 꼬리가 길어져 깨졌다. 500 부터는 릴레이가 들어오는 양을 따라가지 못해 무너졌다.

| 초당 노출 | 판정 | 발행 지연 p99 | 릴레이가 초당 넘긴 노출 | 밀린 노출의 최대 | 버린 노출 | EBS 잔고(시작 → 끝) |
|---|---|---|---|---|---|---|
| 150 | 지킴 | 1.42초 | 149.7 | 41 | 0 | 84% → 79% |
| 300 | 깨짐 | 6.82초 | 300.0 | 196 | 0 | 98% → 88% |
| 500 | 깨짐 | 220.36초 | 133.3 | 59,825 | 18,317 | 72% → 56.5% |
| 750 | 깨짐 | 271.67초 | 49.1 | 64,847 | 128,509 | 46% → 28.5% |

값은 유지 구간 5분의 것이고 계단마다 `extra-hold.txt` 에 있다. 네 계단 모두 회차 앞 점검을 통과해 유효하다. 750 은 끝날 때 EBS 잔고가 30% 아래였지만 시작할 때 46% 라 무효로 두지 않았다.

**300 은 후보 예산 갱신이 깼다.** 300 의 유지 구간에 10분마다 도는 `CandidateBudgetRefreshJob` 이 한 번 걸쳤다. 유지 구간을 갱신 앞, 도중, 뒤로 나눠 쟀다.

| 300 계단 | 발행 지연 p50 | 발행 지연 p99 | 정산 차감 한 번의 평균 시간 |
|---|---|---|---|
| 갱신 앞 (3분 7초) | 0.73초 | 1.70초 | 0.095초 |
| 갱신 도중 (55초) | 4.57초 | 8.18초 | 1.171초 |
| 갱신 뒤 (53초) | 1.27초 | 4.25초 | 0.302초 |

갱신이 없을 때는 300 에서도 p99 가 합격선 안이다. 갱신은 오늘 후보 전부를 다시 쓰고, 그 50초 동안 같은 DB 를 쓰는 릴레이의 차감이 12배 느려졌다. 갱신 한 번의 시간은 150 에서 16.8초, 300 에서 49.7초로 부하를 따라 늘었다. 갱신이 바뀐 캠페인만 고치게 하는 일은 #1540 이 맡는다.

**500 과 750 은 갱신과 상관없이 무너졌다.** 두 계단의 유지 구간에는 갱신이 시작되지 않았다. 릴레이가 초당 넘긴 노출은 들어오는 양보다 훨씬 적었고, 750 에서는 500 보다도 줄었다. 노출 저장도 따라가지 못해 `ADSERVING_IMPRESSION_WRITE_FAILED` 가 나고 노출을 버렸다. 노출 저장과 릴레이와 퍼널 이벤트가 모두 같은 micro DB 에 쓰기 때문이다. 이 한계는 `event_log` 쓰기를 줄인 뒤(#1503)에 다시 잰다.

## 3. 회차별 결과

<!-- result:inflow-1502 -->
### lt1502-i150

`run` 이 회차마다 적는다(#1326). 유지 구간만 센다. 지연은 k6 가 본 성공한 요청의 p99 로, 오류는 k6 가 본 실패율로 판정한다(#1449). 분위수는 같은 uri 의 메서드를 합쳐 센다.
3회 묶음은 핵심 수치와 상세의 평균, 시간, 초당 값은 평균이고, 이름이 `_max`, `_inc`(건수)로 끝나거나 CPU 최대, 허용량 초과인 값은 가장 큰 값, 크레딧과 `_min` 은 가장 작은 값이다.

#### 핵심 수치(k6, 유지 구간)

통과 기준은 이 표로 판정한다. 성공 p50 / p95 / p99 는 성공한 요청(상태 200~399)만으로 낸 지연이고, 실패율에는 5xx 와 시간 초과, 앱에 닿기 전의 실패가 모두 든다. 실패 p99 는 판정에 쓰지 않는다.

| API(k6 꼬리표) | 회차 | 요청 | 초당 | 성공 p50 / p95 / p99 | 실패 | 실패율 | 실패 p99 |
|---|---|---|---|---|---|---|---|
| feed | lt1502-i150 | 4,500 | 15 | 33.9ms / 75.7ms / 218.0ms | 0 | 0.00% | 0.0ms |
| feed | lt1502-i300 | 9,000 | 30 | 31.1ms / 95.2ms / 538.5ms | 0 | 0.00% | 0.0ms |
| feed | lt1502-i500 | 15,000 | 50 | 36.0ms / 175.8ms / 376.1ms | 0 | 0.00% | 0.0ms |
| feed | lt1502-i750 | 22,481 | 74.9 | 40.3ms / 287.3ms / 635.7ms | 0 | 0.00% | 0.0ms |
| feed | **4회 평균** | 12,745.2 | 42.5 | 35.3ms / 158.5ms / 442.1ms | 0 | 0.00% | 0.0ms |
| impression | lt1502-i150 | 45,000 | 150 | 5.4ms / 7.1ms / 15.1ms | 0 | 0.00% | 0.0ms |
| impression | lt1502-i300 | 90,000 | 300 | 5.2ms / 7.8ms / 24.5ms | 0 | 0.00% | 0.0ms |
| impression | lt1502-i500 | 150,000 | 500 | 4.9ms / 105.5ms / 108.7ms | 0 | 0.00% | 0.0ms |
| impression | lt1502-i750 | 224,810 | 749.4 | 104.2ms / 111.8ms / 139.4ms | 0 | 0.00% | 0.0ms |
| impression | **4회 평균** | 127,452.5 | 424.8 | 29.9ms / 58.0ms / 71.9ms | 0 | 0.00% | 0.0ms |

#### 응답 상태 코드(k6, 유지 구간)

0 은 응답을 받지 못한 요청(시간 초과, 연결 실패)이다. 5xx 를 ALB 가 냈는지 API 서버가 냈는지는 k6 가 가를 수 없어 API 대시보드의 ALB 가 직접 낸 5xx 패널에서 본다.

| 요청 | 상태 | lt1502-i150 | lt1502-i300 | lt1502-i500 | lt1502-i750 |
|---|---|---|---|---|---|
| GET /v1/feed | 200 | 4,500 | 9,000 | 15,000 | 22,481 |
| POST /v1/impressions | 202 | 45,000 | 90,000 | 150,000 | 224,810 |

#### 데우기 확인(유지 구간의 첫 1분과 나머지, k6 성공 요청 p99)

데우기가 모자라면 첫 1분이 나머지보다 크다. 판정에는 쓰지 않는다(#1457).

| API | 회차 | 첫 1분 | 나머지 | 첫 1분 ÷ 나머지 |
|---|---|---|---|---|
| feed | lt1502-i150 | 124.0ms | 235.0ms | 0.53 |
| feed | lt1502-i300 | 302.0ms | 704.0ms | 0.43 |
| feed | lt1502-i500 | 294.0ms | 400.0ms | 0.73 |
| feed | lt1502-i750 | 1.62초 | 560.0ms | 2.90 |
| impression | lt1502-i150 | 12.0ms | 16.0ms | 0.75 |
| impression | lt1502-i300 | 19.0ms | 32.0ms | 0.59 |
| impression | lt1502-i500 | 18.0ms | 114.0ms | 0.16 |
| impression | lt1502-i750 | 386.0ms | 136.0ms | 2.84 |

#### 상세

| 뜻 | 지표 | lt1502-i150 | lt1502-i300 | lt1502-i500 | lt1502-i750 | 4회 묶음 |
|---|---|---|---|---|---|---|
| DB 연결을 기다린 요청 수의 최대(API 서버 합) | `hikari_pending_max` | 0 | 0 | 0 | 1 | 1 |
| 쓰고 있는 DB 연결 수의 최대(API 서버 합) | `hikari_active_max` | 3 | 5 | 14 | 19 | 19 |
| DB 연결을 얻지 못하고 시간이 초과된 수 | `hikari_timeout_inc` | 0 | 0 | 0 | 0 | 0 |
| DB 연결을 얻는 데 걸린 평균 시간(ms) | `hikari_acquire_avg_ms` | 0.096 | 0.334 | 0.751 | 2.548 | 0.932 |
| DB 연결을 빌려 쓴 평균 시간(ms) | `hikari_usage_avg_ms` | 13.091 | 18.166 | 42.78 | 66.83 | 35.217 |
| MySQL 의 초당 커밋 수 | `mysql_commit_per_s` | 35.326 | 49.585 | 61.176 | 79.626 | 56.428 |
| MySQL 의 초당 INSERT 수 | `mysql_insert_per_s` | 36.903 | 53.002 | 36.456 | 31.795 | 39.539 |
| MySQL 에서 동시에 실행 중인 스레드 수의 최대 | `mysql_threads_running_max` | 5 | 18 | 16 | 27 | 27 |
| API 서버 JVM 의 CPU 사용률 평균(1 이 한도 전부, API 서버 평균) | `app_cpu_avg` | 0.241 | 0.288 | 0.315 | 0.412 | 0.314 |
| 앱 JVM 의 CPU 사용률 최대(1 이 한도 전부) | `app_cpu_max` | 0.564 | 0.6 | 0.698 | 0.944 | 0.944 |
| 부하 생성기 CPU 사용률(1분 평균)의 최대(%). 회차의 무효 판정에 쓴다 | `loadgen_cpu_max_pct` | 2.951 | 5.091 | 7.524 | 10.654 | 10.654 |
| 피드로 내보낸 카드 수 | `served_cards_inc` | 70,037.169 | 137,029.097 | 228,632.004 | 343,578.52 | 343,578.52 |
| 서빙 로그를 쓰다 실패해 버린 행 수 | `serve_log_failed_inc` | 0 | 0 | 0 | 0 | 0 |
| 서빙 로그 대기열이 차 버린 카드 수 | `serve_log_dropped_inc` | 0 | 0 | 0 | 0 | 0 |
| 정산에 넘기지 않은 노출 수의 최대 | `impression_dispatch_backlog_max` | 73 | 196 | 59,825 | 64,847 | 64,847 |
| 노출 저장 대기열 길이의 최대(API 서버 합) | `impression_queue_max` | 4 | 68 | 20,000 | 30,000 | 30,000 |
| 노출 저장 대기열이 차 버린 노출 수 | `impression_dropped_inc` | 0 | 0 | 19,027.507 | 126,955.604 | 126,955.604 |
| 노출 묶음 쓰기가 실패한 횟수(다시 쓴다) | `impression_write_failed_inc` | 0 | 0 | 4.023 | 37.62 | 37.62 |
| 다시 써도 실패해 버린 노출 수 | `impression_write_lost_inc` | 0 | 0 | 0 | 0 | 0 |
| 릴레이가 정산 차감 한 번에 걸린 평균 시간(초) | `relay_deduct_avg_s` | 0.056 | 0.123 | 0.407 | 1.011 | 0.399 |
| 릴레이가 초당 정산에 넘긴 노출 수 | `relay_deduct_rows_per_s` | 116.1 | 227.444 | 197.048 | 185.486 | 181.519 |
| - | `rds_CPUUtilization` | 24.484 | 40.143 | 41.883 | 41.735 | 41.883 |
| - | `rds_CPUCreditBalance` | 0 | 0 | 0 | 0 | 0 |
| - | `valkey_lunchcatch-lt-cache-001_EngineCPUUtilization` | 5.865 | 9.208 | 12.171 | 13.602 | 13.602 |
| - | `valkey_lunchcatch-lt-cache-001_CPUCreditBalance` | 7.243 | 5.077 | 10.173 | 11.322 | 5.077 |
| - | `valkey_lunchcatch-lt-cache-001_NetworkBandwidthInAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |
| - | `valkey_lunchcatch-lt-cache-001_NetworkBandwidthOutAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |
| - | `valkey_lunchcatch-lt-cache-002_EngineCPUUtilization` | 2.566 | 3.837 | 4.948 | 4.599 | 4.948 |
| - | `valkey_lunchcatch-lt-cache-002_CPUCreditBalance` | 8.144 | 5.25 | 11.815 | 14.06 | 5.25 |
| - | `valkey_lunchcatch-lt-cache-002_NetworkBandwidthInAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |
| - | `valkey_lunchcatch-lt-cache-002_NetworkBandwidthOutAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |

<details><summary><b>lt1502-i150</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1502-i150 2. API](inflow-1502/lt1502-i150/dashboards/2._서비스/2._API.png)
![lt1502-i150 1. 광고 서빙](inflow-1502/lt1502-i150/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1502/lt1502-i150/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1502/lt1502-i150/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1502/lt1502-i150/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1502/lt1502-i150/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1502/lt1502-i150/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1502/lt1502-i150/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1502/lt1502-i150/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1502/lt1502-i150/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1502/lt1502-i150/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1502/lt1502-i150/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 218.0ms | 안 넘음 | - |
| POST /v1/impressions | 500.0ms(설정) | 15.1ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 1.42초 | 안 넘음 | 미발행 최대 41, 가장 오래 기다린 미발행 1.3초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 30.9ms | 안 넘음 | 대기열 최대 4 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 있음 | 16.82초 | 안 넘음 |
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 547.4ms | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 32.3ms | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 20.1ms | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 7시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>

<details><summary><b>lt1502-i300</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1502-i300 2. API](inflow-1502/lt1502-i300/dashboards/2._서비스/2._API.png)
![lt1502-i300 1. 광고 서빙](inflow-1502/lt1502-i300/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1502/lt1502-i300/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1502/lt1502-i300/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1502/lt1502-i300/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1502/lt1502-i300/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1502/lt1502-i300/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1502/lt1502-i300/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1502/lt1502-i300/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1502/lt1502-i300/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1502/lt1502-i300/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1502/lt1502-i300/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 538.5ms | **넘음** | - |
| POST /v1/impressions | 500.0ms(설정) | 24.5ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 6.82초 | **넘음** | 미발행 최대 196, 가장 오래 기다린 미발행 2.2초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 439.1ms | 안 넘음 | 대기열 최대 68 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 315.7ms | 안 넘음 | 대기열 최대 5 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 있음 | 49.71초 | 안 넘음 |
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 1.48초 | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 717.5ms | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 219.9ms | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 7시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>

<details><summary><b>lt1502-i500</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1502-i500 2. API](inflow-1502/lt1502-i500/dashboards/2._서비스/2._API.png)
![lt1502-i500 1. 광고 서빙](inflow-1502/lt1502-i500/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1502/lt1502-i500/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1502/lt1502-i500/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1502/lt1502-i500/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1502/lt1502-i500/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1502/lt1502-i500/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1502/lt1502-i500/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1502/lt1502-i500/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1502/lt1502-i500/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1502/lt1502-i500/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1502/lt1502-i500/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 376.1ms | **넘음** | - |
| POST /v1/impressions | 500.0ms(설정) | 108.7ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 3분 40초 | **넘음** | 미발행 최대 59825, 가장 오래 기다린 미발행 220.5초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 1분 28초 | **넘음** | 대기열 최대 20000 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 41.47초 | **넘음** | 대기열 최대 1860 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 있음 | 21.97초 | 안 넘음 |
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 731.5ms | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 1.38초 | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 570.7ms | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 7시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>

<details><summary><b>lt1502-i750</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1502-i750 2. API](inflow-1502/lt1502-i750/dashboards/2._서비스/2._API.png)
![lt1502-i750 1. 광고 서빙](inflow-1502/lt1502-i750/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1502/lt1502-i750/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1502/lt1502-i750/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1502/lt1502-i750/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1502/lt1502-i750/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1502/lt1502-i750/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1502/lt1502-i750/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1502/lt1502-i750/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1502/lt1502-i750/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1502/lt1502-i750/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1502/lt1502-i750/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 635.7ms | **넘음** | - |
| POST /v1/impressions | 500.0ms(설정) | 139.4ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 4분 32초 | **넘음** | 미발행 최대 64847, 가장 오래 기다린 미발행 304.1초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 2분 50초 | **넘음** | 대기열 최대 30000 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 2분 20초 | **넘음** | 대기열 최대 10323 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 1.85초 | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 1.68초 | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 729.2ms | - |
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 없음 | - | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 7시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>
<!-- /result:inflow-1502 -->

## 4. 경고 로그

| 회차 | 수준 | 이벤트 | 건수 |
|---|---|---|---|
| lt1502-i150 | - | 없음 | 0 |
| lt1502-i150 | 수집 | APP_SCRAPE_MISSED | 25 |
| lt1502-i150 | 수집 | BATCH_SCRAPE_MISSED | 0 |
| lt1502-i300 | - | 없음 | 0 |
| lt1502-i300 | 수집 | APP_SCRAPE_MISSED | 38 |
| lt1502-i300 | 수집 | BATCH_SCRAPE_MISSED | 0 |
| lt1502-i500 | ERROR | ADSERVING_IMPRESSION_WRITE_FAILED | 4 |
| lt1502-i500 | 수집 | APP_SCRAPE_MISSED | 36 |
| lt1502-i500 | 수집 | BATCH_SCRAPE_MISSED | 0 |
| lt1502-i750 | ERROR | ADSERVING_IMPRESSION_WRITE_FAILED | 38 |
| lt1502-i750 | 수집 | APP_SCRAPE_MISSED | 0 |
| lt1502-i750 | 수집 | BATCH_SCRAPE_MISSED | 0 |
