# 핵심 API 인덱스 로컬 시험 결과

## 판정

**기존 인덱스를 유지한다.** 핵심 API는 기존 인덱스로 필요한 범위를 읽었다. 커버링 인덱스로 읽기는 빨라졌지만, 읽기·쓰기 비용을 함께 고려한 전체 이득은 확인하지 못했다.

아래 데이터와 순차 측정에 한정한 판단이다. 대상 API와 호출 경로는 [시험 절차](인덱스_로컬_시험.md)를 따른다.

## 시험 조건

- MySQL 8.4.11, CPU 한도 2 vCPU·메모리 1GB, 버퍼 풀 128MB에서 2026-12-15 영업일로 측정했다. 로그는 각각 과거 30일분 약 1,800만 행이고 실제 prepare로 만든 당일 후보는 10,000개다.
- ORM·JDBC 로그에서 SQL을 수집했다. SQL 파일은 [api_queries.sql](../../../../loadtest/adserving/index/api_queries.sql)이며, 노출 키 조회는 같은 tuple-IN 형태로 실제 저장된 키 1개·10개·500개를 넣었다.
- 앱을 멈춘 뒤 각 SQL의 EXPLAIN ANALYZE를 3회 실행했다. 앞선 실행과 데이터 분포 수집이 캐시를 데운 반복 조회 조건이다.

## 현재 인덱스의 읽기 결과

단위는 ms이며 최상위 단계 완료 시간의 중앙값이다.

| API와 쿼리 | 읽은 대상 | 확인한 인덱스 | 중앙값 |
|---|---|---|---:|
| 피드·노출 Q1 후보 | 당일 10,000행 | 후보 PK의 날짜 범위 | 5.230 |
| 피드 Q2 회원 필터 | 단건 | 필터 PK | 0.001 미만 |
| 피드 Q3 필터 업종 | 3행 | 회원·업종 PK로 커버링 조회한다 | 0.0113 |
| 피드 Q4 찜 업종 | 152행 중 WISH 46행을 집계한다 | `idx_swipe_member_date` | 0.282 |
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

## 해석과 한계

Q1~Q3·Q5~Q8은 PK나 유일 인덱스로 조회한다. Q4는 152행의 본문을 읽으므로 아래에서 커버링 확장을 비교했다. 노출 일별 집계 개선은 API 조회 개선과 구분한다.

회원별 기록량의 편차, 저장 직후 노출 500건의 캐시 상태, 동시 스와이프 경합·실패 복구는 재현하지 않았다. 요청량별 쓰기 지연과 API p99도 이 시험의 판정 대상이 아니다.

[실제 호출](../../../../loadtest/adserving/index/results/api-01/api-requests.json), [수집 SQL](../../../../loadtest/adserving/index/results/api-01/runtime-sql.json), [현재 구성 원문](../../../../loadtest/adserving/index/results/api-01/current.json), [많은 회원](../../../../loadtest/adserving/index/results/api-01/many.json), [적은 회원](../../../../loadtest/adserving/index/results/api-01/few.json), [반복값 전체](../../../../loadtest/adserving/index/results/api-01/summary.json)를 보관한다. SQL·도구 해시와 입력은 각 구성의 manifest에 있다.

## 커버링 인덱스의 읽기·쓰기 비용 비교

행 본문 조회를 줄이는 이득이 쓰기·공간 비용보다 큰지 비교했다.

| 구성 | `idx_swipe_member_date`의 열 |
|---|---|
| 현재 | `(member_id, business_date)` |
| 커버링 | `(member_id, business_date, action, category_code)` |

동일 데이터에서 읽기와 WISH/PASS API를 각각 순차 측정했다. 표는 구성별 두 회차의 평균(ms)이다. WISH에는 찜 저장·재조회가 포함된다. 상세 조건은 첨부 절차에 남겼다.

| 작업 | 현재 | 커버링 | 차이 |
|---|---:|---:|---:|
| 최근 30일 업종별 찜 집계 | 0.205 | 0.068 | −0.138 |
| WISH API | 15.163 | 16.207 | +1.044 |
| PASS API | 9.601 | 10.070 | +0.470 |

읽기는 약 67%(0.138ms) 줄었고 인덱스는 648.98MB에서 915.98MB로 늘었다. 쓰기 평균은 증가했지만 회차별 변동이 있어 인덱스만의 영향으로 확정하지 않는다.

광고 10개당 찜 3건·넘기기 7건을 보내는 합성 시험에서 **읽기 1회·WISH 3회·PASS 7회**를 관측했다. 운영 비율이 아닌 시험 비율이다. [빈도 원본](../../../../loadtest/adserving/index/results/frequency-01/summary.json)을 기준으로 합산했다.

```text
읽기 평균 + WISH 평균 × 3 + PASS 평균 × 7
현재 112.90ms → 커버링 119.18ms (+6.28ms)
```

읽기는 DB 실행 시간, 쓰기는 HTTP 처리 시간이므로 합산은 비교용 추정치이며 실제 API 지연이나 p99가 아니다.

[비교 절차와 측정 경계](../../../../loadtest/adserving/index/results/cover-single-01/protocol.json), [회차별 전체 통계](../../../../loadtest/adserving/index/results/cover-single-01/summary.json), [실행 계획 원문](../../../../loadtest/adserving/index/results/cover-single-01/explain-analyze.txt)을 첨부한다. 각 회차의 원본 표본은 같은 디렉터리의 `1-current.json`부터 `4-current.json`에 있다.
