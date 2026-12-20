# 포스터 (poster) API 명세

점주의 포스터 생성, 수정, 조회 API와 사용자의 포스터 조회 API의 요청, 응답, 오류를 적는다.
공통 규약(경로, 인증, 응답 봉투, 상태 코드, 식별자, 시각)은 `README.md` 를 따르고 여기서는 반복하지 않는다.
서버가 내부에서 어떻게 처리하는지와 그렇게 정한 이유는 설계서 `../design/campaign/poster-api-design.md` 에 있다.

**표 읽는 법.** 응답 필드 표의 "null" 칸이 "가능"이면 그 필드에 `null` 이 올 수 있고, 언제 오는지는 설명 칸에 적는다.
"아니오"면 항상 값이 있다. 배열은 비어 있을 수는 있어도 `null` 은 아니다.

## 목록

| 메서드 | 경로 | 하는 일 | 권한 |
|---|---|---|---|
| `POST` | `/v1/owner/campaigns/{campaignId}/poster:prepareUpload` | 포스터 생성에 쓸 사진의 업로드 URL 발급 | OWNER |
| `POST` | `/v1/owner/campaigns/{campaignId}/poster/generations` | 포스터 생성 요청 | OWNER |
| `GET` | `/v1/owner/campaigns/{campaignId}/poster/generations/{generationId}` | 포스터 생성 상태 조회 | OWNER |
| `PATCH` | `/v1/owner/campaigns/{campaignId}/poster` | 포스터 텍스트와 글자 크기 수정 | OWNER |
| `GET` | `/v1/owner/campaigns/{campaignId}/poster` | 점주용 포스터 조회 | OWNER |
| `GET` | `/v1/campaigns/{campaignId}/poster` | 사용자용 포스터 조회 | MEMBER |

## 포스터 이미지 업로드

### `POST /v1/owner/campaigns/{campaignId}/poster:prepareUpload`

포스터 생성에 쓸 음식 사진이나 매장 사진을 올릴 presigned PUT URL을 발급합니다. 사진 한 장마다 한 번 부릅니다. 캠페인이 `DRAFT`이고 본인 소유일
때만 가능합니다.

**요청**

```json
{
  "contentType": "image/jpeg",
  "fileSize": 204800
}
```

| 필드 | 타입 | 필수 | 설명 |
|---|---|---|---|
| `contentType` | string | 예 | 파일 MIME 타입입니다. image/jpeg, image/png만 허용합니다 |
| `fileSize` | integer | 예 | 파일 크기(byte)입니다. 10MB(10485760)를 넘을 수 없습니다 |

**응답** `200`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "objectKey": "campaigns/10/poster/5b3f6c2a-9e1d-4b7a-8f0a-1c2d3e4f5a6b.jpg",
    "uploadUrl": "https://..."
  }
}
```

| 필드 | 타입 | null | 설명 |
|---|---|---|---|
| `objectKey` | string | 아니오 | 업로드할 객체 키입니다. 포스터 생성 요청의 `foodImageKeys`나 `venueImageKeys`에 그대로 보냅니다 |
| `uploadUrl` | string | 아니오 | 이 주소로 파일을 직접 PUT 업로드합니다. 10분 안에 사용해야 합니다 |

**오류**

| 상태 | 코드 | 언제 |
|---|---|---|
| `400` | `COMMON-002` | `contentType`이 비었거나 `fileSize`가 비었다 |
| `403` | `CAMPAIGN-001` | 점주 상태가 ACTIVE가 아니다 |
| `403` | `CAMPAIGN-005` | 그 campaignId가 없거나 본인 소유가 아니다 |
| `409` | `CAMPAIGN-006` | 캠페인이 DRAFT 상태가 아니다 |
| `422` | `POSTER-017` | jpg, png가 아닌 파일 형식이다 |
| `422` | `POSTER-018` | 파일 크기가 10MB를 넘는다 |

## 포스터 생성 요청

### `POST /v1/owner/campaigns/{campaignId}/poster/generations`

업로드를 마친 음식 사진과 매장 사진, 점주가 적은 문구로 포스터 생성을 요청한다. 서버는 요청을 저장하고 바로 응답한다. 이미지 생성은 서버가 따로 처리하며 한 번에 수십 초가 걸린다. 결과는 [포스터 생성 상태 조회](#포스터-생성-상태-조회)로 확인한다. 캠페인이 `DRAFT`이고 본인 소유일 때만 가능하다.

디자인은 이미지 모델이 사진을 바탕으로 새로 만든다. 사진을 칸에 끼우지 않는다. 가게명(`eventName`), 할인(`discount`), 시간(`period`) 문구는 이미지 모델이 그리지 않고 서버가 글자로 얹는다. 그래서 문구가 쿠폰 조건과 어긋나지 않는다. `period`는 집행 기간(날짜)이 아니라 쿠폰 사용 가능 시간(예: "매일 11:30 ~ 15:00")이라 집행 기간을 설정하기 전에도 만들 수 있다. 포스터에는 광고 표시를 넣지 않는다.

생성이 성공하면 캠페인의 포스터를 새로 만들거나 덮어쓴다. 점주가 [포스터 텍스트 수정](#포스터-텍스트-수정)으로 고친 가게명 텍스트와 할인 추가 텍스트, 글자 크기는 다시 만들어도 유지된다. 가게명을 고치지 않았다면 다시 만들 때 지금의 가게 이름을 따른다.

**요청**

```json
{
  "requestId": "0f8e3c1a-2b4d-4e6f-9a7b-1c2d3e4f5a6b",
  "foodImageKeys": [
    "campaigns/10/poster/5b3f6c2a-9e1d-4b7a-8f0a-1c2d3e4f5a6b.jpg"
  ],
  "venueImageKeys": [
    "campaigns/10/poster/7c4d8e2f-1a3b-4c5d-9e6f-2a3b4c5d6e7f.png"
  ],
  "prompt": "따뜻한 가을 느낌, 주황색 위주"
}
```

| 필드 | 타입 | 필수 | 설명 |
|---|---|---|---|
| `requestId` | string | 예 | 클라이언트가 만드는 요청 식별자다. 64자 이하다. 같은 값으로 다시 보내면 새로 만들지 않고 처음 만든 생성 요청을 돌려준다 |
| `foodImageKeys` | string[] | 예 | prepareUpload로 받아 업로드까지 마친 음식 사진의 객체 키다. 1장에서 3장까지다 |
| `venueImageKeys` | string[] | 예 | prepareUpload로 받아 업로드까지 마친 매장 사진의 객체 키다. 1장에서 2장까지다 |
| `prompt` | string | 정하지 않음 | 원하는 분위기나 색을 적는 문구다. 100자까지다. 필수 여부는 아직 정하지 않았다(설계서 "아직 정해지지 않은 것"). 가게명, 할인, 시간은 서버가 넣으므로 적지 않는다 |

**응답** `201`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "generationId": 7,
    "campaignId": 10,
    "status": "PENDING",
    "requestedAt": "2026-12-12T11:00:00+09:00"
  }
}
```

| 필드 | 타입 | null | 설명 |
|---|---|---|---|
| `generationId` | integer | 아니오 | 생성 요청 ID다. 상태 조회에 쓴다 |
| `campaignId` | integer | 아니오 | 캠페인 ID다 |
| `status` | string | 아니오 | 생성 상태다. 값은 [포스터 생성 상태 조회](#포스터-생성-상태-조회)의 표와 같다. 같은 `requestId`로 다시 보내면 지금 상태가 온다. 서버가 포스터 생성을 꺼 둔 동안에는 `PENDING`이 아니라 `FAILED`가 오고 `errorCode`가 함께 온다. 이때 응답 코드는 `201`이다 |
| `errorCode` | string | 가능 | 서버가 포스터 생성을 꺼 둔 동안 접수한 요청에는 `POSTER-032`가 온다. 그 밖에는 `null`이다 |
| `requestedAt` | string | 아니오 | 처음 요청을 받은 시각이다 |

**오류**

| 상태 | 코드 | 언제 |
|---|---|---|
| `400` | `COMMON-002` | `requestId`가 비었거나 64자를 넘는다. 사진 배열이 없거나 객체 키가 비었거나 1024자를 넘는다. `prompt`가 100자를 넘는다 |
| `403` | `CAMPAIGN-001` | 점주 상태가 ACTIVE가 아니다 |
| `403` | `CAMPAIGN-005` | 그 campaignId가 없거나 본인 소유가 아니다 |
| `409` | `CAMPAIGN-006` | 캠페인이 DRAFT 상태가 아니다 |
| `409` | `POSTER-028` | 이 캠페인에 아직 끝나지 않은 다른 생성 요청이 있다 |
| `422` | `POSTER-016` | 사진 중 하나가 실제로 업로드되지 않았다 |
| `422` | `POSTER-017` | 업로드된 사진 중 하나가 허용되지 않는 형식이다 |
| `422` | `POSTER-018` | 업로드된 사진 중 하나가 10MB를 넘는다 |
| `422` | `POSTER-019` | 다른 캠페인이나 다른 경로를 가리키는 객체 키가 있다 |
| `422` | `POSTER-022` | `prompt`가 너무 짧다(글자나 숫자가 2자 미만) |
| `422` | `POSTER-023` | `prompt`에 제어 문자나 보이지 않는 서식 문자가 있거나, 화면에서 비어 보이는 문자가 있다 |
| `422` | `POSTER-024` | `prompt`가 프롬프트 인젝션 패턴에 걸렸다 |
| `422` | `POSTER-025` | `prompt`에 전화번호, 사업자번호, 주민번호, 카드번호, 이메일로 보이는 내용이 있다 |
| `422` | `POSTER-030` | 음식 사진이 없거나 3장을 넘거나, 매장 사진이 없거나 2장을 넘는다 |
| `429` | `POSTER-029` | 점주의 생성 요청 한도를 넘었다. `Retry-After` 헤더가 다시 요청할 수 있을 때까지 남은 초를 준다 |

같은 `requestId`로 다시 보낸 요청은 위 검사를 다시 하지 않고 처음 만든 생성 요청을 돌려준다. 그래서 응답을 받지 못했을 때 같은 값으로 바로 다시 보내도 된다.

## 포스터 생성 상태 조회

### `GET /v1/owner/campaigns/{campaignId}/poster/generations/{generationId}`

생성 요청의 상태를 돌려준다. `SUCCEEDED`가 되면 [점주용 포스터 조회](#점주용-포스터-조회)로 새 포스터를 받는다. 캠페인 상태와 무관하게 조회할 수 있다.

**요청**

| 이름 | 위치 | 타입 | 필수 | 설명 |
|---|---|---|---|---|
| `campaignId` | 경로 | integer | 예 | 캠페인 ID |
| `generationId` | 경로 | integer | 예 | 생성 요청 응답으로 받은 ID |

**응답** `200`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "generationId": 7,
    "campaignId": 10,
    "status": "FAILED",
    "errorCode": "POSTER-032",
    "requestedAt": "2026-12-12T11:00:00+09:00",
    "finishedAt": "2026-12-12T11:01:20+09:00"
  }
}
```

| 필드 | 타입 | null | 설명 |
|---|---|---|---|
| `generationId` | integer | 아니오 | 생성 요청 ID다 |
| `campaignId` | integer | 아니오 | 캠페인 ID다 |
| `status` | string | 아니오 | 아래 표의 값 중 하나다 |
| `errorCode` | string | 가능 | 실패한 이유의 오류 코드다. `status`가 `FAILED`일 때만 값이 있고 그 밖에는 `null`이다. 메시지는 [오류 코드](#오류-코드) 표에 있다 |
| `requestedAt` | string | 아니오 | 요청을 받은 시각이다 |
| `finishedAt` | string | 가능 | 성공이나 실패로 끝난 시각이다. 끝나지 않았으면 `null`이다 |

| `status` | 뜻 | 클라이언트가 할 일 |
|---|---|---|
| `PENDING` | 접수했고 아직 시작하지 않았다 | 다시 조회한다 |
| `RUNNING` | 이미지를 만들고 있다 | 다시 조회한다 |
| `SUCCEEDED` | 포스터를 저장했다 | 점주용 포스터 조회로 결과를 받는다 |
| `FAILED` | 포스터를 저장하지 못했다. 기존 포스터는 그대로다 | `errorCode`로 안내하고, 다시 시도하려면 새 `requestId`로 요청한다 |

끈 동안 접수한 요청도 요청 행으로 남는다. 그 `generationId`나 `requestId`로 다시 조회하면 같은 `FAILED`와 `POSTER-032`가 온다. 같은 `requestId`로 다시 보내면 생성을 다시 켠 뒤에도 `FAILED`가 오므로, 점주가 다시 시도하려면 새 `requestId`로 요청한다.

`FAILED`의 `errorCode`로 오는 값은 `POSTER-032`, `POSTER-033`, `POSTER-034`, `POSTER-035`, `CAMPAIGN-006`이다. `POSTER-035`는 만든 이미지가 안전 검사에 계속 걸려 다시 만들어도 통과하지 못한 경우다. `CAMPAIGN-006`은 생성하는 동안 캠페인이 `DRAFT`가 아니게 된 경우다.

**클라이언트 규칙**

- `PENDING`이나 `RUNNING`이면 일정한 간격으로 다시 조회한다. 간격은 아직 정하지 않았다(설계서 "아직 정해지지 않은 것")
- 생성은 서버가 계속 처리하므로 화면을 떠나도 멈추지 않는다

**오류**

| 상태 | 코드 | 언제 |
|---|---|---|
| `403` | `CAMPAIGN-005` | 그 campaignId가 없거나 본인 소유가 아니다 |
| `404` | `POSTER-031` | 이 캠페인에 그 생성 요청이 없다 |

## 포스터 텍스트 수정

### `PATCH /v1/owner/campaigns/{campaignId}/poster`

점주가 저장된 포스터의 가게명 텍스트와 글자 크기, 할인 문구 뒤에 붙일 텍스트와 글자 크기를 고친다. 부분 수정이라 보내지 않은 필드는 바꾸지 않는다. 시간(`period`)과 이미지는 고칠 수 없다. 캠페인이 `DRAFT`일 때만 가능하다.

할인 문구는 쿠폰 조건으로 서버가 만든 기본 문구(`baseText`)를 그대로 두고 그 뒤에 공백 하나와 `suffix`를 붙인 결과다. `suffix`를 빈 문자열로 보내면 붙인 텍스트가 지워진다. 가게명 텍스트를 원래 가게 이름으로 되돌리는 전용 기능은 없다.

수정한 텍스트는 포스터를 활성화할 때 자동 검수가 본다. 금지 표현은 이 API에서 검사하지 않는다. 할인 추가 텍스트에 `%`나 `원`이 들어가면 기본 문구와 어긋난 금액을 홍보할 수 있어 프론트가 경고한다. 서버는 막지 않는다.

**요청**

```json
{
  "eventName": { "text": "점심 특가 분식", "fontSizePx": 32 },
  "discount": { "suffix": "(1인 1개)", "fontSizePx": 26 }
}
```

| 필드 | 타입 | 필수 | 설명 |
|---|---|---|---|
| `eventName` | object | 아니오 | 보내지 않으면 가게명을 바꾸지 않는다 |
| `eventName.text` | string | 아니오 | 가게명 텍스트다. 앞뒤 공백을 자른 뒤 1~30자다 |
| `eventName.fontSizePx` | integer | 아니오 | 가게명 글자 크기(px)다. 16~48이다 |
| `discount` | object | 아니오 | 보내지 않으면 할인 문구를 바꾸지 않는다 |
| `discount.suffix` | string | 아니오 | 기본 문구 뒤에 붙일 텍스트다. 앞뒤 공백을 자른 뒤 0~20자다. 빈 문자열이면 지운다 |
| `discount.fontSizePx` | integer | 아니오 | 할인 글자 크기(px)다. 14~40이다 |

글자 수는 유니코드 코드 포인트로 센다. 줄바꿈과 탭 같은 제어 문자, 보이지 않는 서식 문자(zero-width 등), 줄과 문단 구분 문자는 쓸 수 없다.

**응답** `200`

[점주용 포스터 조회](#점주용-포스터-조회) 응답과 같은 모양이다. `html`과 `slots`가 수정 결과를 반영한다.

**오류**

| 상태 | 코드 | 언제 |
|---|---|---|
| `403` | `CAMPAIGN-001` | 점주 상태가 ACTIVE가 아니다 |
| `403` | `CAMPAIGN-005` | 그 campaignId가 없거나 본인 소유가 아니다 |
| `404` | `POSTER-020` | 이 캠페인에 아직 저장된 포스터가 없다 |
| `409` | `CAMPAIGN-006` | 캠페인이 DRAFT 상태가 아니다 |
| `422` | `POSTER-001` | 저장된 포스터의 가게명이나 할인 슬롯이 없거나 자식 요소를 갖고 있어 고칠 수 없다 |
| `422` | `POSTER-026` | 텍스트 길이가 범위를 벗어났거나 줄바꿈, 제어 문자가 있다 |
| `422` | `POSTER-027` | 글자 크기가 범위를 벗어났다 |

## 점주용 포스터 조회

### `GET /v1/owner/campaigns/{campaignId}/poster`

점주가 본인 소유 캠페인에 저장된 포스터 HTML을 돌려준다. 조회 시점에 새로 만들지 않고 저장된 그대로 돌려준다.
캠페인 상태와 무관하게 조회할 수 있다.

**요청**

| 이름 | 위치 | 타입 | 필수 | 설명 |
|---|---|---|---|---|
| `campaignId` | 경로 | integer | 예 | 포스터를 조회할 캠페인 ID |

**응답** `200`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "posterId": 1,
    "campaignId": 10,
    "title": "분식집",
    "html": "<div>...</div>",
    "slots": {
      "eventName": { "text": "분식집", "fontSizePx": 32 },
      "discount": { "baseText": "참치 김밥 2000원 할인", "suffix": "", "fontSizePx": 26 },
      "period": { "text": "매일 11:30 ~ 15:00" }
    }
  }
}
```

| 필드 | 타입 | null | 설명 |
|---|---|---|---|
| `posterId` | integer | 아니오 | 포스터 ID다 |
| `campaignId` | integer | 아니오 | 이 포스터가 속한 캠페인 ID다 |
| `title` | string | 아니오 | 목록 검색과 정렬용 제목이다. 생성할 때의 가게명을 100자로 잘라 저장한 값이다 |
| `html` | string | 아니오 | 저장된 포스터 HTML이다 |
| `slots` | object | 아니오 | 슬롯별 현재 값이다. 편집 화면이 `html`을 파싱하지 않고 입력칸을 채우는 용도다 |
| `slots.eventName.text` | string | 아니오 | 화면에 나가는 가게명 텍스트다 |
| `slots.eventName.fontSizePx` | integer | 가능 | 가게명 글자 크기(px)다 |
| `slots.discount.baseText` | string | 아니오 | 쿠폰 조건으로 서버가 만든 할인 기본 문구다. 고칠 수 없다 |
| `slots.discount.suffix` | string | 아니오 | 기본 문구 뒤에 붙인 텍스트다. 없으면 빈 문자열이다 |
| `slots.discount.fontSizePx` | integer | 가능 | 할인 글자 크기(px)다 |
| `slots.period.text` | string | 아니오 | 시간 문구다. 고칠 수 없다 |

**오류**

| 상태 | 코드 | 언제 |
|---|---|---|
| `403` | `CAMPAIGN-005` | 그 campaignId가 없거나 본인 소유가 아니다 |
| `404` | `POSTER-020` | 이 캠페인에 아직 저장된 포스터가 없다 |

## 사용자용 포스터 조회

### `GET /v1/campaigns/{campaignId}/poster`

가게 상세 화면에 표시할 저장된 포스터 HTML을 돌려준다. 조회 시점에 새로 만들지 않고 저장된 그대로 돌려준다.
캠페인이 `ACTIVE`, `PAUSED`, `ENDED`일 때만 조회할 수 있다. `DRAFT`, `SCHEDULED`는 비공개다.
포스터를 조회할 수 있다는 것과 쿠폰을 발급받을 수 있다는 것은 다른 판단이다. 쿠폰 발급 가능 여부는 쿠폰 도메인이 따로 정한다.

**요청**

| 이름 | 위치 | 타입 | 필수 | 설명 |
|---|---|---|---|---|
| `campaignId` | 경로 | integer | 예 | 포스터를 조회할 캠페인 ID |

**응답** `200`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "campaignId": 1,
    "html": "<div>...</div>"
  }
}
```

| 필드 | 타입 | null | 설명 |
|---|---|---|---|
| `campaignId` | integer | 아니오 | 캠페인 ID |
| `html` | string | 아니오 | 저장된 포스터 HTML |

**캐시.** 성공 응답은 `Cache-Control: max-age=86400, private, immutable`이다. 공개된 캠페인의 포스터는 바뀌지 않아 같은 주소의 응답은 항상 같다. 브라우저는 하루 동안 다시 받지 않는다. 이 API는 MEMBER 인증을 요구하므로 공유 캐시에 남지 않도록 `private`이다. `404` 응답에는 이 헤더가 붙지 않는다.

**오류**

| 상태 | 코드 | 언제 |
|---|---|---|
| `404` | `POSTER-021` | 캠페인이 없거나, `DRAFT`나 `SCHEDULED`라 비공개거나, 포스터가 저장돼 있지 않다. 세 경우를 구분해 알려주지 않는다 |

## 오류 코드

요청 형식이 틀린 실패는 공통 코드(`COMMON-002`)로 온다. 공통 코드 목록은 `README.md` 에 있다.
여기에는 포스터만 아는 실패를 둔다. 템플릿을 없애며 지운 번호(`POSTER-002`~`POSTER-015`)는 다시 쓰지 않는다.

"상태" 칸이 `-`인 코드는 HTTP 오류로 오지 않는다. [포스터 생성 상태 조회](#포스터-생성-상태-조회) 응답의 `errorCode`로만 온다. 단, `POSTER-032`는 서버가 생성을 꺼 둔 동안 [포스터 생성 요청](#포스터-생성-요청)의 `201` 접수 응답에서도 온다.

| 코드 | 상태 | 메시지 |
|---|---|---|
| `POSTER-001` | `422` | 포스터에서 고칠 글자 칸을 찾을 수 없습니다. |
| `POSTER-016` | `422` | 이미지가 실제로 업로드되지 않았습니다. |
| `POSTER-017` | `422` | jpg, png 파일만 업로드할 수 있습니다. |
| `POSTER-018` | `422` | 파일 크기는 10MB를 넘을 수 없습니다. |
| `POSTER-019` | `422` | 이 캠페인의 업로드 요청으로 받은 객체 키가 아닙니다. |
| `POSTER-020` | `404` | 이 캠페인에 저장된 포스터가 없습니다. |
| `POSTER-021` | `404` | 포스터를 조회할 수 없습니다. |
| `POSTER-022` | `422` | 요청 문구가 너무 짧습니다. 원하는 분위기나 색을 조금 더 자세히 적어 주세요. |
| `POSTER-023` | `422` | 요청 문구에 사용할 수 없는 문자가 포함되어 있습니다. |
| `POSTER-024` | `422` | 요청 문구에 포스터 디자인과 관련 없는 지시가 포함되어 있습니다. 원하는 분위기나 색만 적어 주세요. |
| `POSTER-025` | `422` | 요청 문구에 개인정보로 보이는 내용이 포함되어 있습니다. 전화번호, 사업자번호 같은 정보는 빼고 다시 요청해 주세요. |
| `POSTER-026` | `422` | 포스터 텍스트는 가게명 1~30자, 할인 추가 텍스트 0~20자로 쓰고 줄바꿈과 제어 문자는 쓸 수 없습니다. |
| `POSTER-027` | `422` | 글자 크기가 허용 범위를 벗어났습니다. 가게명은 16~48px, 할인은 14~40px입니다. |
| `POSTER-028` | `409` | 이 캠페인의 포스터를 만들고 있습니다. 끝난 뒤 다시 요청해 주세요. |
| `POSTER-029` | `429` | 포스터 생성 요청 한도를 넘었습니다. 잠시 후 다시 시도해 주세요. |
| `POSTER-030` | `422` | 음식 사진은 1장에서 3장까지, 매장 사진은 1장에서 2장까지 선택해 주세요. |
| `POSTER-031` | `404` | 포스터 생성 요청을 찾을 수 없습니다. |
| `POSTER-032` | `-` | 포스터를 만들지 못했습니다. 잠시 후 다시 시도해 주세요. |
| `POSTER-033` | `-` | 올린 사진이나 문구로는 포스터를 만들 수 없습니다. 다른 사진이나 문구로 다시 시도해 주세요. |
| `POSTER-034` | `-` | 글자가 없는 디자인을 만들지 못했습니다. 다시 시도해 주세요. |
| `POSTER-035` | `-` | 만든 이미지를 사용할 수 없습니다. 다른 사진이나 문구로 다시 시도해 주세요. |
