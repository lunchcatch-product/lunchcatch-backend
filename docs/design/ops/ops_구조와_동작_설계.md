# ops 구조와 동작 설계

<!-- toc -->
- [1. 범위](#1-범위)
- [2. 애그리거트와 패키지](#2-애그리거트와-패키지)
  - [규칙을 두는 곳](#규칙을-두는-곳)
- [3. 저장](#3-저장)
- [4. 계산 로직](#4-계산-로직)
- [5. 모듈 연결](#5-모듈-연결)
- [6. 구조와 동작 그림](#6-구조와-동작-그림)
  - [모듈 구조](#모듈-구조)
  - [상태 변경](#상태-변경)
  - [주요 흐름](#주요-흐름)
- [7. 트랜잭션과 동시성](#7-트랜잭션과-동시성)
- [8. 외부 API](#8-외부-api)
- [9. 실패 처리](#9-실패-처리)
- [10. 배치](#10-배치)
- [11. 성능](#11-성능)
- [12. 테스트와 미정 사항](#12-테스트와-미정-사항)
<!-- /toc -->

## 1. 범위

| 적을 것 | 예 |
|---|---|
| 맡는 기능과 근거 | 배치 실행의 점유·생존·이어받기·수동 재실행(`batch_execution_log`), 감사 로그(`audit_log`), 플랫폼 설정값(`platform_setting`). 설계 문서 1.2절 |
| 맡지 않는 것과 그 소유 도메인 | 각 배치 단계가 실제로 하는 일은 그 단계를 등록한 업무 도메인(`DailyJob`/`StandaloneJob` 구현). ops는 순서와 중복 실행 방지, 재개 경로만 책임진다(설계 문서 1.1절, 런치캐치_배치_운영.md 3장) |

이 문서는 배치 실행의 틀과 그 위의 운영 API(실행 이력 조회, 수동 재실행), 플랫폼 설정값 읽기를 다룬다.
배치 실행 점유·이어받기 규칙 자체는 [런치캐치_배치_운영.md](./런치캐치_배치_운영.md) 2장, 3장이 갖고 있어
그 문서를 가리키고 다시 쓰지 않는다.

## 2. 애그리거트와 패키지

| 애그리거트 | 테이블 | 지키는 규칙 | 나눈 근거 |
|---|---|---|---|
| 배치 실행(`BatchExecutionLog`) | `batch_execution_log` | (job_name, business_date) 유일, 조건부 UPDATE로만 상태를 바꾼다 | 두 배치 서버가 같은 작업을 동시에 시도해도 하나만 이기게 하는 규칙이 이 테이블 하나에 걸린다 |
| 감사 로그(`AuditLog`) | `audit_log` | 관리자 행위마다 한 건, 호출자 트랜잭션에 반드시 참여한다(MANDATORY) | 다른 도메인의 관리 행위 트랜잭션에 얹혀야 해서 자기 트랜잭션을 갖지 않는다 |
| 플랫폼 설정값(`PlatformSetting`) | `platform_setting` | 키(`setting_key`) 하나에 값 한 행이고 읽기만 한다. 값이 없거나 정수가 아니거나 0 이하면 `IllegalStateException`이다 | 배치 실행과 무관하게 정산과 캠페인이 읽는 값이다. 같은 패키지에 두지만 독립이다 |

- 세 애그리거트는 서로 ID로도 참조하지 않는다. 같은 패키지 안이지만 독립이다.
- `ops`는 작은 도메인이라 하위 패키지 없이 계층 구조만 둔다(설계 문서 1.3절). `config/`, `contract/`,
  `controller/`, `dto/`, `entity/`, `exception/`, `job/`, `repository/`, `scheduler/`, `service/`다.
- 입구: 요청(실행 이력 조회와 수동 재실행 HTTP뿐이다. 설정값·감사 로그는 자기 HTTP 입구가
  없다), 스케줄(`DailyJobScheduler`의 `@Scheduled` 셋), 이벤트(없다), 다른 도메인의 호출
  (`AuditLogWriter`, `BatchExecutionQueryService`, `BatchRerunner`, `BatchAttemptGuard`,
  `PlatformSettingQueryService`를 다른 도메인이 부른다).

### 규칙을 두는 곳

| 규칙 | 두는 곳 |
|---|---|
| 실행 이력의 상태 전이와 소유자, 세대 조건 | `BatchExecutionLogRepository` 의 조건부 UPDATE. 엔티티에 두면 읽고 쓰는 사이에 다른 서버가 끼어든다 |
| 점유, 생존, 돌다 만 실행 내놓기, 이어받기, 재실행 상한의 판정 | `BatchExecutionService` |
| 00:00 묶음의 단계 순서와 앞 단계가 실패하면 멈추는 규칙, 자동 재실행 | `BatchJobRunner` |
| 00:00 묶음의 단계가 실패해도 뒤 단계를 돌지 | 그 단계의 `DailyJob.continueOnFailure`. 뒤 단계가 결과를 읽는지는 그 작업을 가진 도메인이 안다 |
| 단계가 대상 일부만 처리하지 못했을 때 뒤 단계를 돌지 | 그 단계가 던지는 예외. `PartialStepFailureException`이면 이어가고 그 밖의 예외면 멈춘다. 뒤 단계가 실패한 대상을 거르는지는 그 작업을 가진 도메인이 안다 |
| 앞 단계를 다시 돌릴 때 성공한 뒤 단계도 다시 돌지 | 그 단계의 `DailyJob.rerunAfterEarlierStep`. 낮에 다시 돌려도 되는지는 그 작업을 가진 도메인이 안다 |
| 작업 이름이 묶음, 단계, 묶음 밖 작업 중 무엇인지 | `BatchJobRegistry` |
| 오늘 묶음이 실패했거나 마감까지 끝나지 못한 채 있는지를 지표로 내는 규칙 | `DailyBundleMetrics` |
| 묶음 밖 작업의 가장 최근 실행이 실패로 남아 있는지를 지표로 내는 규칙 | `BatchExecutionMetrics` |
| 묶음의 실패를 스케줄러에 예외로 알리는 규칙 | `DailyJobScheduler`. 이어받기는 예외로 멈추면 안 되어 두 트리거의 처리가 다르다 |

## 3. 저장

원본은 MySQL이다. `ops`는 인메모리 저장소를 직접 쓰지 않는다. 플랫폼 설정값도 캐시 없이 읽을 때마다 DB를 읽는다.

| 적을 것 | 예 |
|---|---|
| DB 제약으로 막을 것과 코드로 막을 것 | (job_name, business_date) UNIQUE가 중복 실행을 막는다. 상태 전이는 모두 `WHERE status = '...'` 조건부 UPDATE다. 코드의 "조회 후 쓰기"는 쓰지 않는다 |
| 집계를 세는 방식 | 해당 없음. 이 도메인은 집계를 갖지 않는다 |
| 다른 도메인 데이터의 사본 | 없다. `batch_execution_log`의 job_name은 각 도메인이 정한 문자열일 뿐 그 도메인 데이터의 사본이 아니다 |
| 이력 | `batch_execution_log` 자체가 실행 한 번의 이력이다. 더 세분화한 이력 테이블은 없다 |
| 복잡한 조회 | 실행 이력 조회(`searchHistory`)뿐이다. 최대 31일을 작업 이름과 상태로 거르고 커서로 나눠 읽는다. 묶음 밖 작업의 최근 실패 조회(`findLatestFailedJobNames`)는 작업마다 최근 영업일을 UNIQUE 인덱스로 찾아 그 행만 읽는다. 나머지는 작업 이름과 영업일로 읽는 단순 조회다 |

## 4. 계산 로직

해당 없음. 순수 계산 클래스가 필요한 공식이 없다.

## 5. 모듈 연결

| 방향 | 대상 도메인 | 인터페이스 | 시점 |
|---|---|---|---|
| 공개 | 분석 | `BatchRerunner` | 분석이 전날 FAILED로 끝난 집계를 다음 밤 자동으로 재실행할 때 |
| 공개 | 모든 도메인 | `AuditLogWriter` | 관리자 행위를 기록할 때 |
| 공개 | 분석, 정산 | `BatchExecutionQueryService` | 배치 실행 기록을 조회할 때. `BatchExecutionRecord.attemptNo`(#434)로 정상 경로(claim, retry, rerun 직후)도 자기 세대를 읽어 `BatchAttemptGuard.assertCurrentAttempt`에 넘길 수 있다. 전에는 이어받은 경로(`StandaloneJob.run`)만 세대를 받았다 |
| 공개 | 분석, 쿠폰 | `BatchAttemptGuard` | 결과를 커밋하기 전 자기 소유와 세대를 확인할 때(#360). 분석의 일별 집계와 쿠폰의 배치 서비스가 부른다 |
| 공개 | 정산, 캠페인 | `PlatformSettingQueryService` | 정산이 노출 단가(`getImpressionUnitPrice`)를, 캠페인이 최소 하루 예산(`getMinDailyBudget`)을 읽을 때 |
| 받음 | 각 업무 도메인 | `DailyJob`, `StandaloneJob` | 각 도메인이 00:00 묶음 단계 또는 묶음 밖 작업을 등록할 때. 이어받기와 수동 재실행은 `StandaloneJob.runCounting`을 부르고 돌려받은 건수를 `processed_count`에 남긴다(#559) |

- `ops`는 어떤 업무 도메인도 의존하지 않는다(설계 문서 1.1절). 그래서 위 "공개"는 모두
  `ops.contract`의 인터페이스를 다른 도메인이 구현 없이 그대로 호출하는 것이고, "받음"은
  다른 도메인이 `ops.scheduler`의 인터페이스를 구현해 등록하는 것이다. 방향은 항상
  도메인 -> `ops`다.
- `BatchJobRunner.resume`과 `BatchJobRegistry.classify`는 `ops` 내부 공개다(#362, #585). 다른 도메인에
  노출하지 않고 `ops` 안의 `BatchExecutionRetryService`, `BatchExecutionHistoryService`, `DailyJobScheduler`만 부른다. `BatchJobRunner`는
  `job/`(Entry 계층)이 아니라 `service/`(Service 계층)에 둔다. Entry 는 누구에게도 불리지
  않는다는 계층 규칙(설계 문서 1.5절) 때문에, Service 계층인 `BatchExecutionRetryService`가
  `job/`의 `DailyJobScheduler`를 직접 부를 수 없다.

## 6. 구조와 동작 그림

### 모듈 구조

```mermaid
flowchart LR
    REQ([요청: 관리자 수동 재실행]) --> BRC
    REQH([요청: 관리자 실행 이력 조회]) --> BHC
    SCH([스케줄: 00:00, 생존신호, 이어받기 스캔]) --> DJS
    CALL([다른 도메인의 호출]) --> ALW & BEQ & BRR

    subgraph ops["ops 모듈"]
        direction LR
        ALW["contract<br/>AuditLogWriter"]
        BEQ["contract<br/>BatchExecutionQueryService"]
        BRR["contract<br/>BatchRerunner"]

        DJS["job (Entry)<br/>DailyJobScheduler"]
        BRC[BatchExecutionRetryController] --> BRS["BatchExecutionRetryService"]
        BRS --> BES["BatchExecutionService"]
        BRS --> REG["scheduler<br/>BatchJobRegistry<br/>classify"]
        DJS --> REG
        DJR --> REG
        DJS --> BES
        DJS --> DBM["DailyBundleMetrics<br/>refresh"]
        DBM --> BES
        DJS --> BEM["BatchExecutionMetrics<br/>refresh"]
        BEM --> BES
        BEM --> REG
        DJS --> DJR["BatchJobRunner<br/>resume, runBundle"]
        BES --> BELR[(BatchExecutionLogRepository)]
        DJR --> BES
        ALW -.-> ALWI[AuditLogWriterImpl]
        ALWI --> ALR[(AuditLogRepository)]
        BEQ -.-> BEQI[BatchExecutionQueryServiceImpl]
        BRR -.-> BRRI[BatchRerunnerImpl]
        BEQI --> BELR
        BRRI --> BES
        BHC[BatchExecutionHistoryController] --> BHS[BatchExecutionHistoryService]
        BHS --> BELR
        BHS --> REG
    end

    DJ[("각 도메인의 DailyJob")] -.등록.-> DJR & REG
    SJ[("각 도메인의 StandaloneJob")] -.등록.-> REG
```

묶음을 실제로 도는 로직과 재개 경로(`resume`)는 Service 계층의 `BatchJobRunner`가 갖고, `DailyJobScheduler`(Entry,
`job/`)에는 점유 확인과 스케줄, 이어받기 트리거만 남겼다. "Entry 는 누구에게도 불리지 않는다"(설계 문서 1.5절)
때문이다. `BatchExecutionRetryService`는 `resume`을 부르지 않는다. 행을 요청 표식으로 되돌리면 배치 서버의
`DailyJobScheduler.takeOverStale`이 집어 `resume`을 부른다(#1231).

### 상태 변경

```mermaid
stateDiagram-v2
    [*] --> RUNNING: claim (점유) / requestClaim (분석 수동 재계산, 소유자는 요청 표식, #1238)
    [*] --> RUNNING: requestNotStarted (시작하지 못한 오늘 묶음, 소유자는 NOT_STARTED 표식, #1516)
    RUNNING --> SUCCESS: succeed
    RUNNING --> FAILED: fail (자동 재실행 상한 또는 비일시적 오류)
    RUNNING --> RUNNING: takeOver (배치 서버가 이어받음, 소유자가 바뀌고 세대가 오른다)
    RUNNING --> RUNNING: release (돌다 만 서버가 내놓음, 소유자는 ABANDONED 표식, #1510)
    FAILED --> RUNNING: requestRetry (관리자 수동, 소유자는 요청 표식, #362, #1231) / retry, rerun, requestRerun (분석)
    SUCCESS --> RUNNING: rerun, requestRerun (분석만)
```

| 전이 | 일으키는 쪽 | 나가는 이벤트 | 금지일 때 응답 |
|---|---|---|---|
| FAILED -> RUNNING (requestRetry) | 관리자(HTTP, #362). 배치 서버의 이어받기가 집어 돈다(#1231) | 없음 | `404`(행 없음), `409`(FAILED 아님) |
| FAILED/SUCCESS -> RUNNING (rerun) | 분석(`BatchRerunner`) | 없음 | 해당 없음. 분석 내부에서 판정 |
| 없음/FAILED/SUCCESS -> RUNNING (requestClaim, requestRerun) | 분석의 수동 재계산(A-05). 소유자를 요청 표식으로 두어 배치 서버의 이어받기가 집어 돈다(#1238) | 없음 | 해당 없음. 분석이 `409`로 판정 |

### 주요 흐름

```mermaid
sequenceDiagram
    participant C as BatchExecutionRetryController
    participant S as BatchExecutionRetryService
    participant E as BatchExecutionService
    participant A as AuditLogWriter
    participant D as DailyJobScheduler (배치 서버)
    participant R as BatchJobRunner

    C->>S: retry(adminId, jobName, businessDate)
    S->>S: registry.classify(jobName).isRetryable() [트랜잭션 밖]
    S->>E: findByJobNameAndBusinessDate [조회]
    S->>E: requestRetry(jobName, businessDate) [조건부 UPDATE, 소유자는 요청 표식, 트랜잭션 1]
    S->>A: write(감사 로그) [트랜잭션 1]
    S-->>C: runId (202)
    Note over D: 1분 안의 다음 이어받기 스캔
    D->>E: takeOverStale [요청 표식인 행을 기다리지 않고 집는다, 트랜잭션 2]
    D->>R: resume(jobName, businessDate, attemptNo)
    R->>E: succeed 또는 fail [트랜잭션 3]
```

| 실패 지점 | 남는 상태 | 다시 요청하면 |
|---|---|---|
| 감사 로그 기록 실패 | 같은 트랜잭션의 조건부 UPDATE 도 롤백되어 행은 FAILED, 감사 로그 없음 | 관리자가 다시 누르면 처음부터 다시 간다 |
| 커밋 뒤, 배치 서버가 집기 전 | 행은 RUNNING, 소유자는 요청 표식 | 배치 서버의 다음 이어받기 스캔이 집는다. 배치 서버가 하나도 없으면 아무도 집지 않는다 |
| 배치 서버가 집은 뒤 재개 중에 그 서버가 죽음 | 행은 RUNNING, 소유자는 그 배치 서버 | 생존 신호가 멈춰 2분 뒤 다른 배치 서버가 이어받아 같은 `BatchJobRunner.resume` 경로로 다시 돈다 |

묶음이 실패한 뒤의 흐름은 아래와 같다.

```mermaid
sequenceDiagram
    participant D as DailyJobScheduler (배치 서버)
    participant R as BatchJobRunner
    participant E as BatchExecutionService
    participant M as DailyBundleMetrics

    D->>R: runBundle(오늘)
    R->>E: fail(단계), fail(DAILY_0000)
    R-->>D: 예외 없이 돌아온다
    D->>E: isFailed(DAILY_0000, 오늘)
    D->>D: FAILED 면 예외를 던진다 (스케줄러 지표와 트레이스에 실패로 남는다)
    loop 30초마다, 배치 서버마다
        D->>E: renewOwned [생존 신호를 먼저 보낸다]
        D->>E: releaseAbandoned [실패도 기록하지 못한 행이 있으면 내놓는다]
        D->>M: refresh
        alt 00:10 전
            M->>E: isFailed(DAILY_0000, 오늘)
        else 00:10 부터
            M->>E: isUnfinished(DAILY_0000, 오늘)
        end
        M->>M: batch_daily_bundle_failed 를 1 또는 0 으로 쓴다
    end
```

예외는 실행 한 번이 실패했다는 기록이고, 게이지는 오늘 묶음이 아직 실패한 채 있다는 상태다(#1505). 둘을 함께 두는 것은
예외만으로는 이어받거나 다시 돌린 묶음의 실패가 묶음의 실행으로 남지 않고, 고쳤는지도 알 수 없어서다.

게이지는 마감(00:10) 전에는 `FAILED`만 실패로 보고, 마감부터는 성공하지 못한 묶음을 모두 실패로 본다. `FAILED`만 보면
실패를 기록하지 못해 `RUNNING`으로 남은 묶음과 점유하지 못해 행이 없는 묶음을 놓친다. 행이 없는 것은 이전 영업일의
묶음 기록이 있을 때만 실패로 본다. 낮에 빈 DB로 띄운 환경은 오늘 00:00에 돌 서버가 없었다.

묶음 밖 작업은 같은 생존 신호가 게이지 `batch_execution_failed`(꼬리표 `job_name`)로 낸다(#1530). 그 작업의 가장 최근 영업일 행이
`FAILED`면 1이고, 아니거나 행이 없으면 0이다. 이어받거나 관리자가 다시 돌린 작업은 스케줄러를 거치지 않고 쿠폰 배치는 예외를
잡아 실행 이력에만 남겨, 스케줄러 지표로는 실패를 알 수 없다. 실패를 세지 않고 이력을 읽으므로 다시 돌려 성공하면 0으로 돌아온다.

가장 최근 영업일만 본다. 지난 영업일의 실패를 고치지 않았어도 그 뒤의 영업일이 성공하면 0이다. 성공하지 못한 채 `RUNNING`으로
남은 행과 시작하지 못해 행이 없는 것도 잡지 않는다. 묶음 밖 작업에는 묶음의 마감 같은 기준이 없다.

## 7. 트랜잭션과 동시성

| 흐름 | 한 트랜잭션에 묶는 것 | 트랜잭션 밖 |
|---|---|---|
| 수동 재실행 접수(#362) | 조건부 UPDATE(requestRetry)와 감사 로그 기록 | 상태 조회. 실제 재개(resume)는 배치 서버의 이어받기가 따로 돈다(#1231) |
| 배치 상태 전환(claim/succeed/fail/renew 등) | 그 UPDATE 또는 INSERT 하나 | 그 전후의 작업 실행 자체 |

- 실제 재개(`BatchJobRunner.resume`)는 요청을 받은 서버가 아니라 배치 서버의 이어받기가 트랜잭션 밖에서 돈다(#1231).
  00:00 묶음은 여러 단계가 걸려 오래 걸릴 수 있어 요청 스레드나 DB 트랜잭션을 묶어 두지 않고, 배치 설정의 시간 제한을 받게 한다.
- 감사 로그 기록이 실패하면 같은 트랜잭션의 조건부 UPDATE 도 롤백되어 행이 `FAILED`로 남는다.

| 상황 | 확인할 것 | 예 |
|---|---|---|
| 같은 요청이 다시 옴 | 멱등 키와 UNIQUE | (job_name, business_date) UNIQUE, 상태 조건부 UPDATE |
| 같은 회원의 요청이 동시에 옴 | 회원 단위 상한 | 해당 없음. 관리자 행위라 회원 단위 개념이 없다 |
| 여러 회원이 같은 자원에 씀 | 수량, 잔액 초과 | 해당 없음 |
| 이벤트가 늦거나 순서가 바뀜 | 늦은 이벤트가 최신 상태를 덮는지 | 해당 없음. 이 도메인은 이벤트를 받지 않는다 |

묶음 밖 작업의 재개(`BatchJobRunner.resume`)는 생존 확인, 재실행 기록, 닫기의 조건부 UPDATE에 소유자와 함께 넘겨받은 세대를 넣는다(#591). 같은 서버가 새 세대를 잡은 뒤 낡은 시도가 끝나도 새 시도의 행은 바뀌지 않는다. 세대를 받지 않는 기존 메서드는 쿼리에 `null`을 넘겨 소유자만 본다. `null`은 그 메서드만 넘기고, 세대를 받는 메서드는 `int`로 받아 세대 검사가 빠지지 않게 한다.

경쟁 지점은 모두 조건부 UPDATE다. 비관 잠금은 `findByJobNameAndBusinessDateForUpdate`
(`assertCurrentAttempt`)와 00:00 묶음의 단계 동시성 테스트(`BatchJobRunnerTest`)가 쓴다.
영업일은 Asia/Seoul 00:00 기준이고(`BatchExecutionService.businessDate`), 한 번에 다루는
건수의 상한은 해당 없음(한 번에 한 (job_name, business_date)만 다룬다).

## 8. 외부 API

해당 없음. 이 도메인은 외부 API를 부르지 않는다.

## 9. 실패 처리

| 흐름 | 불리하게 남는 경우 | 누구에게 | 막는 방법 |
|---|---|---|---|
| 수동 재실행 접수(#362) | 상태가 RUNNING으로 바뀌었는데 재개가 영원히 안 도는 경우 | 그 배치 작업에 기대는 모든 사용자(예: 00:00 묶음이 멈추면 그날 서비스가 영향받는다) | 배치 서버의 `takeOverStale`이 요청 표식인 행을 다음 스캔에 집는다. 집은 서버가 죽으면 2분 뒤 다른 배치 서버가 이어받는다. 배치 서버가 하나도 없으면 막지 못한다 |
| 00:00 묶음의 실패와 마감 초과(#1505) | 실패한 단계 뒤가 돌지 않은 채 하루가 간다. 후보 적재까지 가지 못하면 피드가 빈다. 실패해도 이어가는 단계(#1507)는 그 단계의 일만 빠진다 | 모든 회원과 그날 광고를 내는 점주 | 자동으로 되돌리지 않는다. `batch_daily_bundle_failed` 로 경보를 울려 관리자가 다시 돌리게 한다. DB 가 끊겨 실패도 기록하지 못한 묶음은 서버가 내놓아 이어받기가 다시 돈다(#1510). 00:00 에 시작하지 못해 행이 없는 묶음은 이어받기가 시작한다(#1516) |

세부 대상별 장애 처리는 [ops_장애_처리_설계.md](./ops_장애_처리_설계.md)에 있다.

## 10. 배치

이 도메인은 00:00 묶음과 묶음 밖 작업의 순서·중복 실행 방지·이어받기 틀 자체를 소유한다.
그 틀의 규칙은 [런치캐치_배치_운영.md](./런치캐치_배치_운영.md) 2장이, 구현 대응표는 3장이
갖는다. 여기서 다시 쓰지 않는다. `ops` 자신은 00:00 묶음에 등록하는 작업이 없다(작업 내용은
각 업무 도메인이 등록한다).

00:00 묶음이 끝나야 하는 때(마감)와 그 근거도 [런치캐치_배치_운영.md](./런치캐치_배치_운영.md) 2장이 갖는다.

## 11. 성능

| 적을 것 | 예 |
|---|---|
| 요청 하나의 비용(수동 재실행 접수) | DB 읽기 1(classify는 메모리 조회, 행 조회 1), DB 쓰기 1(조건부 UPDATE) + 감사 로그 쓰기 1, 트랜잭션 1 |
| 생존 신호 한 번의 비용 | 배치 서버마다 30초에 DB 쓰기 1(`renewOwned`)과 읽기 2(오늘 묶음의 행은 UNIQUE 인덱스로 한 행, 묶음 밖 작업의 최근 실패는 같은 인덱스로 작업마다 한 행). 마감이 지났는데 그 행이 없으면 이전 기록이 있는지 한 번 더 읽는다. 돌다 만 행이 있을 때만 쓰기가 영업일마다 1 늘어난다 |
| 처리량 계산 | 관리자가 누르는 수동 동작이라 목표 TPS를 두지 않는다 |
| 확인 방법 | 해당 없음 |

## 12. 테스트와 미정 사항

| 미정 항목 | 어디까지 정해졌나 | 막는 것 |
|---|---|---|
| 플랫폼 설정값의 쓰기 경로(갱신, 이력) | 읽기만 있고 쓰기는 없다. `updated_by` 컬럼만 있다 | 관리자 화면이 정해져야 한다 |
| 플랫폼 설정값의 캐시 | 캐시 없이 읽을 때마다 DB를 읽는다. 영업일 경계 작업이 캐시된 값을 보지 않는 효과가 있다 | 읽는 횟수가 늘어 DB 부담이 커지면 정해야 한다 |
