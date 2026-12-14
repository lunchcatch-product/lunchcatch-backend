# 핵심 API 인덱스 로컬 시험 결과

## 판정

**현재 구성과 커버링 확장을 비교한 결과 이번에는 기존 인덱스를 유지한다.** 피드·노출·스와이프의 실제 SQL은 기존 인덱스로 필요한 범위를 읽었다. 일별 노출 집계만 빠르게 하는 커버링 확장안은 이번 API 최적화 후보에서 제외한다.

이 판정은 아래 데이터와 반복 조회 조건에 한정한다. API 부하 시험의 p99나 전체 쓰기 성능을 통과했다는 뜻은 아니다. 대상 API와 호출 경로는 [시험 절차](인덱스_로컬_시험.md)가 갖는다.

## 조건과 실제 호출 확인

- MySQL 8.4.11, CPU 2개·메모리 1GiB, 버퍼 풀 128MiB에서 2026-12-15 영업일로 측정했다. 로그는 각각 과거 30일분 약 1,800만 행이고 실제 prepare로 만든 당일 후보는 10,000개다.
- 기존 시드의 중심 `(37.5563, 126.9220)`으로 요청했다. 피드 두 요청 모두 `SERVING`과 카드 10개를 확인했다. 노출은 202, WISH·PASS와 같은 카드 재요청은 200을 확인했다.
- ORM·JDBC 로그에서 SQL을 수집했다. SQL 파일은 [api_queries.sql](../../../../loadtest/adserving/index/api_queries.sql)이며, 노출 키 조회는 같은 tuple-IN 형태로 실제 저장된 키 1개·10개·500개를 넣었다.
- 앱을 멈춘 뒤 각 SQL의 EXPLAIN ANALYZE를 3회 실행했다. 앞선 실행과 데이터 분포 수집이 캐시를 데운 반복 조회 조건이다.

## 현재 인덱스의 읽기 결과

단위는 ms이며 최상위 단계 완료 시간의 중앙값이다.

| API와 쿼리 | 읽은 대상 | 확인한 인덱스 | 중앙값 |
|---|---|---|---:|
| 피드·노출 Q1 후보 | 당일 10,000행 | 후보 PK의 날짜 범위 | 5.230 |
| 피드 Q2 회원 필터 | 단건 | 필터 PK | 0.001 미만 |
| 피드 Q3 필터 업종 | 3행 | 회원·업종 PK로 커버링 조회한다 | 0.0113 |
| 피드 Q4 찜 업종 | 스와이프 152행에서 WISH 46행을 집계한다 | `idx_swipe_member_date` | 0.282 |
| 노출 저장 Q5 키 조회 | 1개 / 10개 / 500개 | 노출 PK | 0.001 미만 / 0.0442 / 0.779 |
| 스와이프 Q6 중복 확인 | 존재 / 없음 | 스와이프 PK | 0.00225 / 0.001 미만 |
| 스와이프 Q7 후보 | 단건 | 후보 PK | 0.001 미만 |
| WISH Q8 찜 재조회 | 단건 | 회원·캠페인 유일 인덱스 | 0.001 미만 |

단건 계획의 매우 작은 시간은 실행 전에 행을 찾은 단계도 포함하므로 수치 차이를 개선 근거로 쓰지 않는다. Q4의 임시 테이블은 업종 7개를 집계하는 데 쓰였다. 로그 전체를 읽는 풀스캔(full scan)이 아니다.

실제 데이터에서 30일 WISH가 가장 많은 회원은 46행, 가장 적은 회원은 30행이었다. Q4 중앙값은 각각 0.285ms와 0.184ms였다. 이 시드에는 WISH가 없는 기존 회원이 없어 그 조건은 검증하지 못했다.

## 실제 SQL과 실행 계획

다음은 Q4의 첫 실행 원문에서 필요한 단계만 발췌했다. `...`는 중간 단계 생략이며 개별 시간은 표의 중앙값과 다르다.

```sql
EXPLAIN ANALYZE
SELECT sl1_0.category_code, count(*) FROM swipe_log sl1_0
WHERE sl1_0.member_id=30012001
  AND sl1_0.business_date BETWEEN '2026-11-16' AND '2026-12-15'
  AND sl1_0.action='WISH'
GROUP BY sl1_0.category_code;
```

```text
-> Table scan on <temporary>  (actual time=0.812..0.812 rows=7 loops=1)
...
            -> Index range scan on sl1_0 using idx_swipe_member_date over (member_id = 30012001 AND '2026-11-16' <= business_date <= '2026-12-15'), with index condition: ((sl1_0.member_id = 30012001) and (sl1_0.business_date between '2026-11-16' and '2026-12-15'))  (cost=181 rows=152) (actual time=0.17..0.657 rows=152 loops=1)
```

스와이프 중복 확인은 실제 ORM이 만든 다음 SQL을 사용했다. 기존 근사 SQL의 `SELECT ... LIMIT 1`로 대체하지 않았다.

```sql
SELECT count(*) FROM swipe_log sl1_0
WHERE (sl1_0.member_id, sl1_0.serve_id)=(?, ?);
```

## 후보를 만들지 않은 이유와 남은 확인

Q1~Q3·Q5~Q8은 PK나 유일 인덱스로 필요한 범위를 읽는다. Q4는 행 본문을 읽지만 현재 데이터에서 범위가 152행이다. 아래 별도 비교에서는 커버링 확장의 읽기·쓰기 비용과 공간을 함께 측정했다. 노출 집계용 열은 API 조회 조건이 아니므로 집계 개선을 요청 성능 개선으로 해석하지 않는다.

WISH·PASS 정상·중복 요청과 찜 저장·재조회 SQL은 실제 호출로 확인했다. 동시 스와이프 경합과 실패 복구의 성능, 요청량별 쓰기 지연은 아직 검증하지 않았다. 노출 키 500개는 과거에 저장된 행을 읽었으므로 실제 묶음 저장 직후의 캐시 상태를 그대로 재현하지 않는다. 회원별 기록량도 운영의 큰 편차를 대표하지 않는다. 이 조건에서 인덱스를 바꾸지 않고 기존 부하 시험 절차로 요청·비동기 쓰기·릴레이의 병목을 확인해야 한다.

[실제 호출](../../../../loadtest/adserving/index/results/api-01/api-requests.json), [수집 SQL](../../../../loadtest/adserving/index/results/api-01/runtime-sql.json), [현재 구성 원문](../../../../loadtest/adserving/index/results/api-01/current.json), [많은 회원](../../../../loadtest/adserving/index/results/api-01/many.json), [적은 회원](../../../../loadtest/adserving/index/results/api-01/few.json), [반복값 전체](../../../../loadtest/adserving/index/results/api-01/summary.json)를 보관한다. SQL·도구 해시와 입력은 각 구성의 manifest에 있다.

## 커버링 인덱스의 읽기·쓰기 비용 비교

행 본문 조회를 줄이는 이득이 쓰기·공간 비용보다 큰지 비교했다.

| 구성 | `idx_swipe_member_date`의 열 |
|---|---|
| 현재 | `(member_id, business_date)` |
| 커버링 | `(member_id, business_date, action, category_code)` |

동일한 데이터에서 읽기와 실제 WISH/PASS API의 단건 시간을 각각 반복 측정했다. 상세 횟수와 실행 순서는 첨부한 측정 절차에 기록했다.

아래는 각 구성 2회차를 합친 평균이며 단위는 ms다. WISH는 찜 저장·재조회까지 포함한다.

| 작업 | 현재 | 커버링 | 차이 |
|---|---:|---:|---:|
| 최근 30일 업종별 찜 집계 | 0.205 | 0.068 | −0.138 |
| WISH API | 15.163 | 16.207 | +1.044 |
| PASS API | 9.601 | 10.070 | +0.470 |

커버링 구성은 같은 152행을 인덱스만으로 읽어 조회 시간이 약 67% 줄었다. 대상 인덱스는 648.98MiB에서 915.98MiB로 커졌다. 쓰기 평균은 소폭 늘었지만 회차별 변동이 있어 인덱스만의 영향으로 확정하지 않는다.

별도 합성 시험에서 관측한 **읽기 1회·WISH 3회·PASS 7회**를 적용하면 다음과 같다. 운영 비율을 뜻하지 않는다. [빈도 측정 원본](../../../../loadtest/adserving/index/results/frequency-01/summary.json)에서 집계 2,415회·신규 스와이프 24,150행과 앱 오류 0건을 확인했다.

```text
읽기 평균 + WISH 평균 × 3 + PASS 평균 × 7
현재 112.90ms → 커버링 119.18ms (+6.28ms)
```

읽기는 DB 실행 시간, 쓰기는 HTTP 처리 시간이므로 합산은 비교용 추정치이며 실제 API 지연이나 p99가 아니다. **이번 조건에서는 읽기 절감이 작고 쓰기·공간 이득도 확인되지 않아 기존 인덱스를 유지한다.**

[비교 절차와 측정 경계](../../../../loadtest/adserving/index/results/cover-single-01/protocol.json), [회차별 전체 통계](../../../../loadtest/adserving/index/results/cover-single-01/summary.json), [실행 계획 원문](../../../../loadtest/adserving/index/results/cover-single-01/explain-analyze.txt)을 첨부한다. 각 회차의 원본 표본은 같은 디렉터리의 `1-current.json`부터 `4-current.json`에 있다.
