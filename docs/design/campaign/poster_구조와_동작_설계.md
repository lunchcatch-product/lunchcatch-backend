# poster 구조와 동작 설계

<!-- toc -->
- [1. 범위](#1-범위)
- [2. 애그리거트와 패키지](#2-애그리거트와-패키지)
- [3. 저장](#3-저장)
- [4. 판정 규칙](#4-판정-규칙)
  - [따로 검사하지 않는 것](#따로-검사하지-않는-것)
- [5. 모듈 연결](#5-모듈-연결)
- [6. 주요 흐름](#6-주요-흐름)
- [7. 트랜잭션과 동시성](#7-트랜잭션과-동시성)
- [8. 외부 API](#8-외부-api)
  - [생성기 선택과 생성 끄기](#생성기-선택과-생성-끄기)
  - [안전 검사 구현 선택](#안전-검사-구현-선택)
  - [Codex 인증](#codex-인증)
- [9. 실패 처리](#9-실패-처리)
- [10. 배치](#10-배치)
- [11. 성능](#11-성능)
  - [지표](#지표)
- [12. 테스트와 한계](#12-테스트와-한계)
<!-- /toc -->

## 1. 범위

| 적을 것 | 내용 |
|---|---|
| 맡는 기능과 근거 | 포스터 자동 검수(명세서 FR-054, [lc#535](https://github.com/lunch-catch/lc-backend/issues/535)). 캠페인 ID 로 포스터를 검사해 `PASS`/`FAIL` 과 사유를 돌려주고 `poster_moderation_result` 에 남긴다 |
| 맡는 기능과 근거 | 포스터 생성 처리(FR-051, #44, #46). 생성 요청을 저장하고, 요청을 받은 API 서버가 커밋 뒤에 Codex CLI 로 배경 이미지를 만들어 포스터를 저장한다. 끝나지 않은 채 남은 요청은 배치 서버의 정리 작업이 실패로 끝낸다. 채택되지 않은 생성 이미지는 보관 기간이 지난 뒤 04:00 정리 작업이 S3 에서 지운다. 생성 건수와 시간, 재시도는 지표로 낸다 |
| 맡지 않는 것과 그 소유 | 검수를 부르고 캠페인을 `DRAFT` 에서 `SCHEDULED` 로 바꾸는 일은 캠페인 활성화(FR-044)가 한다. 포스터 생성 요청과 조회 API 는 [`poster-api-design.md`](./poster-api-design.md) 가 가진다. 검수 기준을 바꾸는 관리(FR-026)는 범위 밖이다 |

이 문서는 검수, 생성 처리, 포스터와 생성 요청의 저장 구조를 다룬다. API 하나하나의 처리 순서와 그렇게 정한
이유는 `poster-api-design.md`가 갖는다.

## 2. 애그리거트와 패키지

| 애그리거트 | 테이블 | 지키는 규칙 |
|---|---|---|
| `poster` | `poster`, `poster_moderation_result` | 캠페인당 포스터 1건(`uk_poster_campaign_id`). 공개된 캠페인의 포스터는 바뀌지 않는다. 검수는 할 때마다 결과 한 행을 쌓고 고치지 않는다 |
| `poster_generation` | `poster_generation` | 캠페인당 끝나지 않은(`PENDING`, `RUNNING`) 생성 요청은 1건이다. 같은 캠페인의 같은 `requestId`는 1건이다(`uk_poster_generation_request`). 상태는 `PENDING`에서 `RUNNING`을 거쳐 `SUCCEEDED`나 `FAILED`로만 간다 |

```
campaign/poster/
├── ForbiddenExpressionDictionary.java   금지 표현 사전. 리소스 파일을 서버가 뜰 때 한 번 읽는다
├── PosterEditLimits.java                점주가 고치는 텍스트와 글자 크기의 허용 범위
├── PosterGenerationMetrics.java         생성 건수, 걸린 시간, Codex 시간 초과, 재시도, 안전 검사에 걸린 수의 Micrometer 지표
├── PosterImageUrlResolver.java          objectKey 를 URL 로 바꾼다
├── PosterSlotValue.java                 slot_values JSON 의 슬롯 하나
├── PosterSlots.java                     slot_values JSON 과 슬롯 인라인 스타일을 다루는 함수 모음
├── PosterLayout.java                    서버 레이아웃. 생성 이미지를 배경으로 넣고 글자 슬롯을 채워 HTML 을 만든다
├── PosterPromptTopicFilter.java         생성 요청 문구에 디자인 단어가 없으면 이미지를 만들기 전에 그 문구를 버린다
├── PosterPromptValidator.java           점주의 생성 요청 문구를 모델에 보내기 전에 거른다
├── PosterSlotValidator.java             포스터 HTML 의 슬롯 규칙(슬롯 넷과 글자 슬롯의 모양)
├── client/
│   ├── CodexCommandAbsentCondition.java Codex 실행 설정이 없거나 비었을 때 참이다. 가짜 생성기가 쓴다
│   ├── CodexCommandPresentCondition.java 위의 반대다. Codex 생성기가 쓴다
│   ├── CodexPosterImageGenerator.java   Codex CLI(codex exec)를 띄워 포스터 배경 이미지를 만든다. Codex 실행 설정이 있을 때 뜬다
│   ├── FakePosterImageGenerator.java    고정 PNG 를 돌려준다. Codex 실행 설정이 없을 때 뜬다
│   ├── PosterImageGenerator.java        배경 이미지를 만드는 일의 인터페이스
│   ├── PosterImageInspection.java       그 결과(READ, UNREADABLE, TOOL_FAILURE)
│   ├── PosterImageInspector.java        S3 에서 이미지 크기를 읽고 Rekognition DetectText 로 글자를 찾는다
│   ├── PosterImageSafety.java           안전 검사의 결과(SAFE, BLOCKED, TOOL_FAILURE)
│   ├── PosterImageSafetyChecker.java    안전 검사의 인터페이스
│   ├── FakePosterImageSafetyChecker.java 항상 SAFE 인 대역. local 과 test 프로필에서만 뜬다
│   └── RekognitionPosterImageSafetyChecker.java Rekognition DetectModerationLabels 로 막을 라벨이 나오는지 본다. local 과 test 가 아닌 프로필에서 뜬다
├── config/
│   ├── PosterGenerationConfig.java      Codex 전용 실행기(가상 스레드) 빈
│   ├── PosterGenerationProperties.java  campaign.poster-generation.* 설정
│   └── RekognitionConfig.java           RekognitionClient 빈. 리전은 s3.region 과 같다
├── controller/
│   ├── OwnerPosterController.java
│   └── PosterController.java
├── dto/
│   ├── PosterGenerationRequest.java
│   ├── PosterGenerationResponse.java
│   ├── PosterImagePrepareUploadRequest.java
│   ├── PosterImagePrepareUploadResponse.java
│   ├── OwnerPosterResponse.java         점주가 보는 포스터. 조회와 텍스트 수정이 함께 돌려준다
│   ├── PosterModerationOutcome.java     검수 결과와 사유 목록
│   ├── PosterResponse.java
│   ├── PosterSlotsResponse.java
│   └── PosterUpdateRequest.java
├── entity/
│   ├── ModerationFailReason.java        FAIL 사유 코드 5개
│   ├── ModerationResult.java            PASS, FAIL
│   ├── Poster.java
│   ├── PosterGeneration.java            생성 요청 한 행
│   ├── PosterGenerationFailure.java     생성 실패 사유와 그 오류 코드
│   ├── PosterGenerationStatus.java      PENDING, RUNNING, SUCCEEDED, FAILED
│   ├── PosterModerationResult.java      검수 결과 한 행
│   └── StringListJsonConverter.java     객체 키 배열과 JSON 컬럼을 바꾼다
├── job/
│   ├── PosterGenerationCleanupJob.java  끝나지 않은 채 남은 생성 요청을 실패로 끝낸다. 배치 서버에서만 돈다
│   └── PosterImageRetentionJob.java     매일 04:00 에 보관 기간이 지난 채택되지 않은 생성 이미지를 지운다. 배치 서버에서만 돈다
├── repository/
│   ├── PosterGenerationRepository.java
│   ├── PosterModerationResultRepository.java
│   └── PosterRepository.java
└── service/
    ├── PosterEditService.java
    ├── PosterGenerationProcessor.java   생성 요청 한 건을 Codex 전용 실행기에서 처리한다
    ├── PosterGenerationRateLimiter.java 점주별 분당, 하루 호출 제한
    ├── PosterGenerationService.java     생성 요청의 접수와 상태 조회, 남은 요청 정리
    ├── PosterImageRetentionService.java 보관 기간이 지난 채택되지 않은 생성 이미지를 S3 에서 지운다
    ├── PosterModerationService.java     검수의 입구
    ├── PosterQueryService.java
    └── PosterUploadService.java         업로드 URL 발급, 업로드한 사진 확인, 포스터 저장
```

`PosterModerationResult` 는 `Poster` 를 연관관계가 아니라 `posterId` 로만 참조한다. 포스터가 자기
검수 이력을 조회하는 기능이 없어서다. 캠페인 활성화는 같은 campaign 도메인이라 `contract` 를 두지 않는다.

## 3. 저장

| 적을 것 | 내용 |
|---|---|
| DB 제약과 코드 검사 | `chk_poster_moderation_result`(FAIL 이면 사유 필수)를 `PosterModerationResult.fail()` 이 한 번 더 검사한다 |
| 사유 형식 | `ModerationFailReason` 이름을 쉼표로 이어 `reason`(200자)에 넣는다. 예: `FORBIDDEN_EXPRESSION,TEXT_RATIO_EXCEEDED`. 코드 5개를 모두 이어도 200자를 넘지 않는다. 화면 문구는 코드를 받는 캠페인 활성화가 붙인다 |
| 기준값 | 숫자 기준(텍스트 비율 0.5, 최소 가로·세로 200px)은 `application.yml` 의 `campaign.moderation.*` 에 두고 환경 변수로 바꾼다. 금지 표현은 `src/main/resources/campaign/moderation/forbidden-expressions.txt` 에 둔다. FR-026 의 기준 관리가 생기면 둘 다 DB 로 옮긴다 |
| 생성 요청 표 | `poster_generation` 은 `campaign_id`, `request_id`(64자), `status`, `food_image_keys`와 `venue_image_keys`(JSON 배열), `prompt`, `error_code`, `result_image_key`(255자, NULL 허용), `started_at`, `finished_at`, `created_at`, `updated_at` 을 갖는다. 유일 제약 `uk_poster_generation_request (campaign_id, request_id)`, 정리 작업이 오래된 끝나지 않은 요청을 찾는 `(status, created_at)` 인덱스, 캠페인의 끝나지 않은 요청을 찾는 `(campaign_id, status)` 인덱스를 둔다. `result_image_key` 는 성공한 요청이 만든 이미지의 S3 키이고, 포스터를 저장하는 같은 트랜잭션에서 남긴다. 실패한 요청과 이 열이 생기기 전의 요청은 NULL 이다. 보관 기간이 지나 정리 작업이 그 객체를 지우면 이 열도 NULL 로 비운다 |
| 생성 이미지 | Codex 가 만든 PNG 를 `campaigns/{campaignId}/poster/generated/{generationId}-{시도 번호}.png` 에 그대로 저장하고, 포스터의 `image_object_key` 에 그 키를 넣는다. 사진을 끼우던 칸의 키가 생성 이미지의 키로 바뀌므로 검수와 조회는 그대로다. 생성 이미지의 키는 점주가 올린 사진으로 받지 않는다(`POSTER-019`). 포스터가 가리키지 않는 생성 이미지는 그 요청을 처리한 서버가 처리를 끝낼 때 바로 지운다. 글자가 나와 다시 만든 앞 시도와 실패로 끝난 요청의 이미지다. 저장 트랜잭션이 예외로 끝나면 커밋됐는지 알 수 없어 그 이미지는 지우지 않는다. 다시 생성해 포스터의 이미지가 바뀌어도 이전 생성 이미지는 그때 지우지 않는다. 그 이미지는 채택되지 않은 이미지가 되어 보관 기간(7일)을 둔 뒤 "10. 배치" 의 정리 작업이 지운다. 크기 상한은 아직 정하지 않았다 |
| 템플릿 표 | 템플릿을 만들고 고르는 코드와 `template`, `template_version`, `template_quota` 표, `poster.template_id` 가 없다. campaign V20 이 템플릿으로 만든 옛 포스터와 그 검수 결과를 지우고 표와 열을 지운다. 그 캠페인은 포스터를 잃어 점주가 다시 생성해야 한다. 옛 포스터를 가리는 코드도 없어 다시 생성할 때와 쿠폰 조건이 바뀔 때 모든 포스터를 같은 경로로 다룬다. 이미 적용된 반복 마이그레이션 `R__team_templates.sql` 과 `R__templates_posters.sql` 은 지우거나 이름을 바꾸면 Flyway 검증이 막혀 이름은 그대로 두고 템플릿을 넣던 내용을 뺐다. 이력이 없는 DB 는 기본 세계 `V1` 이 템플릿 표를 읽어 돌 수 없어 건너뛰고 기준선에서 시작한다(#66 에서 임시로 정함) |

## 4. 판정 규칙

| 기준(FR-026) | 판정 | 사유 코드 |
|---|---|---|
| 금지 표현 | 포스터 `title`, `slot_values` 의 텍스트 값, 이미지 속 글자(DetectText 의 `LINE`)에서 찾는다. 이미지 슬롯의 URL 과 HTML 태그, 속성은 보지 않는다 | `FORBIDDEN_EXPRESSION` |
| 해상도 | 가로나 세로가 200px 보다 작으면 FAIL 이다 | `RESOLUTION_TOO_LOW` |
| 텍스트 비율 | 글자 줄 상자의 면적 비율 합이 0.5 를 넘으면 FAIL 이다. 상자가 겹쳐 1 을 넘으면 1 로 자른다 | `TEXT_RATIO_EXCEEDED` |
| 이미지 형식 | 이미지를 디코딩하지 못하면 FAIL 이다. Rekognition 은 부르지 않는다 | `IMAGE_UNREADABLE` |
| 검수 도구 장애 | S3 읽기나 Rekognition 이 실패하거나 시간을 넘기면 FAIL 이다(FR-054) | `MODERATION_TOOL_FAILURE` |

걸린 사유는 하나에서 멈추지 않고 모두 모은다. 점주가 한 번 고칠 때 전부 고칠 수 있게 하려는 것이다.

금지 표현은 공백을 지우고 소문자로 맞춘 뒤 글자 그대로 찾는다. 정규식으로 해석하지 않는다.
목록은 표시광고법, 식품 등의 표시·광고에 관한 법률, G마켓 표시·광고 가이드라인을 출처로
음식점 광고에 맞는 것만 골랐다. `최고`, `프리미엄` 처럼 메뉴 이름에 흔한 표현은 넣지 않았다.

### 따로 검사하지 않는 것

- **제목 길이(FR-026 의 카드 제목 20자)**: 포스터 `title` 은 서버가 가게 이름으로 만들고 점주가 고칠 수 없다. 검사하면 점주가 고칠 방법이 없는 FAIL 이 생겨서 뺐다.
- **전후 비교 이미지**: 서버 레이아웃의 `image` 슬롯은 하나다. 이미지 모델이 그 한 장 안에 전후 비교를 그릴 수는 있고 서버가 막지 못한다. 생성 지시에서 비교 구도를 쓰지 않게 한다.

## 5. 모듈 연결

| 입구 | 부르는 쪽 |
|---|---|
| `PosterModerationService.moderate(campaignId)` | 캠페인 활성화(FR-044, `CampaignActivationService`) |
| `PosterGenerationProcessor.dispatch(generationId)` | `PosterGenerationService`. 생성 요청을 커밋한 뒤 같은 서버에서 부른다 |
| `PosterGenerationService.failUnfinished()` | `PosterGenerationCleanupJob`. 배치 서버의 스케줄러가 부른다 |
| `PosterImageRetentionService.purge()` | `PosterImageRetentionJob`. 배치 서버의 스케줄러가 04:00 에 부르고, 멈춘 실행을 이어받은 서버와 관리자 수동 재실행도 부른다 |
| `PosterUploadService.refillCouponTexts(campaign, targetMenuName)` | 쿠폰 조건 저장(`CampaignCouponConditionService`). `DRAFT` 를 덮어쓴 같은 트랜잭션에서 부른다 |

## 6. 주요 흐름

```mermaid
sequenceDiagram
    participant A as 캠페인 활성화
    participant S as PosterModerationService
    participant DB as MySQL
    participant I as PosterImageInspector
    participant S3 as S3
    participant R as Rekognition
    A->>S: moderate(campaignId)
    S->>DB: poster 조회
    S->>S: 포스터 글자의 금지 표현
    S->>I: inspect(imageObjectKey)
    I->>S3: GetObject(헤더만 읽고 닫음)
    I->>R: DetectText(S3 객체)
    I-->>S: 크기, 글자 비율, 찾은 글자
    S->>DB: poster_moderation_result 저장
    S-->>A: PASS/FAIL, 사유
```

생성 처리의 흐름이다. 단계마다 무엇을 하는지는 `poster-api-design.md` 의 "포스터 생성 처리" 가 갖는다.

```mermaid
sequenceDiagram
    participant G as PosterGenerationService
    participant P as PosterGenerationProcessor
    participant DB as MySQL
    participant S3 as S3
    participant C as Codex CLI
    participant R as Rekognition
    G->>DB: 캠페인 잠금, PENDING 저장, 커밋
    G->>P: dispatch(generationId)
    G-->>G: 201 응답
    P->>P: 세마포어 자리를 기다림
    P->>DB: 행 잠금, PENDING 이면 RUNNING
    P->>S3: 사진을 임시 디렉터리로 받기
    P->>C: codex exec(사진, 지시, 점주 문구)
    C-->>P: --json 출력(스레드 ID)
    P->>P: Codex 홈의 generated_images/{스레드 ID} 에서 이미지를 가져오고 그 폴더를 지움
    P->>S3: 생성 이미지 저장
    P->>R: DetectText(생성 이미지)
    alt 글자가 있다
        P->>C: 다시 생성(1회)
    else 글자가 없다
        P->>R: DetectModerationLabels(생성 이미지)
        alt 막을 라벨이 나온다
            P->>C: 다시 생성(위의 1회를 함께 쓴다)
        end
    end
    P->>DB: 지금의 쿠폰 조건과 가게 이름으로 글자 계산
    P->>DB: 캠페인 잠금, DRAFT 확인, 쿠폰 조건 대조, 행 잠금, 포스터 저장, SUCCEEDED
```

## 7. 트랜잭션과 동시성

`PosterModerationService` 는 트랜잭션을 걸지 않는다. 포스터 조회와 결과 저장은 저장소 호출마다
짧은 트랜잭션으로 끝나고, S3 와 Rekognition 호출은 그 밖에서 한다. 외부 호출을 기다리는 동안
DB 커넥션을 잡아 두지 않기 위해서다.

같은 캠페인을 동시에 검수하면 결과 두 행이 쌓인다. 결과는 이력이라 둘 다 남아도 어긋나지 않는다.
같은 캠페인의 활성화를 한 번만 처리하는 일은 캠페인 활성화가 맡는다.

**생성은 요청을 받은 서버가 처리한다.** 요청 서비스는 `PENDING` 행을 커밋한 뒤 그 `generationId` 를 같은 서버의
Codex 전용 실행기(`posterGenerationExecutor`)에 넘기고 응답한다. 그 요청은 받은 서버만 알아 두 서버가 같은 요청을
처리하지 않는다. 주기적으로 `PENDING` 을 찾는 워커는 두지 않는다. 그래서 서버가 내려가면 그 서버가 맡던 요청을
이어받는 곳이 없고, "9. 실패 처리" 의 정리 작업이 끝낸다.

**서버 한 대가 동시에 띄우는 Codex 수에 상한을 둔다.** 실행기의 스레드는 세마포어 자리를 얻어야 Codex 를 띄운다.
자리를 기다리는 동안 요청은 `PENDING` 이다. 자리를 얻으면 행을 잠가 `PENDING` 일 때만 `RUNNING` 과 `started_at` 을 쓰고
커밋한다. 상한은 서버당 1개다(`campaign.poster-generation.concurrency`). API 서버(t3.small, 2 GiB)는 JVM 힙이 메모리의
60% 라 Codex 프로세스를 여럿 띄울 여유가 없다. 요청이 몰려도 Codex 수는 API 서버 수를 넘지 않는다.

**실행기는 가상 스레드라 Codex 를 기다리는 동안 OS 스레드를 내려놓는다.** Java 21 의 `Process.waitFor()` 는
기다리는 가상 스레드를 멈추고 OS 스레드에서 내린다. 그동안 그 OS 스레드는 다른 가상 스레드를 돌린다. 세마포어 자리를
기다리는 스레드도 같다. 다만 동시 실행이 세마포어로 서버당 1개라 고정 크기 풀을 썼어도 차이는 작다. 요청 스레드를
바로 돌려주는 효과는 어느 쪽이든 같다.

**Codex 와 S3, Rekognition 호출은 트랜잭션 밖에서 한다.** 1분 넘는 호출 동안 DB 커넥션을 잡지 않기 위해서다.
시작과 끝만 짧은 트랜잭션에서 행을 잠가 상태를 바꾼다.

**저장은 캠페인 잠금 안에서 한다.** 포스터를 쓰기 전에 캠페인 행을 `findByIdForUpdate` 로 잠그고 `DRAFT` 를 다시 본다.
텍스트 수정과 활성화도 같은 잠금을 거쳐 셋의 순서가 정해진다. 그다음 생성 요청 행을 잠가 `RUNNING` 인지 본다. 정리 작업이
먼저 끝낸 요청이면 포스터를 쓰지 않는다. 캠페인을 먼저 잠그는 순서는 요청 접수와 같다.

**쿠폰 조건이 바뀌면 생성 포스터의 할인과 시간 글자를 맞춘다.** 쿠폰 조건 저장은 `DRAFT` 를 잠가 덮어쓴 같은 트랜잭션에서
`refillCouponTexts` 를 불러 두 글자만 새 조건으로 다시 채운다. 생성 처리는 이미지를 만든 뒤 저장 트랜잭션 바로 앞에서 글자를
계산한다. 생성에 걸리는 1분 넘는 동안 바뀐 쿠폰 조건은 이렇게 담긴다. 글자를 계산한 뒤 잠그기 전에 쿠폰 조건이 바뀌면 잠금 안에서
조건을 대조해 `POSTER-032` 로 끝낸다. 남는 한계는 "12. 테스트와 한계" 에 적는다.

## 8. 외부 API

| 대상 | 호출 | 제약 |
|---|---|---|
| S3 | `GetObject`. 스트림의 헤더만 읽어 크기를 구하고 닫는다 | `S3Config` 의 타임아웃(시도 3초, 전체 5초)을 그대로 쓴다 |
| Rekognition | `DetectText`. S3 객체를 직접 넘겨 이미지를 서버로 받지 않는다 | 서울 리전만 허용된다(lc-infra #9 의 `aws:RequestedRegion`). 타임아웃 5초, SDK 재시도 끔. 검수와 생성 이미지의 글자 검출이 함께 쓴다 |
| Rekognition | `DetectModerationLabels`. 생성 이미지의 S3 객체를 직접 넘기고 `MinConfidence` 로 `campaign.poster-generation.safety-min-confidence` 를 보낸다 | `DetectText` 와 같은 클라이언트라 리전, 타임아웃, 재시도 설정도 같다. 서버 역할에 `rekognition:DetectModerationLabels` 권한이 있어야 하고 없으면 호출이 실패해 모든 생성이 `POSTER-032` 로 끝난다 |
| S3 | 생성 처리가 사진을 `GetObject` 로 임시 디렉터리에 받고 생성 이미지를 `PutObject` 로 올린다 | `S3Config` 의 타임아웃을 그대로 쓴다 |
| Codex CLI | `codex exec --json --skip-git-repo-check --ephemeral --sandbox workspace-write` 를 프로세스로 띄우고 사진을 `--image` 로, 지시와 점주 문구를 표준 입력으로 넘긴다. Codex 가 내장 이미지 생성 도구로 만든 이미지는 Codex 홈의 `generated_images/{스레드 ID}/` 에 남는다. 서버가 `--json` 출력의 `thread.started` 에서 스레드 ID 를 읽어 그 이미지를 가져오고 폴더를 지운다. 파일을 옮기는 일을 Codex 에게 시키면 이미지 내용을 명령 인자에 넣거나 승인이 필요한 명령을 써서 실패하는 일이 있었다 | 한 번에 180초(`codex-timeout`)를 넘기면 프로세스를 끝낸다. 인증은 아래 "Codex 인증" 을 따르고 앱은 인증을 다루지 않는다. 다시 시도는 처리기가 정한다 |

개발 서버와 운영 서버는 서버 역할 권한으로 부른다(lc-infra #9). 로컬에는 AWS 키가 없어 검수가
`MODERATION_TOOL_FAILURE` 로 끝난다. `PASS` 흐름은 개발 서버에서 확인한다.

### 생성기 선택과 생성 끄기

두 항목은 #106 에서 임시로 정했다. 확정은 아래 각 항목이 가리키는 곳에서 한다.

- **Codex 실행 설정이 없으면 가짜 생성기가 뜬다(임시).** `local` 이나 `test` 프로필에서 `campaign.poster-generation.codex-command` 가 없거나 비어 있으면 `FakePosterImageGenerator` 가, 그 밖에는 `CodexPosterImageGenerator` 가 뜬다. 두 빈은 같은 설정값과 프로필을 보고 서로 반대로 판정하는 조건(`CodexCommandAbsentCondition`, `CodexCommandPresentCondition`)을 달아 함께 뜨지 않는다. `@ConditionalOnProperty` 는 빈 문자열을 값이 있는 것으로 보므로 쓰지 않았다. 가짜는 사진과 문구와 상관없이 400x600 고정 PNG 를 `result.png` 로 써서 돌려주고, 처리기는 그 뒤를 실제와 같이 진행한다. 기본 설정(`application.yml`)은 `codex` 를 두어 배포 환경의 동작을 바꾸지 않고, `local` 프로필만 이 값을 비워 둔다. 로컬에서 실제 Codex 를 쓰려면 `POSTER_GENERATION_CODEX_COMMAND` 를 준다. 가짜는 `local` 이나 `test` 프로필에서만 뜬다. 그 밖의 프로필에서 이 값이 비면 가짜로 넘어가지 않고 `CodexPosterImageGenerator` 가 `IllegalStateException` 으로 시작을 거부한다. 배포에서 값이 실수로 비어 고정 이미지가 점주 포스터로 저장되고 검수를 통과해 공개되는 일을 막으려는 것이다.
- **`campaign.poster-generation.enabled` 로 생성을 끈다(임시).** 기본값은 `true` 다. 끄는 환경 변수는 `POSTER_GENERATION_ENABLED` 다. 꺼져 있으면 `PosterGenerationService.request` 가 요청을 `FAILED`(`POSTER-032`)로 접수하고 처리기에 넘기지 않으므로 Codex 도 S3 도 Rekognition 도 부르지 않는다. 응답 모양은 [`poster-api-design.md`](./poster-api-design.md) 의 "포스터 생성 요청"이 갖는다. 서버를 다시 띄워야 값이 바뀐다.

### 안전 검사 구현 선택

로컬에서는 안전 검사 대역이 항상 통과시킨다. 실제 Rekognition 호출은 배포 환경에서만 한다. 구현은 프로필만으로 정하고 설정으로 켜고 끄는
키는 두지 않는다. `local` 과 `test` 프로필에서는 `FakePosterImageSafetyChecker` 가, 그 밖의 프로필에서는
`RekognitionPosterImageSafetyChecker` 가 뜬다. 배포에서 대역이 뜨면 안전 검사가 사라지므로 `@Profile` 로 배포 프로필을 배제하고,
`PosterImageSafetyCheckerSelectionTest` 가 프로필마다 어느 쪽이 뜨는지 본다. 배포 환경이 `local` 이나 `test` 프로필을 켜지 않는 것이 전제다. 함께 켜면 대역이 뜨며 가짜 생성기와 같은 프로필 규칙이다. 글자 검사는 대역이 없고 호출이 실패하면 건너뛴다.

### Codex 인증

**Codex 는 API 키가 아니라 ChatGPT 계정으로 로그인해 부른다.** API 키로 부르면 이미지 한 장과 에이전트 토큰마다
API 요금이 들고, ChatGPT 로그인은 구독 플랜의 사용 한도 안에서 쓰여 따로 청구되지 않는다. 앱은 `codex exec` 를 띄울
뿐이라 Codex 는 앱 프로세스를 띄운 OS 계정에 설정된 인증을 쓴다. 인증 파일(`~/.codex/auth.json`)을 서버에 두고 갱신하는
일은 lunchcatch-infra 가 갖는다.

- **서버용으로 따로 만든 ChatGPT 계정을 쓰고 개인 계정은 쓰지 않는다.**
- **서버마다 따로 로그인한 인증 파일을 둔다.** Codex 의 CI 안내서는 같은 파일을 여러 기계나 동시 작업이 나눠 쓰지 말라고 한다. 한 서버가 토큰을 갱신하면 다른 서버의 복사본이 끊길 수 있다. 서버 한 대가 Codex 를 1개씩만 띄우는 것은 안내서가 말하는 "직렬로 도는 작업마다 파일 하나" 와 맞는다.
- **갱신된 파일이 재배포 뒤에도 남게 한다.** Codex 는 약 8일마다, 그리고 인증이 실패하면 토큰을 갱신해 그 파일에 다시 쓴다. 배포 때마다 처음 받은 파일로 덮으면 이미 회전된 토큰으로 돌아가 인증이 실패한다.
- **인증이 만료되거나 회전으로 끊기면 그 서버의 생성 요청이 모두 `POSTER-032` 로 끝난다.** 앱은 인증 실패를 다른 Codex 실패와 구별하지 않는다. 만료와 회전은 lunchcatch-infra 가 감지한다. 구독 플랜의 사용 한도를 다 써도 같은 실패로 끝난다.
- **약관 위험을 안고 간다.** OpenAI 이용 약관은 개인용 서비스에 적용되고, 계정을 다른 사람이 쓰게 하는 것과 출력을 자동으로 뽑아 가는 것을 금지 항목에 둔다. 점주의 요청을 개인 구독 계정으로 처리하는 것은 여기에 걸릴 여지가 있다. 걸리면 그 계정이 정지되고 포스터 생성이 멈춘다. Codex 문서도 자동화에는 API 키를 권한다.
- **Codex 프로세스에는 `PATH`, `HOME`, `CODEX_HOME` 만 넘긴다.** Codex 는 점주 사진과 문구를 받아 모델이 고른 도구를 돌린다. 명령을 쓰지 말라는 지시는 프롬프트에만 있어 모델의 판단에 기댄다. 그래서 API 서버의 AWS, DB, JWT 자격증명을 환경 변수로 물려주지 않는다. `PATH` 는 실행 파일을 찾고 `HOME` 은 Codex 가 기본 경로를 정하는 데 쓴다. `CODEX_HOME` 은 서버가 생성 이미지를 가져오는 Codex 홈과 같은 값으로 넣는다. 인증은 Codex 홈의 `auth.json` 이 갖고 환경 변수로 받지 않는다. 프록시 변수(`HTTPS_PROXY` 등)도 넘기지 않는다. 서버가 프록시로 바깥에 나가게 되면 그 변수를 목록에 더한다.
- **API 키로 바꾸는 일은 서버 설정만 고친다.** 앱이 인증을 다루지 않으므로 서버에서 `codex login --with-api-key` 로 다시 로그인하면 된다. 그때는 생성 한 건마다 API 요금이 든다.

## 9. 실패 처리

외부 호출 실패와 타임아웃은 예외로 올리지 않고 `MODERATION_TOOL_FAILURE` 로 FAIL 한다(FR-054).
기본 처리와 다른 이유는 [`campaign_장애_처리_설계.md`](./campaign_장애_처리_설계.md) 에 있다.
포스터가 없으면 `POSTER-020` 을 그대로 올린다.

생성 처리의 실패는 요청을 `FAILED` 로 끝내고 `error_code` 에 사유를 남긴다. 기존 포스터는 건드리지 않는다.

| 실패 | 처리 |
|---|---|
| Codex 가 0 이 아닌 코드로 끝나거나, 스레드 폴더에 이미지를 남기지 않거나, 180초를 넘김 | `POSTER-032` |
| 사진을 S3 에서 받지 못하거나 생성 이미지를 올리지 못함 | `POSTER-032` |
| 이미지 모델의 콘텐츠 필터가 거부 | Codex 가 거부를 다른 실패와 구별해 알려 주지 않아 `POSTER-032` 로 끝난다. 구별할 방법이 확인되면 `POSTER-033` 으로 나눈다. 같은 입력으로 다시 해도 거부되므로 다시 시도하지 않는다 |
| 1회 다시 생성해도 글자가 검출됨 | `POSTER-034` |
| 만든 이미지가 안전 검사에 걸림 | 글자 검사와 다시 만드는 횟수(`text-retries`)를 함께 쓰며 1회 다시 만든다. 계속 걸리면 `POSTER-035` 로 끝낸다. 시도마다 올린 이미지는 모두 지운다. 점주에게는 걸린 라벨과 신뢰도를 알리지 않는다 |
| 생성 이미지를 Rekognition 이 디코딩하지 못함 | `POSTER-032` |
| Rekognition 이 실패함 | 글자 검출을 건너뛰고 저장한다. 활성화 때 검수가 다시 보므로 글자가 많으면 그때 걸린다 |
| 안전 검사의 Rekognition 호출이 실패하거나 시간을 넘김 | 그 이미지를 쓰지 않고 다시 만들지도 않고 `POSTER-032` 로 끝낸다. 올린 이미지는 모두 지운다. 글자 검사 도구 실패와 달리 건너뛰지 않는다. 이유는 `campaign_장애_처리_설계.md` 가 갖는다 |
| 저장 직전에 캠페인이 `DRAFT` 가 아님 | `CAMPAIGN-006` |
| 생성이 꺼져 있음(`campaign.poster-generation.enabled=false`) | 호출 제한을 센 뒤 요청을 `FAILED` 와 `POSTER-032` 로 접수하고 처리기에 넘기지 않는다. 요청 문구와 사진 키 범위는 검사하고 S3 확인만 하지 않아 S3 가 멈춰도 이렇게 끝난다(#106 에서 임시로 정함) |
| 서버가 처리 중에 내려감 | 그 서버가 맡던 요청은 `PENDING` 이나 `RUNNING` 으로 남고 다른 서버가 이어받지 않는다. 배치 서버의 `PosterGenerationCleanupJob` 이 1분마다 돌아 요청 시각부터 15분이 지난 끝나지 않은 요청을 `POSTER-032` 로 끝낸다. 점주는 새 `requestId` 로 다시 요청한다. 서버를 내릴 때 실행 중인 Codex 를 기다리지 않고 끊는다 |
| 정리 작업이 끝낸 뒤에 생성이 끝남 | 저장할 때 행이 `RUNNING` 이 아니면 포스터를 쓰지 않는다. 한 서버에 요청이 몰려 세마포어 자리를 오래 기다린 요청도 15분이 지나면 이렇게 끝난다. 한 건은 최악 약 6분(180초 x 2회)이라 한 서버에 세 건이 겹치면 셋째가 15분을 넘을 수 있다 |

생성 이미지를 S3 에 저장한 뒤 실패하면 그 이미지는 어느 포스터도 가리키지 않고 남는다. 그 요청을 처리한 서버가 끝낼 때 바로 지운다. 지우지 못해 남은 이미지는 "10. 배치" 와 "12. 테스트와 한계" 가 갖는다.

## 10. 배치

`PosterImageRetentionJob` 이 매일 04:00(한국 시간)에 채택되지 않은 생성 이미지를 지운다. 00:00 묶음에 넣지 않고 `batch_execution_log` 의
`CAMPAIGN_POSTER_IMAGE_RETENTION` 으로 점유하는 묶음 밖 작업(`StandaloneJob`)이다. 같은 시각에 도는 분석의 `EventLogRetentionJob` 과 같은 틀이다.

| 적을 것 | 내용 |
|---|---|
| 작업이 하는 일 | 뒤 요청이 성공해 포스터의 이미지가 바뀐 지 보관 기간(`image-retention`, 기본 7일)이 지난 요청의 `result_image_key` 객체를 S3 에서 지우고 그 열을 NULL 로 비운다. 한 번에 `image-cleanup-batch-size`(기본 100)건씩 요청 번호 순으로 읽어 끝까지 지운다 |
| 읽는 상태 | `poster_generation` 의 `result_image_key`, 같은 캠페인의 뒤 성공 요청의 `finished_at`, `poster.image_object_key`. 포스터가 지금 가리키는 키와 뒤 성공 요청이 없는 이미지는 찾지 않는다. 그 캠페인의 `generated/` 바로 아래가 아닌 키는 지우지 않는다. 점주가 올린 사진은 `result_image_key` 에 들어오지 않는다 |
| 같은 날 두 번 돌면 | 지운 요청은 키가 NULL 이라 다시 찾지 않는다. 객체는 지웠는데 키를 비우지 못한 건은 다음 실행이 같은 객체를 다시 지우고 S3 의 삭제는 없는 키에도 성공한다. 결과가 같다 |
| 실패하면 그날 서비스는 | 영향이 없다. 지우지 못한 이미지는 공개되지 않은 채 남고 다음 날 다시 찾는다. 한 건의 삭제가 실패해도 나머지를 계속 지운다. 한 번에 읽은 건이 모두 실패하면 S3 가 멈춘 것으로 보고 그 실행을 멈춘다 |
| 끝나야 하는 때(마감) | 마감 없음. 점주 요청 경로가 읽지 않고 늦어져도 남는 객체가 하루 더 남을 뿐이다 |

**보관 기간을 뒤 요청이 성공한 때부터 센다.** 한 캠페인은 끝나지 않은 요청이 하나뿐이라 요청 번호가 큰 성공 요청이 뒤 요청이고, 그 요청이 성공하는 순간 앞 요청의
이미지가 채택에서 밀려난다. 이미지를 만든 때부터 세면 오래 채택된 이미지가 밀려나자마자 지워진다. 보관 기간 안에는 지우지 않는다는 결정과 맞지 않는다.

**점주 사진과 덮어쓸 때의 삭제.** 포스터를 덮어써도 이전 이미지를 그 자리에서 지우지 않는다. 지우는 곳이 이 작업 하나라 점주 사진 경로를 건드릴 길이 없고, 보관 기간 안에 점주가 이전 이미지를 다시 쓸 일도 막지 않는다.

**처리기가 지우지 못한 시도 이미지는 찾지 않는다.** 글자나 안전 검사에 걸려 버려진 이미지는 `PosterGenerationProcessor` 가 끝낼 때 바로 지운다. 그 삭제가 실패하면 `result_image_key` 가 없는 객체가 S3 에 남는다.
이 작업은 DB 만 보므로 그 객체를 찾지 못한다. S3 목록 조회로 찾으려면 캠페인마다 `campaigns/{id}/poster/generated/` 를 훑거나 버킷의 `campaigns/` 전체를 훑어야 한다. 객체 수에 비례하는 호출을 매일 하는 비용에 견줘,
삭제 실패가 드문 일이라 그 비용을 지지 않았다. 남은 객체는 처리기의 WARN `POSTER_GENERATION_IMAGE_CLEANUP_FAILED` 로그의 `objectKey` 로 찾아 지운다. 남는 양이 문제가 되면 S3 수명 주기 규칙이나 목록 조회로 바꾼다.

`result_image_key` 가 NULL 인 과거 요청이 만든 이미지(이 열이 생기기 전의 요청)도 이 작업이 찾지 못한다.

찾는 쿼리는 `result_image_key` 가 비지 않은 요청을 요청 번호 순으로 훑고, 그 열과 보관 기간으로 범위를 읽는 인덱스는 없다. 같은 캠페인의 뒤 성공 요청을 보는 안쪽 조회는 `(campaign_id, status)` 인덱스를 쓴다.
요청 행이 쌓이면 느려질 수 있다. 행 수를 모르는 채 인덱스를 더하지 않았다. 필요하면 마이그레이션이 먼저다.

끝난 생성 요청 행을 지우는 기간은 정하지 않았다.

## 11. 성능

금지 표현 사전은 메모리의 `Set` 이고, 검사할 글자는 많아야 수백 자다. 이미지 크기는 헤더만
읽어서 10MB 이미지도 앞부분만 받는다. 검수는 활성화 요청 때만 돈다.

생성은 요청 스레드를 잡지 않는다. 생성 요청 API 는 검사와 행 하나의 저장만 하고, 상태 조회는 기본 키 조회 한 번이다.
생성 처리량은 서버 수와 서버 한 대의 동시 생성 수의 곱으로 묶이고, 넘치는 요청은 `PENDING` 으로 기다린다.

### 지표

`PosterGenerationMetrics` 가 Micrometer 로 내보낸다. 이름과 꼬리표, 시계열 수를 막는 규칙은 [지표 설계](../../observability/지표_설계.md) 5장의 표가 갖고, 여기는 무엇을 세는지를 적는다.
점주나 캠페인, 요청 식별자는 꼬리표에 넣지 않는다. 시계열이 요청마다 불어나기 때문이다. 서버당 Codex 1개 제한은 실행기의 세마포어가 이미 막아 벌크헤드 지표를 따로 두지 않는다. 경보는 두지 않는다.

| 지표 | 세는 것 |
|---|---|
| `campaign_poster_generation_total` | 끝난 생성 요청 수. `result` 는 `success` 이거나 실패 사유 코드(`POSTER-032`, `POSTER-033`, `POSTER-034`, `POSTER-035`, `CAMPAIGN-006`)다. 처리기가 요청을 끝낼 때와 접수 단계에서 끝낼 때(생성이 꺼짐), 정리 작업이 끝나지 않은 요청을 끝낼 때 센다. 처리기가 행을 잠가 본 상태가 이미 끝나 있으면 세지 않는다 |
| `campaign_poster_generation_duration` | 처리기가 요청 하나를 시작한 때부터 끝낼 때까지 걸린 시간. `outcome` 은 `success` 와 `failure` 다. 세마포어 자리를 기다린 시간은 넣지 않는다. 구간의 상한은 `unfinished-timeout` 이다 |
| `campaign_poster_codex_timeout_total` | Codex 실행이 `codex-timeout` 을 넘겨 끊긴 횟수. 시도마다 센다 |
| `campaign_poster_generation_retry_total` | 검사에 걸려 이미지를 다시 만든 횟수. `reason` 은 `text`(글자 검출)와 `unsafe`(안전 검사)다. 마지막 시도에서 걸려 더 만들지 않는 것은 세지 않는다 |
| `campaign_poster_image_unsafe_total` | 안전 검사에 걸린 이미지 수. 다시 만들지 않는 마지막 시도도 센다 |

건수는 저장 트랜잭션을 커밋하기 전에 센다. 커밋이 실패하면 한 건을 더 센다.

## 12. 테스트와 한계

| 항목 | 내용 |
|---|---|
| 단위 테스트 | `RekognitionPosterImageSafetyCheckerTest`, `PosterImageSafetyCheckerSelectionTest`, `ForbiddenExpressionDictionaryTest`, `PosterGenerationProcessorTest`, `PosterGenerationRateLimiterTest`, `PosterGenerationServiceTest`, `PosterGenerationTest`, `CodexPosterImageGeneratorTest`(실제 Codex 대신 같은 인자를 받는 셸 스크립트를 띄움), `FakePosterImageGeneratorTest`, `PosterImageGeneratorSelectionTest`(설정값에 따라 두 구현 중 하나만 뜨는지), `PosterGenerationMetricsTest`, `PosterGenerationPropertiesTest`(보관 기간이 0 이하면 거부), `PosterImageRetentionServiceTest`, `PosterImageRetentionJobTest`, `PosterUploadServiceTest`(덮어쓸 때 S3 를 부르지 않음), `PosterImageInspectorTest`(S3Client, RekognitionClient 를 Mockito 로 바꿈), `PosterModerationServiceTest` |
| 통합 테스트 | `OwnerPosterGenerationSecurityIntegrationTest`. 생성 요청과 상태 조회의 역할, 소유권, 다른 캠페인의 생성 요청 ID 를 실제 입구부터 본다 |
| 통합 테스트 | `PosterImageRetentionIntegrationTest`. 채택된 이미지와 보관 기간 안의 이미지를 남기고 지난 것만 지우는 쿼리, 삭제 실패 때 키를 남기는 것, 점유와 실행 기록을 실제 MySQL 로 본다. S3 는 목이다 |
| 통합 테스트 | `PosterModerationIntegrationTest`. `PosterImageInspector` 를 스텁하고 결과 저장과 DB 제약을 본다 |
| 단어 100개 | DetectText 는 이미지 하나에서 단어를 100개까지만 찾는다. 글자가 아주 많은 포스터는 비율이 실제보다 낮게 나와 PASS 될 수 있다(`#535` 댓글) |
| 근사치 | 글자 줄 상자의 넓이를 더한 값이다. 기울어진 글자나 아주 작은 글자, 손글씨는 덜 잡혀 비율이 낮게 나올 수 있다 |
| OCR 오인식 | 이미지 속 글자를 잘못 읽으면 금지 표현을 놓치거나 엉뚱하게 걸 수 있다 |
| 형식과 크기 | DetectText 는 JPEG, PNG 와 S3 15MB 까지만 받는다. 업로드가 같은 두 형식과 10MB 상한을 이미 지킨다. 생성 이미지의 형식과 크기 상한은 아직 정하지 않았고, 정할 때 이 제약을 지킨다 |
| 한글 검출 | DetectText 가 한글을 얼마나 읽는지 확인하지 않았다. 못 읽으면 이미지 모델이 그린 한글을 놓쳐 생성 직후 검사와 검수의 글자 비율이 모두 낮게 나온다 |
| Codex 인증 | 실제 Codex 생성은 로컬에서 ChatGPT 로그인으로만 확인했다. API 서버마다 따로 로그인한 인증 파일로 도는지와 재배포 뒤에도 갱신된 파일이 남는지는 확인하지 않았다 |
| 생성 파일이 남는 경우 | 처리하던 서버가 내려가면 그 요청의 생성 이미지와 Codex 홈의 파일이 남는다. 요청을 실패로 끝내는 정리 작업은 파일을 지우지 않는다. 처리기가 지우지 못한 시도 이미지와 `result_image_key` 가 NULL 인 과거 요청의 이미지도 04:00 정리 작업이 찾지 못한다("10. 배치"). 남은 이미지는 공개되지 않는다. 남는 양이 문제가 되면 S3 수명 주기 규칙이나 목록 조회로 찾는다 |
| 생성 중 쿠폰 변경 | 생성 처리가 글자를 계산한 뒤 캠페인을 잠그기까지 수 밀리초 사이에 쿠폰 조건이 저장되면, 생성은 `POSTER-032` 로 끝나고 점주가 새 `requestId` 로 다시 요청해야 한다. 잠금 안에서 계산하면 실패 없이 새 조건을 담을 수 있지만, 잠금을 잡은 채 store 를 읽게 되어 그렇게 하지 않았다 |
| 생성 품질 | 이미지 모델이 사진을 얼마나 그대로 살리는지, 글자 자리를 비워 두라는 지시를 따르는지는 서버가 검증하지 못한다. 점주가 미리보기를 보고 다시 생성한다 |
