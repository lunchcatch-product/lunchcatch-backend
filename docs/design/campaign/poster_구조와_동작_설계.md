# poster 구조와 동작 설계

## 1. 범위

| 적을 것 | 내용 |
|---|---|
| 맡는 기능과 근거 | 포스터 자동 검수(명세서 57행, `#535`). 캠페인 ID 로 포스터를 검사해 `PASS`/`FAIL` 과 사유를 돌려주고 `poster_moderation_result` 에 남긴다 |
| 맡는 기능과 근거 | 포스터 생성 처리(FR-051, #44). 생성 요청을 저장해 두고 서버마다 도는 워커가 집어 이미지 모델을 부르고 포스터를 저장한다 |
| 맡지 않는 것과 그 소유 | 검수를 부르고 캠페인을 `DRAFT` 에서 `SCHEDULED` 로 바꾸는 일은 캠페인 활성화(47행)가 한다. 포스터 생성 요청과 조회 API 는 [`poster-api-design.md`](./poster-api-design.md) 가 가진다. 검수 기준을 바꾸는 관리(29행)는 범위 밖이다 |

이 문서는 검수, 생성 처리의 워커, 포스터와 생성 요청의 저장 구조를 다룬다. API 하나하나의 처리 순서와 그렇게 정한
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
├── PosterImageUrlResolver.java          objectKey 를 URL 로 바꾼다
├── PosterSlotValue.java                 slot_values JSON 의 슬롯 하나
├── PosterSlots.java                     slot_values JSON 과 슬롯 인라인 스타일을 다루는 함수 모음
├── PosterLayout.java                    서버 레이아웃. 생성 이미지를 배경으로 넣고 글자 슬롯을 채워 HTML 을 만든다
├── client/
│   ├── PosterImageGenerator.java        OpenAI 이미지 모델을 부른다
│   ├── PosterImageInspection.java       그 결과(READ, UNREADABLE, TOOL_FAILURE)
│   └── PosterImageInspector.java        S3 에서 이미지 크기를 읽고 Rekognition DetectText 로 글자를 찾는다
├── config/
│   └── RekognitionConfig.java           RekognitionClient 빈. 리전은 s3.region 과 같다
├── controller/
│   ├── OwnerPosterController.java
│   └── PosterController.java
├── dto/
│   ├── PosterGenerationRequest.java
│   ├── PosterGenerationResponse.java
│   ├── PosterImagePrepareUploadRequest.java
│   ├── PosterImagePrepareUploadResponse.java
│   ├── PosterModerationOutcome.java     검수 결과와 사유 목록
│   ├── PosterResponse.java
│   ├── PosterSlotsResponse.java
│   └── PosterUpdateRequest.java
├── entity/
│   ├── ModerationFailReason.java        FAIL 사유 코드 5개
│   ├── ModerationResult.java            PASS, FAIL
│   ├── Poster.java
│   ├── PosterGeneration.java            생성 요청 한 행
│   ├── PosterGenerationStatus.java      PENDING, RUNNING, SUCCEEDED, FAILED
│   └── PosterModerationResult.java      검수 결과 한 행
├── job/
│   └── PosterGenerationWorker.java      생성 요청을 집어 처리한다
├── repository/
│   ├── PosterGenerationRepository.java
│   ├── PosterModerationResultRepository.java
│   └── PosterRepository.java
└── service/
    ├── PosterEditService.java
    ├── PosterGenerationService.java     생성 요청의 접수와 상태 조회
    ├── PosterModerationService.java     검수의 입구
    ├── PosterQueryService.java
    └── PosterUploadService.java         업로드 URL 발급과 포스터 저장
```

`PosterModerationResult` 는 `Poster` 를 연관관계가 아니라 `posterId` 로만 참조한다. 포스터가 자기
검수 이력을 조회하는 기능이 없어서다. 캠페인 활성화는 같은 campaign 도메인이라 `contract` 를 두지 않는다.

## 3. 저장

| 적을 것 | 내용 |
|---|---|
| DB 제약과 코드 검사 | `chk_poster_moderation_result`(FAIL 이면 사유 필수)를 `PosterModerationResult.fail()` 이 한 번 더 검사한다 |
| 사유 형식 | `ModerationFailReason` 이름을 쉼표로 이어 `reason`(200자)에 넣는다. 예: `FORBIDDEN_EXPRESSION,TEXT_RATIO_EXCEEDED`. 코드 5개를 모두 이어도 200자를 넘지 않는다. 화면 문구는 코드를 받는 캠페인 활성화가 붙인다 |
| 기준값 | 숫자 기준(텍스트 비율 0.5, 최소 가로·세로 200px)은 `application.yml` 의 `campaign.moderation.*` 에 두고 환경 변수로 바꾼다. 금지 표현은 `src/main/resources/campaign/moderation/forbidden-expressions.txt` 에 둔다. 29행의 기준 관리가 생기면 둘 다 DB 로 옮긴다 |
| 생성 요청 표 | `poster_generation` 은 `campaign_id`, `request_id`(64자), `status`, `food_image_keys`와 `venue_image_keys`(JSON 배열), `prompt`, `error_code`, `attempt_count`, `started_at`, `finished_at`, `created_at`, `updated_at` 을 갖는다. 유일 제약 `uk_poster_generation_request (campaign_id, request_id)`, 워커가 집을 행을 찾는 `(status, id)` 인덱스, 캠페인의 끝나지 않은 요청을 찾는 `(campaign_id, status)` 인덱스를 둔다 |
| 생성 이미지 | 이미지 모델이 만든 이미지를 `campaigns/{campaignId}/poster/generated/{generationId}-{시도 번호}.{ext}` 에 저장하고, 포스터의 `image_object_key` 에 그 키를 넣는다. 사진을 끼우던 칸의 키가 생성 이미지의 키로 바뀌므로 검수와 조회는 그대로다. 형식과 크기 상한은 아직 정하지 않았다 |
| 템플릿 표 | 템플릿을 없애면 `poster.template_id`(NOT NULL, `fk_poster_template`)가 가리킬 곳이 없어진다. 컬럼을 NULL 허용으로 바꿔 옛 포스터의 값만 남길지, 컬럼과 템플릿 표를 함께 지울지는 구현 이슈에서 정한다("아직 정해지지 않은 것") |

## 4. 판정 규칙

| 기준(29행) | 판정 | 사유 코드 |
|---|---|---|
| 금지 표현 | 포스터 `title`, `slot_values` 의 텍스트 값, 이미지 속 글자(DetectText 의 `LINE`)에서 찾는다. 이미지 슬롯의 URL 과 HTML 태그, 속성은 보지 않는다 | `FORBIDDEN_EXPRESSION` |
| 해상도 | 가로나 세로가 200px 보다 작으면 FAIL 이다 | `RESOLUTION_TOO_LOW` |
| 텍스트 비율 | 글자 줄 상자의 면적 비율 합이 0.5 를 넘으면 FAIL 이다. 상자가 겹쳐 1 을 넘으면 1 로 자른다 | `TEXT_RATIO_EXCEEDED` |
| 이미지 형식 | 이미지를 디코딩하지 못하면 FAIL 이다. Rekognition 은 부르지 않는다 | `IMAGE_UNREADABLE` |
| 검수 도구 장애 | S3 읽기나 Rekognition 이 실패하거나 시간을 넘기면 FAIL 이다(57행) | `MODERATION_TOOL_FAILURE` |

걸린 사유는 하나에서 멈추지 않고 모두 모은다. 점주가 한 번 고칠 때 전부 고칠 수 있게 하려는 것이다.

금지 표현은 공백을 지우고 소문자로 맞춘 뒤 글자 그대로 찾는다. 정규식으로 해석하지 않는다.
목록은 표시광고법, 식품 등의 표시·광고에 관한 법률, G마켓 표시·광고 가이드라인을 출처로
음식점 광고에 맞는 것만 골랐다. `최고`, `프리미엄` 처럼 메뉴 이름에 흔한 표현은 넣지 않았다.

### 따로 검사하지 않는 것

- **제목 길이(29행의 카드 제목 20자)**: 포스터 `title` 은 서버가 가게 이름으로 만들고 점주가 고칠 수 없다. 검사하면 점주가 고칠 방법이 없는 FAIL 이 생겨서 뺐다.
- **전후 비교 이미지**: 서버 레이아웃의 `image` 슬롯은 하나다. 이미지 모델이 그 한 장 안에 전후 비교를 그릴 수는 있고 서버가 막지 못한다. 생성 지시에서 비교 구도를 쓰지 않게 한다.

## 5. 모듈 연결

| 입구 | 부르는 쪽 |
|---|---|
| `PosterModerationService.moderate(campaignId)` | 캠페인 활성화(47행, `CampaignActivationService`) |
| `PosterGenerationWorker` | 스케줄러. 서버마다 돈다 |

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
    participant W as PosterGenerationWorker
    participant DB as MySQL
    participant S3 as S3
    participant O as OpenAI
    participant R as Rekognition
    W->>DB: PENDING 한 건을 SKIP LOCKED 로 집어 RUNNING 으로 바꿈
    W->>S3: 사진 읽기
    W->>O: 이미지 생성(사진, 지시, 점주 문구)
    O-->>W: 이미지
    W->>S3: 생성 이미지 저장
    W->>R: DetectText(생성 이미지)
    alt 글자가 있다
        W->>O: 다시 생성(정한 횟수까지)
    end
    W->>W: 서버 레이아웃에 글자를 얹어 HTML 생성
    W->>DB: 캠페인 잠금, DRAFT 확인, 포스터 저장, SUCCEEDED
```

## 7. 트랜잭션과 동시성

`PosterModerationService` 는 트랜잭션을 걸지 않는다. 포스터 조회와 결과 저장은 저장소 호출마다
짧은 트랜잭션으로 끝나고, S3 와 Rekognition 호출은 그 밖에서 한다. 외부 호출을 기다리는 동안
DB 커넥션을 잡아 두지 않기 위해서다.

같은 캠페인을 동시에 검수하면 결과 두 행이 쌓인다. 결과는 이력이라 둘 다 남아도 어긋나지 않는다.
같은 캠페인의 활성화를 한 번만 처리하는 일은 캠페인 활성화가 맡는다.

**생성 요청은 서버 여러 대가 함께 처리한다.** 워커는 `PENDING` 인 행을 `SELECT ... FOR UPDATE SKIP LOCKED` 로 한 건 집고,
같은 트랜잭션에서 `RUNNING` 과 `started_at` 을 쓰고 커밋한다. 다른 서버의 워커는 잠긴 행을 건너뛰어 같은 요청을 두 번 집지 않는다.
이미지 모델 호출과 S3, Rekognition 호출은 이 트랜잭션 밖에서 한다. 1분 넘는 호출 동안 DB 커넥션을 잡지 않기 위해서다.

**서버 한 대가 동시에 처리하는 생성 수에 상한을 둔다.** 상한만큼 처리 중이면 새 행을 집지 않아 나머지는 `PENDING` 으로 기다린다.
요청이 몰려도 이미지 모델 호출 수가 서버 수와 상한의 곱을 넘지 않는다. 상한 값은 아직 정하지 않았다.

**워커는 두 가지로 깨어난다.** 생성 요청의 커밋 뒤에 같은 서버의 워커를 바로 깨워 기다림을 줄이고, 일정한 간격으로도 돌아
다른 서버가 받은 요청과 되돌린 요청을 집는다. 간격은 아직 정하지 않았다.

**저장은 캠페인 잠금 안에서 한다.** 포스터를 쓰기 전에 캠페인 행을 `findByIdForUpdate` 로 잠그고 `DRAFT` 를 다시 본다.
텍스트 수정과 활성화도 같은 잠금을 거쳐 셋의 순서가 정해진다.

## 8. 외부 API

| 대상 | 호출 | 제약 |
|---|---|---|
| S3 | `GetObject`. 스트림의 헤더만 읽어 크기를 구하고 닫는다 | `S3Config` 의 타임아웃(시도 3초, 전체 5초)을 그대로 쓴다 |
| Rekognition | `DetectText`. S3 객체를 직접 넘겨 이미지를 서버로 받지 않는다 | 서울 리전만 허용된다(lc-infra #9 의 `aws:RequestedRegion`). 타임아웃 5초, SDK 재시도 끔. 검수와 생성 이미지의 글자 검출이 함께 쓴다 |
| OpenAI | 이미지 모델에 점주 사진을 참조 이미지로 넘겨 세로 포스터 이미지를 받는다 | 모델 이름, 품질, 크기, 시간 제한은 아직 정하지 않았다. API 키를 둘 곳은 lunchcatch-infra 가 정한다. SDK 재시도는 끄고 다시 시도는 워커가 정한다 |

개발 서버와 운영 서버는 서버 역할 권한으로 부른다(lc-infra #9). 로컬에는 AWS 키가 없어 검수가
`MODERATION_TOOL_FAILURE` 로 끝난다. `PASS` 흐름은 개발 서버에서 확인한다.

## 9. 실패 처리

외부 호출 실패와 타임아웃은 예외로 올리지 않고 `MODERATION_TOOL_FAILURE` 로 FAIL 한다(57행).
기본 처리와 다른 이유는 [`campaign_장애_처리_설계.md`](./campaign_장애_처리_설계.md) 에 있다.
포스터가 없으면 `POSTER-020` 을 그대로 올린다.

생성 처리의 실패는 요청을 `FAILED` 로 끝내고 `error_code` 에 사유를 남긴다. 기존 포스터는 건드리지 않는다.

| 실패 | 처리 |
|---|---|
| OpenAI 가 실패하거나 시간을 넘김 | `POSTER-032` |
| OpenAI 콘텐츠 필터가 거부 | `POSTER-033`. 같은 입력으로 다시 해도 거부되므로 다시 시도하지 않는다 |
| 정한 횟수만큼 다시 생성해도 글자가 검출됨 | `POSTER-034` |
| Rekognition 이 실패함 | 글자 검출을 건너뛰고 저장한다. 활성화 때 검수가 다시 보므로 글자가 많으면 그때 걸린다 |
| 저장 직전에 캠페인이 `DRAFT` 가 아님 | `CAMPAIGN-006` |
| 서버가 처리 중에 내려감 | 행이 `RUNNING` 으로 남는다. 워커가 `started_at` 이 정한 시간보다 오래된 `RUNNING` 을 `PENDING` 으로 되돌리고 `attempt_count` 를 올린다. 정한 횟수를 넘으면 `POSTER-032` 로 끝낸다. 시간과 횟수는 아직 정하지 않았다 |

생성 이미지를 S3 에 저장한 뒤 실패하면 그 이미지는 어느 포스터도 가리키지 않고 남는다. 지우는 일은 "10. 배치" 가 갖는다.

## 10. 배치

어느 포스터도 가리키지 않는 생성 이미지와 업로드 사진을 지우는 배치는 이 설계에서 두지 않는다. 쌓이는 양을 본 뒤 S3 수명 주기 규칙이나 배치로 정한다.
끝난 생성 요청 행을 지우는 기간도 같은 때 정한다.

## 11. 성능

금지 표현 사전은 메모리의 `Set` 이고, 검사할 글자는 많아야 수백 자다. 이미지 크기는 헤더만
읽어서 10MB 이미지도 앞부분만 받는다. 검수는 활성화 요청 때만 돈다.

생성은 요청 스레드를 잡지 않는다. 생성 요청 API 는 검사와 행 하나의 저장만 하고, 상태 조회는 기본 키 조회 한 번이다.
생성 처리량은 서버 수와 서버 한 대의 동시 생성 수의 곱으로 묶이고, 넘치는 요청은 `PENDING` 으로 기다린다.

## 12. 테스트와 한계

| 항목 | 내용 |
|---|---|
| 단위 테스트 | `ForbiddenExpressionDictionaryTest`, `PosterImageInspectorTest`(S3Client, RekognitionClient 를 Mockito 로 바꿈), `PosterModerationServiceTest` |
| 통합 테스트 | `PosterModerationIntegrationTest`. `PosterImageInspector` 를 스텁하고 결과 저장과 DB 제약을 본다 |
| 단어 100개 | DetectText 는 이미지 하나에서 단어를 100개까지만 찾는다. 글자가 아주 많은 포스터는 비율이 실제보다 낮게 나와 PASS 될 수 있다(`#535` 댓글) |
| 근사치 | 글자 줄 상자의 넓이를 더한 값이다. 기울어진 글자나 아주 작은 글자, 손글씨는 덜 잡혀 비율이 낮게 나올 수 있다 |
| OCR 오인식 | 이미지 속 글자를 잘못 읽으면 금지 표현을 놓치거나 엉뚱하게 걸 수 있다 |
| 형식과 크기 | DetectText 는 JPEG, PNG 와 S3 15MB 까지만 받는다. 업로드가 같은 두 형식과 10MB 상한을 이미 지킨다. 생성 이미지의 형식과 크기 상한은 아직 정하지 않았고, 정할 때 이 제약을 지킨다 |
| 한글 검출 | DetectText 가 한글을 얼마나 읽는지 확인하지 않았다. 못 읽으면 이미지 모델이 그린 한글을 놓쳐 생성 직후 검사와 검수의 글자 비율이 모두 낮게 나온다 |
| 생성 품질 | 이미지 모델이 사진을 얼마나 그대로 살리는지, 글자 자리를 비워 두라는 지시를 따르는지는 서버가 검증하지 못한다. 점주가 미리보기를 보고 다시 생성한다 |
