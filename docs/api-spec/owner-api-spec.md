# 점주 API 명세

점주 이메일 인증·회원가입·아이디 찾기·로그인·내 정보 조회·최초 튜토리얼 완료의 요청과 응답을 정의한다. 공통 규약은 [api-spec.md](api-spec.md)를 따른다. 공통 토큰 정책·재발급·로그아웃은 [auth-api-spec.md](auth-api-spec.md), 서버 내부 처리는 [owner-api-design.md](../design/owner/owner-api-design.md)를 참고한다.

## API 목록

| 메서드 | 경로 | 기능 | 인증·상태 조건 |
|---|---|---|---|
| POST | `/v1/owners:sendEmailCode` | 가입용 인증코드 보내기 | 인증 없이 호출 |
| POST | `/v1/owners:verifyEmailCode` | 가입용 인증코드 확인 | 인증 없이 호출 |
| POST | `/v1/owners` | 회원가입 | 인증 없이 호출, 이메일로 받은 인증코드 필요 |
| POST | `/v1/owners:findEmail` | 아이디 찾기 | 인증 없이 호출 |
| POST | `/v1/owner/auth/tokens` | 로그인 | 인증 없이 호출, ONBOARDING·ACTIVE 계정만 성공 |
| GET | `/v1/owner/me` | 내 정보 조회 | OWNER 인증, ONBOARDING 조회 가능 |
| PATCH | `/v1/owner/me/tutorial` | 최초 튜토리얼 완료 | OWNER 인증, ACTIVE 상태 |

## 이메일 인증

가입할 이메일을 실제로 받아 볼 수 있는지 인증코드로 확인한다. 화면은 다음 순서로 호출한다.

1. 이메일을 입력하고 `POST /v1/owners:sendEmailCode`로 인증코드를 받는다.
2. 받은 코드를 입력하고 `POST /v1/owners:verifyEmailCode`로 확인한다.
3. 비밀번호를 입력하고 확인한 코드를 [회원가입](#회원가입) 요청에 함께 보낸다. 서버가 코드를 다시 확인한다.

| 규칙 | 값 |
|---|---|
| 인증코드 | 숫자 6자리. `0`으로 시작할 수 있어 문자열로 다룬다 |
| 유효 시간 | 보낸 때부터 5분. 처음 확인하면 그때부터 30분 |
| 틀릴 수 있는 횟수 | 코드 하나에 5번. 확인과 회원가입에서 틀린 횟수를 합친다 |
| 보낼 수 있는 횟수 | 이메일마다 1시간에 5번, IP마다 하루에 10번. 창은 첫 요청부터 잰다. 보내지 못한 요청은 이메일 횟수에만 센다 |

코드를 다시 받으면 이전 코드와 확인 결과는 무효다. 다시 요청한 것이 `429`로 거절되면 이전 코드를 그대로 쓴다. `503`이면 이전 코드가 남아 있는지 보장하지 않으므로 화면은 코드를 다시 받으라고 안내한다. 확인한 뒤 이메일을 바꾸면 처음부터 다시 인증한다. 화면은 확인에 성공하기 전이나 이메일을 바꾼 뒤에는 가입 버튼을 누를 수 없게 한다. 30분 안에 계정만 만들면 되고 약관 동의와 가게 등록은 이 시간에 들지 않는다.

### 인증코드 보내기

`POST /v1/owners:sendEmailCode`

```json
{
  "email": "owner@example.com"
}
```

| 필드 | 타입 | 필수 | null 허용 | 조건 |
|---|---|---|---|---|
| email | string | 예 | 아니요 | 공백만 입력 불가, ASCII 문자로 된 이메일 형식, 최대 255자 |

성공 응답 `200`은 메일 서버가 메일을 받았다는 뜻이며 받은편지함에 도착한 것까지 보장하지 않는다.

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "expiresInSeconds": 300
  }
}
```

| 필드 | 타입 | 필수 | null 허용 | 설명 |
|---|---|---|---|---|
| expiresInSeconds | number | 예 | 아니요 | 코드를 확인할 수 있는 남은 초 |

| HTTP | 코드 | 조건 | 화면 안내 |
|---|---|---|---|
| 400 | COMMON-002 | 필수값 누락·이메일 형식 등 입력 검증 실패 | 이메일 형식을 확인해 주세요. |
| 400 | COMMON-003 | 요청 본문 누락 또는 읽을 수 없는 JSON | 공통 안내 |
| 409 | OWNER-001 | 이미 가입한 이메일. 메일을 보내지 않는다 | 이미 사용 중인 이메일입니다. |
| 429 | OWNER-007 | 같은 이메일로 1시간에 5번 또는 같은 IP에서 하루에 10번을 넘게 요청함. `Retry-After`는 다시 요청할 수 있을 때까지 남은 초 | 인증코드를 너무 많이 요청했습니다. 잠시 후 다시 시도해 주세요. |
| 429 | 없음 | [IP별 인증 요청 제한](auth-api-spec.md#로그인재발급-요청-제한) 초과. 본문 없이 `Retry-After` 제공 | 요청이 많습니다. 잠시 후 다시 시도해 주세요. |
| 500 | COMMON-001 | DB 처리 실패 등 처리하지 못한 서버 오류 | 공통 안내 |
| 503 | OWNER-008 | 메일을 보내지 못했거나 인증코드를 저장하지 못함 | 인증코드를 보내지 못했습니다. 잠시 후 다시 시도해 주세요. |

`503`을 받아도 메일이 늦게 도착할 수 있다. 그 코드는 쓸 수 없으므로 새로 요청한다.

### 인증코드 확인

`POST /v1/owners:verifyEmailCode`

```json
{
  "email": "owner@example.com",
  "emailCode": "012345"
}
```

| 필드 | 타입 | 필수 | null 허용 | 조건 |
|---|---|---|---|---|
| email | string | 예 | 아니요 | 인증코드를 받은 이메일 |
| emailCode | string | 예 | 아니요 | 숫자 6자리 |

성공 응답 `200`의 `expiresInSeconds`는 회원가입을 마칠 수 있는 남은 초다. 이미 확인한 코드를 다시 확인해도 성공하지만 시간은 늘어나지 않는다.

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "expiresInSeconds": 1800
  }
}
```

| HTTP | 코드 | 조건 | 화면 안내 |
|---|---|---|---|
| 400 | COMMON-002 | 필수값 누락·이메일 형식·코드 형식 등 입력 검증 실패. 틀린 횟수에 넣지 않는다 | 인증코드 6자리를 입력해 주세요. |
| 400 | COMMON-003 | 요청 본문 누락 또는 읽을 수 없는 JSON | 공통 안내 |
| 400 | OWNER-005 | 코드가 틀림. 다시 입력할 수 있다 | 인증코드가 맞지 않습니다. |
| 400 | OWNER-006 | 코드가 만료됐거나, 5번 틀렸거나, 보낸 적이 없음. 새로 받아야 한다 | 인증코드를 다시 받아 주세요. |
| 429 | 없음 | [IP별 인증 요청 제한](auth-api-spec.md#로그인재발급-요청-제한) 초과. 본문 없이 `Retry-After` 제공 | 요청이 많습니다. 잠시 후 다시 시도해 주세요. |
| 503 | OWNER-008 | 저장한 인증코드를 읽지 못함. 코드가 틀렸다는 뜻이 아니다 | 일시적으로 확인할 수 없습니다. 잠시 후 다시 시도해 주세요. |

다섯 번째로 틀린 요청부터 `OWNER-006`을 받는다.

## 회원가입

`POST /v1/owners`

인증 없이 이메일·비밀번호와 [이메일 인증](#이메일-인증)에서 확인한 코드로 점주 계정을 생성한다. 가입만으로 로그인되지는 않으며, 토큰 쿠키를 발급하지 않는다.

### 요청

```json
{
  "email": "owner@example.com",
  "password": "password12",
  "emailCode": "012345"
}
```

| 필드 | 타입 | 필수 | null 허용 | 조건 |
|---|---|---|---|---|
| email | string | 예 | 아니요 | 공백만 입력 불가, ASCII 문자로 된 이메일 형식, 최대 255자 |
| password | string | 예 | 아니요 | 공백만 입력 불가, 10~20자 |
| emailCode | string | 예 | 아니요 | 이 이메일로 받은 숫자 6자리 |

계정을 만든 코드는 다시 쓸 수 없다. 비밀번호 확인 값은 받지 않으며 프론트에서 일치 여부를 확인한다.

### 성공 응답 `201`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "email": "owner@example.com",
    "role": "OWNER",
    "status": "ONBOARDING"
  }
}
```

| 필드 | 타입 | 필수 | null 허용 | 설명 |
|---|---|---|---|---|
| email | string | 예 | 아니요 | 가입한 이메일 |
| role | string | 예 | 아니요 | 항상 OWNER |
| status | string | 예 | 아니요 | 가입 직후 ONBOARDING |

### 오류

| HTTP | 코드 | 조건 |
|---|---|---|
| 400 | COMMON-002 | 필수값 누락·이메일 형식·비밀번호 길이·코드 형식 등 입력 검증 실패 |
| 400 | COMMON-003 | 요청 본문 누락 또는 읽을 수 없는 JSON |
| 400 | OWNER-005 | 인증코드가 틀림 |
| 400 | OWNER-006 | 인증코드가 만료됐거나, 5번 틀렸거나, 보낸 적이 없음. 이메일 인증부터 다시 한다 |
| 409 | OWNER-001 | 이미 가입한 이메일 |
| 500 | COMMON-001 | DB 처리 실패 등 처리하지 못한 서버 오류 |
| 503 | OWNER-008 | 저장한 인증코드를 읽지 못함 |

## 아이디 찾기

`POST /v1/owners:findEmail`

인증 없이 사업자등록번호와 대표자명으로 가입한 이메일을 찾는다. 로그인 아이디가 이메일이다. 두 값이 URL에 남지 않도록 조회지만 `POST`로 받는다.

### 요청

```json
{
  "businessRegistrationNumber": "1234567890",
  "representativeName": "홍길동"
}
```

| 필드 | 타입 | 필수 | null 허용 | 조건 |
|---|---|---|---|---|
| businessRegistrationNumber | string | 예 | 아니요 | 기호를 뺀 숫자 10자리 |
| representativeName | string | 예 | 아니요 | 공백만 입력 불가, 최대 100자. 앞뒤 공백은 무시한다 |

### 성공 응답 `200`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "accounts": [
      { "email": "ho***@example.com", "canLogin": true }
    ]
  }
}
```

| 필드 | 타입 | 필수 | null 허용 | 설명 |
|---|---|---|---|---|
| accounts | array | 예 | 아니요 | 두 값이 모두 맞는 계정. 항상 1개 이상이고 순서는 보장하지 않는다 |
| accounts[].email | string | 예 | 아니요 | 가린 이메일. `@` 앞 두 글자까지와 도메인을 보여 준다 |
| accounts[].canLogin | boolean | 예 | 아니요 | 정지되었거나 탈퇴한 계정이면 `false` |

같은 사업자등록번호로 여러 계정이 가입할 수 있어 배열로 준다. `*`는 최소 3개라 `@` 앞이 4자 이하인 이메일은 실제보다 길게 보인다.

프론트는 결과를 다음 문구로 안내한다.

| 결과 | 안내 |
|---|---|
| `canLogin`이 `true` | 가입한 이메일은 `ho***@example.com`입니다. `*` 개수는 실제 글자 수와 다를 수 있습니다. |
| `canLogin`이 `false` | 정지되었거나 탈퇴한 계정입니다. lunchcatch@gmail.com 으로 문의해 주세요. |
| `OWNER-003` | 입력한 정보와 일치하는 계정이 없습니다. |

가게 정보를 등록하기 전인 점주는 사업자등록번호가 없어 `OWNER-003`을 받는다.

### 오류

| HTTP | 코드 | 조건 |
|---|---|---|
| 400 | COMMON-002 | 필수값 누락·사업자등록번호 형식·대표자명 길이 등 입력 검증 실패 |
| 400 | COMMON-003 | 요청 본문 누락 또는 읽을 수 없는 JSON |
| 404 | OWNER-003 | 두 값이 모두 맞는 계정이 없음. 어느 값이 틀렸는지는 알려 주지 않는다 |
| 429 | OWNER-004 | 같은 사업자등록번호로 15분 안에 5번 조회한 뒤 다시 조회함. 5번째 조회부터 15분 동안 막힌다. `Retry-After`는 다시 조회할 수 있을 때까지 남은 초 |
| 429 | 없음 | [IP별 인증 요청 제한](auth-api-spec.md#로그인재발급-요청-제한) 초과. 본문 없이 `Retry-After` 제공 |
| 500 | COMMON-001 | DB 처리 실패 등 처리하지 못한 서버 오류 |

## 로그인

`POST /v1/owner/auth/tokens`

인증 없이 호출하며, ONBOARDING·ACTIVE 계정만 로그인할 수 있다.

### 요청

```json
{
  "email": "owner@example.com",
  "password": "password12"
}
```

필드 타입과 필수 여부·길이·형식은 위 회원가입 요청과 같다. 자동 로그인 선택 필드는 받지 않는다.

### 성공 응답 `200`

아래는 ACTIVE 점주의 예다.

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "email": "owner@example.com",
    "role": "OWNER",
    "status": "ACTIVE",
    "tutorialViewed": false
  }
}
```

| 필드 | 타입 | 필수 | null 허용 | 설명 |
|---|---|---|---|---|
| email | string | 예 | 아니요 | 점주 이메일 |
| role | string | 예 | 아니요 | 항상 OWNER |
| status | string | 예 | 아니요 | ONBOARDING 또는 ACTIVE |
| tutorialViewed | boolean | ACTIVE일 때만 | 아니요 | ONBOARDING 응답에서는 필드 자체를 생략 |

로그인마다 별도 세션을 발급하므로 같은 계정으로 여러 기기에서 동시에 사용할 수 있다. 기존 기기의 로그인은 유지한다. 같은 브라우저의 탭은 인증 쿠키를 공유하며, 새 탭은 `GET /v1/owner/me`로 로그인 상태를 복원한다.

프론트는 로그인 응답에 따라 다음 화면을 표시한다.

| 응답 조건 | 프론트 처리 |
|---|---|
| `status: ONBOARDING` | 입점 등록 화면으로 이동한다 |
| `status: ACTIVE`, `tutorialViewed: false` | 최초 튜토리얼을 표시하고 완료 시 아래 PATCH API를 호출한다 |
| `status: ACTIVE`, `tutorialViewed: true` | 최초 튜토리얼을 다시 표시하지 않는다 |

Access Token과 Refresh Token은 HttpOnly 쿠키로만 전달하며 응답 본문에 포함하지 않는다. 프론트는 토큰을 직접 읽거나 Authorization 헤더에 넣지 않는다. 쿠키의 Path, 보관 시간, Secure와 SameSite 설정은 [공통 인증 명세](auth-api-spec.md)를 따른다.

`status`는 로그인 시점의 값이며 이후 요청의 접근 권한을 보장하지 않는다. 가게 최종 등록 후 상태 반영만을 위한 토큰 재발급은 필요하지 않다.

### 오류

| HTTP | 코드 | 조건 |
|---|---|---|
| 400 | COMMON-002 | 입력 검증 실패 |
| 400 | COMMON-003 | 요청 본문 누락 또는 읽을 수 없는 JSON |
| 401 | AUTH-001 | 계정 없음·비밀번호 불일치·정지·탈퇴 등 로그인 실패 |
| 429 | AUTH-008 | 비밀번호를 15분에 5번 틀려 계정이 잠김. [인증 명세](auth-api-spec.md#계정별-로그인-시도-제한)를 따른다 |
| 503 | AUTH-002 | 세션 저장·커밋 또는 Redis 게시 전 확인의 DB 처리 실패 |
| 500 | COMMON-001 | 최초 계정 조회 실패 등 위 오류로 처리되지 않은 서버 오류 |

인증 실패의 세부 사유는 구분해 반환하지 않는다. 503 응답의 재시도 안내는 공통 규약을 따른다.

## 최초 튜토리얼 완료

`PATCH /v1/owner/me/tutorial`

- 유효한 OWNER Access Token 쿠키가 필요하며 DB의 현재 상태가 `ACTIVE`인 점주만 사용할 수 있다.
- 요청 본문은 없다. 로그인 응답의 `tutorialViewed`가 `false`이면 프론트에서 튜토리얼을 보여 주고, 완료한 시점에 호출한다.
- 이미 완료한 경우에도 `200`을 반환한다. 완료 후 로그인 응답에는 `tutorialViewed: true`가 반환된다.
- 점주 상태를 `ACTIVE`로 바꾸거나 토큰을 발급·갱신하지 않는다.

### 성공 응답 `200`

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": {
    "tutorialViewed": true
  }
}
```

| 필드 | 타입 | 필수 | null 허용 | 설명 |
|---|---|---|---|---|
| `tutorialViewed` | boolean | 예 | 아니요 | 완료 여부이며 성공 시 항상 `true` |

### 오류

| HTTP | 코드 | 조건 |
|---|---|---|
| `401` | `AUTH-005` | 토큰이 없거나 유효하지 않음, 해당 점주 계정이 없음 |
| `403` | `AUTH-006` | 인증된 역할이 OWNER가 아님 |
| `403` | `OWNER-002` | DB 현재 상태가 ACTIVE가 아님 |
| `500` | `COMMON-001` | DB 저장·커밋 실패 등 처리하지 못한 서버 오류 |

오류는 공통 응답 봉투를 따른다. `OWNER-002`의 메시지는 `현재 점주 상태에서는 요청한 기능을 사용할 수 없습니다.`이다. 저장에 실패하면 성공으로 응답하지 않으며, 클라이언트가 재시도해도 완료 상태는 중복되지 않는다.

## 내 정보 조회

`GET /v1/owner/me`

새로고침이나 재접속 시 로그인한 점주의 이메일, 상태, 튜토리얼 확인 여부와 가게 등록 재개 단계를 조회한다.
요청 본문은 없으며 `ownerAccessToken` 쿠키로 인증한다. OWNER 역할만 접근할 수 있고 ONBOARDING 점주도 조회할 수 있다.

성공 시 `200`과 공통 응답 봉투를 반환한다.

```json
{
  "code": "SUCCESS",
  "message": "요청이 성공적으로 처리되었습니다.",
  "data": { "email": "owner@example.com", "status": "ONBOARDING", "tutorialViewed": false, "registrationStep": "TERMS" }
}
```

| 필드 | 타입 | 필수 | null 가능 | 설명 |
|---|---|---|---|---|
| email | string | 예 | 아니오 | 로그인한 점주의 이메일 |
| status | string | 예 | 아니오 | DB의 현재 점주 상태: ONBOARDING, ACTIVE, SUSPENDED, WITHDRAWN |
| tutorialViewed | boolean | 예 | 아니오 | DB에 저장된 튜토리얼 확인 여부 |
| registrationStep | string | 예 | 예 | ONBOARDING 점주의 현재 가게 등록 재개 단계. 그 외 상태는 null |

| HTTP | 코드 | 조건 |
|---|---|---|
| 401 | AUTH-005 | 인증 쿠키 누락, 유효하지 않거나 만료·무효화된 Access Token, 점주 계정 없음 |
| 403 | AUTH-006 | 점주가 아닌 역할 |

`registrationStep`은 `TERMS`, `STORE_INFO`, `LOCATION`, `HOURS`, `IMAGES`, `MENU` 중 하나다. `ONBOARDING` 점주의 진행 상태가 아직 없으면 `TERMS`를 반환한다. 단계의 입력값이나 이전 단계 전체 데이터는 포함하지 않는다.

조회는 점주 상태나 튜토리얼 확인 여부를 변경하지 않는다. 토큰 재발급과 쿠키 갱신도 수행하지 않는다.
Access Token 만료 시 프론트는 기존 재발급 API를 사용한 뒤 조회를 다시 요청한다.
