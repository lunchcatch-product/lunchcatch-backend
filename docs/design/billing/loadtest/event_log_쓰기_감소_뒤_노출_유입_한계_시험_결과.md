# event_log 쓰기 감소 뒤 노출 유입 한계 시험 결과

`event_log` 쓰기를 줄인 뒤 `db.t4g.micro` 가 정산 릴레이의 합격선(발행 지연 p99 5초)을 지키며 받을 수 있는 노출 유입을 다시 잰다(#1503). 줄이기 전의 측정은 [micro DB 노출 유입 한계 시험 결과](./micro_DB_노출_유입_한계_시험_결과.md)(#1502)이고, 이 문서는 그 결과와 계단마다 맞댄다.

## 1. 조건

조건은 #1502 와 같다. 다른 것은 이미지와, 그 사이 병합된 변경뿐이다.

| 항목 | 값 |
|---|---|
| 시나리오 | `feed_impression`. 피드를 받고 받은 카드마다 노출을 보낸다. 피드 하나가 카드 약 10장이라 초당 피드 x 10 이 초당 노출이다 |
| 계단 | 초당 노출 300, 150, 500, 750(초당 피드 30, 15, 50, 75). #1502 와 같은 순서로 돌았다. 750 도 지키면 1,000 을 더 돈다 |
| 회차 모양 | 데우기 4분, 램프업 1분, 유지 5분. 계단마다 `reset` 과 `prepare` 로 시작한다 |
| API 서버 | 묶지 않고 오토스케일링을 켠 채 잰다. 계단마다 그룹의 모든 서버가 InService/Healthy 이고 진행 중인 활동이 없을 때 시작한다 |
| 환경 | 계단 전체를 새로 띄운 환경 하나에서 돈다. DB 의 EBS 대역폭 잔고가 30% 아래로 내려간 뒤의 계단은 무효로 두고 다음 환경에서 다시 잰다 |
| 판정 | 유지 구간의 릴레이 발행 지연 p99(`outbox_relay_publish_delay_seconds`, `relay="adserving.impression"`)가 5초 이하면 그 계단을 지킨 것으로 본다 |
| 이미지 | `f6800976`(#1501 이 병합된 develop). `LOADTEST_REF` 에도 같은 커밋을 40자로 준다 |

**#1502 뒤에 바뀐 것.** 이 측정이 보려는 변경은 둘이다.

- #1500: 유효 노출을 `event_log` 에 쓰지 않는다
- #1501: `event_log` 에서 읽기가 쓰지 않는 인덱스 둘을 지운다

아래 변경도 #1502 뒤에 병합되어 이 측정에 섞인다. 계단마다의 차이를 위 둘만의 효과로 읽지 않는다.

- #1547: 후보 예산 갱신이 바뀐 행만 쓴다. #1502 의 300 계단을 깨뜨린 꼬리가 이 갱신이었다
- #1540: 충전 재예약은 그 후보만 바로 고치고 후보 예산 갱신은 1시간마다 돈다

## 2. 계단 요약

줄인 뒤에도 micro DB 의 한계는 초당 노출 300 과 500 사이다. 합격선을 지킨 가장 높은 계단은 300 으로, #1502 에서 깨졌던 300 을 이번에는 지켰다. 500 은 여전히 깨졌고 750 이 깨져 1,000 은 돌지 않았다.

| 초당 노출 | 판정 | 발행 지연 p99 | 릴레이가 초당 넘긴 노출 | 밀린 노출의 최대 | 버린 노출 | EBS 잔고(시작 → 끝) |
|---|---|---|---|---|---|---|
| 150 | 지킴 | 1.42초 (#1502 1.42초) | 149.5 (149.7) | 37 (41) | 0 (0) | 89.5% → 85.5% |
| 300 | 지킴 | 1.65초 (#1502 6.82초) | 299.7 (300.0) | 156 (196) | 0 (0) | 99% → 95% |
| 500 | 깨짐 | 108.21초 (#1502 220.36초) | 316.2 (133.3) | 46,879 (59,825) | 0 (18,317) | 83% → 70.7% |
| 750 | 깨짐 | 349.10초 (#1502 271.67초) | 66.7 (49.1) | 124,382 (64,847) | 47,317 (128,509) | 57% → 34.3% |

괄호 안은 #1502 의 같은 계단이다. 값은 유지 구간 5분의 것이고 계단마다 `extra-hold.txt` 에 있다. 네 계단 모두 시작할 때 EBS 잔고가 30% 위라 유효하다.

**300 을 지킨 것은 #1500, #1501 만의 효과로 읽지 않는다.** #1502 의 300 은 후보 예산 갱신이 유지 구간에 걸쳐 깨졌고, 갱신을 뺀 구간의 p99 는 1.70초로 이미 합격선 안이었다. 이번 300 의 유지 구간에는 갱신이 돌지 않았다(#1540 으로 1시간마다 돈다). 갱신이 걸친 것은 150 이고, 한 번에 3.57초가 걸렸다. #1502 의 150 에서는 16.8초였다. #1547 로 갱신이 가벼워졌으니 300 에 걸쳐도 #1502 만큼 꼬리를 늘리지 않을 것으로 보지만, 이번 측정이 그것을 직접 재지는 않았다.

**500 에서는 노출을 버리지 않게 됐다.** 릴레이가 초당 넘긴 노출이 133.3 에서 316.2 로 늘었고 버린 노출은 18,317 에서 0 이 됐다. 그래도 들어오는 500 을 따라가지 못해 밀린 노출이 쌓였고 발행 지연 p99 는 108초였다. 릴레이가 초당 300 남짓에서 막힌다는 것이 300 과 500 사이에 한계가 있다는 근거다.

**750 은 여전히 무너졌다.** 노출 저장이 따라가지 못해 `ADSERVING_IMPRESSION_WRITE_FAILED` 가 났고 노출 47,317 건을 버렸다. #1502 의 128,509 건보다 적지만 릴레이는 초당 66.7 로 500 보다도 줄었다.

**퍼널은 노출을 쓰지 않는다.** 유지 구간에 퍼널이 기록한 이벤트(`funnel_recorded`)는 네 계단 모두 0 이다. #1502 에서는 150 에서 44,999, 300 에서 89,946, 500 에서 109,857, 750 에서 76,526 이었다. #1500 의 의도대로다.

## 3. 회차별 결과

<!-- result:inflow-1503 -->
### lt1503-i150

`run` 이 회차마다 적는다(#1326). 유지 구간만 센다. 지연은 k6 가 본 성공한 요청의 p99 로, 오류는 k6 가 본 실패율로 판정한다(#1449). 분위수는 같은 uri 의 메서드를 합쳐 센다.
4회 묶음은 핵심 수치와 상세의 평균, 시간, 초당 값은 평균이고, 이름이 `_max`, `_inc`(건수)로 끝나거나 CPU 최대, 허용량 초과인 값은 가장 큰 값, 크레딧과 `_min` 은 가장 작은 값이다.

#### 핵심 수치(k6, 유지 구간)

통과 기준은 이 표로 판정한다. 성공 p50 / p95 / p99 는 성공한 요청(상태 200~399)만으로 낸 지연이고, 실패율에는 5xx 와 시간 초과, 앱에 닿기 전의 실패가 모두 든다. 실패 p99 는 판정에 쓰지 않는다.

| API(k6 꼬리표) | 회차 | 요청 | 초당 | 성공 p50 / p95 / p99 | 실패 | 실패율 | 실패 p99 |
|---|---|---|---|---|---|---|---|
| feed | lt1503-i150 | 4,500 | 15 | 33.8ms / 76.8ms / 289.7ms | 0 | 0.00% | 0.0ms |
| feed | lt1503-i300 | 9,000 | 30 | 29.5ms / 79.8ms / 411.0ms | 0 | 0.00% | 0.0ms |
| feed | lt1503-i500 | 15,000 | 50 | 32.5ms / 133.8ms / 331.3ms | 0 | 0.00% | 0.0ms |
| feed | lt1503-i750 | 22,499 | 75 | 41.2ms / 214.9ms / 498.7ms | 0 | 0.00% | 0.0ms |
| feed | **4회 평균** | 12,749.8 | 42.5 | 34.3ms / 126.3ms / 382.7ms | 0 | 0.00% | 0.0ms |
| impression | lt1503-i150 | 45,000 | 150 | 5.5ms / 7.7ms / 21.4ms | 0 | 0.00% | 0.0ms |
| impression | lt1503-i300 | 90,000 | 300 | 5.3ms / 8.2ms / 28.6ms | 0 | 0.00% | 0.0ms |
| impression | lt1503-i500 | 150,000 | 500 | 5.3ms / 10.8ms / 27.0ms | 0 | 0.00% | 0.0ms |
| impression | lt1503-i750 | 224,990 | 750 | 5.9ms / 108.3ms / 132.5ms | 0 | 0.00% | 0.0ms |
| impression | **4회 평균** | 127,497.5 | 425 | 5.5ms / 33.7ms / 52.4ms | 0 | 0.00% | 0.0ms |

#### 응답 상태 코드(k6, 유지 구간)

0 은 응답을 받지 못한 요청(시간 초과, 연결 실패)이다. 5xx 를 ALB 가 냈는지 API 서버가 냈는지는 k6 가 가를 수 없어 API 대시보드의 ALB 가 직접 낸 5xx 패널에서 본다.

| 요청 | 상태 | lt1503-i150 | lt1503-i300 | lt1503-i500 | lt1503-i750 |
|---|---|---|---|---|---|
| GET /v1/feed | 200 | 4,500 | 9,000 | 15,000 | 22,499 |
| POST /v1/impressions | 202 | 45,000 | 90,000 | 150,000 | 224,990 |

#### 유실(유지 구간)

받은 수 가운데 버리거나 끝내 쓰지 못한 수의 비율이다. 목표는 도메인이 정한 값이고 유실률이 목표 이상이면 넘음이다. 지표가 없는 버전은 빈칸이다(#1557).

| 대상 | 회차 | 받은 수 | 잃은 수 | 유실률 | 목표 | 판정 |
|---|---|---|---|---|---|---|
| 노출 | lt1503-i150 | 45,000 | 0 | 0.00% | 1.00% 미만 | 안 넘음 |
| 노출 | lt1503-i300 | 90,003 | 0 | 0.00% | 1.00% 미만 | 안 넘음 |
| 노출 | lt1503-i500 | 150,376 | 0 | 0.00% | 1.00% 미만 | 안 넘음 |
| 노출 | lt1503-i750 | 224,940 | 47,317 | 21.04% | 1.00% 미만 | **넘음** |
| 서빙 로그 | lt1503-i150 | 44,989 | 0 | 0.00% | 1.00% 미만 | 안 넘음 |
| 서빙 로그 | lt1503-i300 | 90,000 | 0 | 0.00% | 1.00% 미만 | 안 넘음 |
| 서빙 로그 | lt1503-i500 | 150,451 | 0 | 0.00% | 1.00% 미만 | 안 넘음 |
| 서빙 로그 | lt1503-i750 | 224,989 | 0 | 0.00% | 1.00% 미만 | 안 넘음 |

#### 데우기 확인(유지 구간의 첫 1분과 나머지, k6 성공 요청 p99)

데우기가 모자라면 첫 1분이 나머지보다 크다. 판정에는 쓰지 않는다(#1457).

| API | 회차 | 첫 1분 | 나머지 | 첫 1분 ÷ 나머지 |
|---|---|---|---|---|
| feed | lt1503-i150 | 160.0ms | 337.0ms | 0.47 |
| feed | lt1503-i300 | 425.0ms | 423.0ms | 1.00 |
| feed | lt1503-i500 | 322.0ms | 277.0ms | 1.16 |
| feed | lt1503-i750 | 438.0ms | 550.0ms | 0.80 |
| impression | lt1503-i150 | 18.0ms | 23.0ms | 0.78 |
| impression | lt1503-i300 | 21.0ms | 31.0ms | 0.68 |
| impression | lt1503-i500 | 26.0ms | 24.0ms | 1.08 |
| impression | lt1503-i750 | 109.0ms | 146.0ms | 0.75 |

#### 상세

| 뜻 | 지표 | lt1503-i150 | lt1503-i300 | lt1503-i500 | lt1503-i750 | 4회 묶음 |
|---|---|---|---|---|---|---|
| DB 연결을 기다린 요청 수의 최대(API 서버 합) | `hikari_pending_max` | 0 | 0 | 0 | 0 | 0 |
| 쓰고 있는 DB 연결 수의 최대(API 서버 합) | `hikari_active_max` | 4 | 5 | 7 | 13 | 13 |
| DB 연결을 얻지 못하고 시간이 초과된 수 | `hikari_timeout_inc` | 0 | 0 | 0 | 0 | 0 |
| DB 연결을 얻는 데 걸린 평균 시간(ms) | `hikari_acquire_avg_ms` | 0.075 | 0.297 | 0.703 | 2.252 | 0.832 |
| DB 연결을 빌려 쓴 평균 시간(ms) | `hikari_usage_avg_ms` | 11.142 | 12.669 | 54.565 | 118.962 | 49.334 |
| MySQL 의 초당 커밋 수 | `mysql_commit_per_s` | 40.414 | 56.663 | 57.751 | 76.365 | 57.798 |
| MySQL 의 초당 INSERT 수 | `mysql_insert_per_s` | 38.744 | 65.523 | 30.832 | 3.726 | 34.706 |
| MySQL 에서 동시에 실행 중인 스레드 수의 최대 | `mysql_threads_running_max` | 5 | 5 | 11 | 17 | 17 |
| API 서버 JVM 의 CPU 사용률 평균(1 이 한도 전부, API 서버 평균) | `app_cpu_avg` | 0.128 | 0.277 | 0.346 | 0.459 | 0.302 |
| 앱 JVM 의 CPU 사용률 최대(1 이 한도 전부) | `app_cpu_max` | 0.266 | 0.414 | 0.595 | 0.616 | 0.616 |
| 부하 생성기 CPU 사용률(1분 평균)의 최대(%). 회차의 무효 판정에 쓴다 | `loadgen_cpu_max_pct` | 3.251 | 5.046 | 7.558 | 10.401 | 10.401 |
| 피드로 내보낸 카드 수 | `served_cards_inc` | 44,989.474 | 90,000 | 150,450.876 | 224,989.474 | 224,989.474 |
| 서빙 로그를 쓰다 실패해 버린 행 수 | `serve_log_failed_inc` | 0 | 0 | 0 | 0 | 0 |
| 서빙 로그 대기열이 차 버린 카드 수 | `serve_log_dropped_inc` | 0 | 0 | 0 | 0 | 0 |
| 정산에 넘기지 않은 노출 수의 최대 | `impression_dispatch_backlog_max` | 39 | 184 | 46,879 | 237,264 | 237,264 |
| 노출 저장 대기열 길이의 최대(API 서버 합) | `impression_queue_max` | 9 | 158 | 4,277 | 30,000 | 30,000 |
| 노출 저장 대기열이 차 버린 노출 수 | `impression_dropped_inc` | 0 | 0 | 0 | 47,317.112 | 47,317.112 |
| 노출 묶음 쓰기가 실패한 횟수(다시 쓴다) | `impression_write_failed_inc` | 0 | 0 | 0 | 0 | 0 |
| 다시 써도 실패해 버린 노출 수 | `impression_write_lost_inc` | 0 | 0 | 0 | 0 | 0 |
| 릴레이가 정산 차감 한 번에 걸린 평균 시간(초) | `relay_deduct_avg_s` | 0.058 | 0.089 | 1.241 | 4.855 | 1.561 |
| 릴레이가 초당 정산에 넘긴 노출 수 | `relay_deduct_rows_per_s` | 150.06 | 299.73 | 319.695 | 63.158 | 208.161 |
| - | `rds_CPUUtilization` | 26.113 | 33.084 | 43.625 | 13.905 | 43.625 |
| - | `rds_CPUCreditBalance` | 0 | 0 | 0 | - | 0 |
| - | `valkey_lunchcatch-lt-cache-001_EngineCPUUtilization` | 5.596 | 8.836 | 11.5 | - | 11.5 |
| - | `valkey_lunchcatch-lt-cache-001_CPUCreditBalance` | 4.664 | 2.672 | 6.042 | 6.995 | 2.672 |
| - | `valkey_lunchcatch-lt-cache-001_NetworkBandwidthInAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |
| - | `valkey_lunchcatch-lt-cache-001_NetworkBandwidthOutAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |
| - | `valkey_lunchcatch-lt-cache-002_EngineCPUUtilization` | 2.552 | 3.858 | 4.661 | 4.759 | 4.759 |
| - | `valkey_lunchcatch-lt-cache-002_CPUCreditBalance` | 5.901 | 3.071 | 8.269 | 10.581 | 3.071 |
| - | `valkey_lunchcatch-lt-cache-002_NetworkBandwidthInAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |
| - | `valkey_lunchcatch-lt-cache-002_NetworkBandwidthOutAllowanceExceeded` | 0 | 0 | 0 | 0 | 0 |

<details><summary><b>lt1503-i150</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1503-i150 2. API](inflow-1503/lt1503-i150/dashboards/2._서비스/2._API.png)
![lt1503-i150 1. 광고 서빙](inflow-1503/lt1503-i150/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1503/lt1503-i150/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1503/lt1503-i150/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1503/lt1503-i150/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1503/lt1503-i150/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1503/lt1503-i150/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1503/lt1503-i150/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1503/lt1503-i150/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1503/lt1503-i150/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1503/lt1503-i150/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1503/lt1503-i150/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 289.7ms | 안 넘음 | - |
| POST /v1/impressions | 500.0ms(설정) | 21.4ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 1.42초 | 안 넘음 | 미발행 최대 37, 가장 오래 기다린 미발행 1.2초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 164.9ms | 안 넘음 | 대기열 최대 9 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 20.8ms | 안 넘음 | 대기열 최대 1 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 있음 | 3.57초 | 안 넘음 |
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 859.4ms | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 51.8ms | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 19.6ms | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 1시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>

<details><summary><b>lt1503-i300</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1503-i300 2. API](inflow-1503/lt1503-i300/dashboards/2._서비스/2._API.png)
![lt1503-i300 1. 광고 서빙](inflow-1503/lt1503-i300/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1503/lt1503-i300/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1503/lt1503-i300/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1503/lt1503-i300/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1503/lt1503-i300/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1503/lt1503-i300/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1503/lt1503-i300/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1503/lt1503-i300/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1503/lt1503-i300/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1503/lt1503-i300/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1503/lt1503-i300/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 411.0ms | **넘음** | - |
| POST /v1/impressions | 500.0ms(설정) | 28.6ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 1.65초 | 안 넘음 | 미발행 최대 156, 가장 오래 기다린 미발행 1.6초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 1.64초 | 안 넘음 | 대기열 최대 158 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 547.5ms | 안 넘음 | 대기열 최대 2 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 1.33초 | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 54.6ms | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 113.5ms | - |
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 없음 | - | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 1시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>

<details><summary><b>lt1503-i500</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1503-i500 2. API](inflow-1503/lt1503-i500/dashboards/2._서비스/2._API.png)
![lt1503-i500 1. 광고 서빙](inflow-1503/lt1503-i500/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1503/lt1503-i500/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1503/lt1503-i500/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1503/lt1503-i500/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1503/lt1503-i500/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1503/lt1503-i500/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1503/lt1503-i500/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1503/lt1503-i500/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1503/lt1503-i500/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1503/lt1503-i500/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1503/lt1503-i500/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 331.3ms | **넘음** | - |
| POST /v1/impressions | 500.0ms(설정) | 27.0ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 1분 48초 | **넘음** | 미발행 최대 46879, 가장 오래 기다린 미발행 109.5초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 16.61초 | **넘음** | 대기열 최대 4277 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 1.06초 | 안 넘음 | 대기열 최대 27 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 852.1ms | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 645.9ms | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 696.4ms | - |
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 없음 | - | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 1시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>

<details><summary><b>lt1503-i750</b>: 대시보드, 트레이스, 기준 초과</summary>

### 대시보드

![lt1503-i750 2. API](inflow-1503/lt1503-i750/dashboards/2._서비스/2._API.png)
![lt1503-i750 1. 광고 서빙](inflow-1503/lt1503-i750/dashboards/3._도메인/1._광고_서빙.png)

#### 나머지 대시보드

| 분류 | 대시보드 |
|---|---|
| 개요 | [시스템 개요](inflow-1503/lt1503-i750/dashboards/1._개요/시스템_개요.png) |
| 서비스 | [SLI](inflow-1503/lt1503-i750/dashboards/2._서비스/1._SLI.png), [백그라운드 작업](inflow-1503/lt1503-i750/dashboards/2._서비스/3._백그라운드_작업.png) |
| 런타임 | [애플리케이션 서버 자원](inflow-1503/lt1503-i750/dashboards/4._런타임/애플리케이션_서버_자원.png) |
| 의존 시스템 | [RDB](inflow-1503/lt1503-i750/dashboards/5._의존_시스템/1._RDB.png), [인메모리 DB](inflow-1503/lt1503-i750/dashboards/5._의존_시스템/2._인메모리_DB.png), [외부 연동](inflow-1503/lt1503-i750/dashboards/5._의존_시스템/3._외부_연동.png) |
| 인프라 | [호스트](inflow-1503/lt1503-i750/dashboards/6._인프라/1._호스트.png), [모니터링 상태](inflow-1503/lt1503-i750/dashboards/6._인프라/2._모니터링_상태.png) |
| 테스트 | [부하 시험](inflow-1503/lt1503-i750/dashboards/7._테스트/부하_시험.png) |

### 트레이스

트레이스: 기준을 넘은 것은 있지만 그 트레이스가 없다. 트레이싱을 켰는지 본다

### 기준 초과(유지 구간)

#### API

p99 는 k6 가 본 유지 구간의 성공한 요청 p99 다(위 핵심 수치와 같은 값). 판정은 API 대시보드의 기준을 넘은 그래프와 같은 기준이다. 곧 ALB 가 잰 API(대상 그룹)별 p99 가 목표를 넘었는지로 정하고, 대상 그룹이 따로 없는 API 는 대상 그룹 app 의 값을 기본 기준과 견준다. 로컬은 ALB 가 없어 k6 의 p99 로 정한다. k6 가 부르지 않은 API 는 판정하지 않는다.

| API | 기준 | p99(k6) | 판정 | 가장 오래 걸린 트레이스 |
|---|---|---|---|---|
| GET /v1/feed | 300.0ms(설정) | 498.7ms | **넘음** | - |
| POST /v1/impressions | 500.0ms(설정) | 132.5ms | 안 넘음 | - |

#### 요청 경로의 메서드

메서드: Tempo 에 이 구간의 남은 트레이스가 없다. 앱에 추적을 붙이지 않았거나 샘플링에서 모두 빠졌다

#### 릴레이와 워커

| 작업 | 종류 | 기준 | 값 | 판정 | 참고 |
|---|---|---|---|---|---|
| `adserving.impression` | 아웃박스 릴레이 | 5.00초(기본값) | 발행 지연 p99 5분 49초 | **넘음** | 미발행 최대 124382, 가장 오래 기다린 미발행 308.2초 |
| `adserving.impression-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 1분 7초 | **넘음** | 대기열 최대 30000 |
| `adserving.serve-log-write` | 비동기 워커 | 5.00초(기본값) | 가장 오래 기다린 일 47.63초 | **넘음** | 대기열 최대 3431 |
| `coupon.issue` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.issue-recovery` | 비동기 워커 | 1.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |
| `coupon.sold-out-notification` | 비동기 워커 | 6.00초(설정) | 가장 오래 기다린 일 0.0ms | 안 넘음 | 대기열 최대 0 |

#### 기준을 넘은 cron

| 작업 | 기준 | 구간에 실행 | 실행 한 번 | 판정 |
|---|---|---|---|---|
| `CouponExpirationJob.expireCoupons()` | 5분(설정) | 있음 | 2.15초 | 안 넘음 |
| `DailyJobScheduler.sendHeartbeat()` | 판정하지 않음(상태 확인) | 있음 | 1.27초 | - |
| `DailyJobScheduler.takeOverStale()` | 판정하지 않음(상태 확인) | 있음 | 671.4ms | - |
| `CandidateBudgetRefreshJob.refresh()` | 10분(기본값) | 없음 | - | - |
| `CouponConsistencyJob.verifyCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueCloseJob.closeCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponIssueOpenJob.openCoupons()` | 10분(기본값) | 없음 | - | - |
| `CouponPreparationJob.prepareCoupons()` | 1시간 55분(설정) | 없음 | - | - |
| `CouponQueuePreparationJob.prepareQueues()` | 5분(설정) | 없음 | - | - |
| `DailyAggregationJob.run()` | 10분(기본값) | 없음 | - | - |
| `DailyJobScheduler.runDailyBundle()` | 10분(기본값) | 없음 | - | - |
| `EventLogRetentionJob.purgeExpiredEvents()` | 10분(기본값) | 없음 | - | - |
| `KakaoUnlinkRetryScheduler.retryPendingUnlinks()` | 10분(기본값) | 없음 | - | - |
| `LogRetentionJob.purgeExpired()` | 10분(기본값) | 없음 | - | - |
| `PgChargeReconciliationScheduler.reconcile()` | 10분(기본값) | 없음 | - | - |
| `TemplateVersionPurgeScheduler.purgeSoftDeletedVersions()` | 10분(기본값) | 없음 | - | - |

</details>
<!-- /result:inflow-1503 -->

## 4. 경고 로그

| 회차 | 수준 | 이벤트 | 건수 |
|---|---|---|---|
| lt1503-i300 | - | 없음 | 0 |
| lt1503-i300 | 수집 | APP_SCRAPE_MISSED | 0 |
| lt1503-i300 | 수집 | BATCH_SCRAPE_MISSED | 0 |
| lt1503-i150 | - | 없음 | 0 |
| lt1503-i150 | 수집 | APP_SCRAPE_MISSED | 13 |
| lt1503-i150 | 수집 | BATCH_SCRAPE_MISSED | 0 |
| lt1503-i500 | - | 없음 | 0 |
| lt1503-i500 | 수집 | APP_SCRAPE_MISSED | 31 |
| lt1503-i500 | 수집 | BATCH_SCRAPE_MISSED | 0 |
| lt1503-i750 | ERROR | ADSERVING_IMPRESSION_WRITE_FAILED | 1 |
| lt1503-i750 | WARN | ADSERVING_IMPRESSION_DISPATCH_FAILED | 1 |
| lt1503-i750 | 수집 | APP_SCRAPE_MISSED | 0 |
| lt1503-i750 | 수집 | BATCH_SCRAPE_MISSED | 0 |
