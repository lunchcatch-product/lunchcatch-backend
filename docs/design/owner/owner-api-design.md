# 점주 API 설계

이메일 인증·회원가입·아이디 찾기·로그인·내 정보 조회·최초 튜토리얼 완료의 서버 내부 처리를 설명한다. 프론트 계약은 [owner-api-spec.md](../../api-spec/owner-api-spec.md), 공통 토큰 정책과 점주 재발급·로그아웃 설계는 [auth-api-design.md](../auth/auth-api-design.md#점주)를 따른다. 가게 최종 등록과 ACTIVE 전환은 [가게 API 설계](../store/store-api-design.md#가게-최종-등록-502)를 따른다.

## 이메일 인증

이메일 형식만 확인하면 남의 이메일이나 없는 이메일로도 가입된다. 그러면 비밀번호 재설정처럼 메일을 보내는 기능이 그 이메일을 믿을 수 없다. 가입 전에 메일을 받아 볼 수 있는지 확인한다.

보낼 때는 다음 순서로 처리한다.

1. 이미 가입한 이메일이면 `OWNER-001`로 거절한다. 회원가입도 같은 사실을 알려 주므로 숨기지 않는다.
2. IP마다, 그다음 이메일마다 보낸 횟수를 센다. IP 제한은 이메일을 바꿔 가며 요청해 메일 계정의 하루 발송 한도를 다 쓰는 일을 막는다. IP를 먼저 세어 막힌 IP가 남의 이메일 횟수를 쓰지 못하게 한다. 메일을 보내기 전에 세므로 발송이 실패해도 이메일 횟수에 들어간다. 제한에 걸려 거절한 요청은 그 횟수에 남기지 않는다. IP 횟수는 메일 서버가 접수하지 않았으면 돌려준다. 돌려주지 않으면 메일 장애가 끝난 뒤에도 같은 IP의 점주가 하루 동안 막힌다.
3. `SecureRandom`으로 `000000`부터 `999999`까지에서 코드 하나를 뽑아 SMTP로 메일을 보낸다. 실패하면 `OWNER-008`로 답한다.
4. 코드를 5분 동안 저장한다. 이전 코드는 덮어쓴다. 보낸 뒤에 저장하므로 발송이 실패해도 이전 코드를 계속 쓸 수 있다.

Redis에는 이메일마다 코드의 해시, 틀린 횟수, 확인했는지를 둔다. 키에는 소문자로 바꾼 이메일의 해시를 써서 대소문자만 바꿔 발송 횟수를 피하지 못하게 한다. 6자리는 경우의 수가 백만 개라 그냥 해시하면 모두 계산해 되돌릴 수 있다. 서버만 아는 키로 HMAC을 계산해 저장한다.

확인과 회원가입은 같은 Lua 스크립트로 코드를 비교한다. 비교와 횟수 증가를 한 번에 처리해 동시에 보낸 요청으로 5번을 넘기지 못하게 한다. 처음 맞았을 때만 수명을 30분으로 늘린다. 반복해서 확인해도 늘어나지 않는다.

코드 하나를 찍어서 맞힐 확률은 20만분의 1이다. 한 시간에 코드 5개를 받아 모두 시도해도 4만분의 1이다.

확인한 사실만 서버에 남기고 회원가입에서 코드를 받지 않으면 그사이 다른 사람이 그 이메일로 먼저 가입할 수 있다. 그래서 회원가입도 코드를 받는다. 맞는 코드를 아는 것이 이메일을 받았다는 증거라 확인 API를 거치지 않은 맞는 코드도 받는다.

이메일은 ASCII 문자로 된 것만 받는다. 메일 라이브러리가 그 밖의 글자를 다른 글자로 바꿔 보내 `šam@`의 코드가 `aam@`으로 간다. DB는 `š`와 `s`를 같은 글자로 비교하므로, 받으면 남의 이메일로 먼저 가입할 수 있다.

이메일과 코드는 로그에 남기지 않는다.

## 회원가입

「기능 명세서」 FR-028과 기존 `OwnerSignupController`·`OwnerSignupService`를 기준으로 한다.

1. 요청 DTO에서 이메일·비밀번호·인증코드의 필수값·형식·길이를 검증한다.
2. [이메일 인증](#이메일-인증)의 코드를 다시 확인한다. BCrypt 해싱보다 먼저 확인해 틀린 코드에 연산을 쓰지 않는다.
3. 이메일 중복을 확인하고, BCrypt 해싱은 DB 저장 트랜잭션 밖에서 수행한다.
4. `Owner.create`로 OWNER·ONBOARDING 계정을 생성한다. `tutorialViewed`는 false이며 RT 정보는 비어 있고 발급 순번은 0이다.
5. `TransactionTemplate` 안에서 저장하고 커밋한 뒤 인증코드를 지우고 가입 정보를 반환한다. 토큰은 발급하지 않는다.

사전 중복 검사를 동시에 통과해도 DB의 `uk_owner_email` UNIQUE 제약으로 중복을 막는다. 해당 제약 위반만 OWNER-001로 바꾸고, 다른 DB 실패는 공통 예외 처리에 맡긴다. 이메일을 임의로 소문자화하거나 비밀번호를 정리하지 않으며 중복 판정은 DB 제약을 따른다.

## 아이디 찾기

로그인 아이디가 이메일이라 이메일을 잊은 점주에게 메일로 알려 줄 수 없다. 이미 받은 사업자등록번호와 대표자명으로 찾는다.

1. 요청 DTO에서 두 값의 필수값·형식·길이를 검증한다.
2. `OwnerFindEmailLimiter`가 사업자등록번호마다 조회 횟수를 센다. 찾기 전에 세므로 가입하지 않은 번호도 똑같이 막힌다.
3. store의 `StoreQueryService.findOwnerIdsByBusinessInfo`로 두 값이 모두 맞는 점주 ID를 찾는다.
4. 점주를 읽어 이메일을 `PiiMasker.maskEmail`로 가리고 `Owner.canLogin`과 함께 반환한다. 없으면 `OWNER-003`이다.

두 값은 영수증 등으로 남도 알 수 있으므로 이메일 전체를 주지 않는다. 정지와 탈퇴도 구분하지 않고 로그인할 수 있는지만 준다. 두 값을 이미 아는 사람이 가린 이메일과 `canLogin`을 보는 것은 막지 못한다.

IP 제한은 `AuthRateLimitFilter`가 로그인과 같은 카운터로 센다. 이 제한만으로는 IP를 바꿔 가며 한 번호에 이름을 넣어 보는 시도를 막지 못해 번호마다 따로 센다. 로그인 제한의 스크립트를 함께 써서 첫 조회부터 15분 안에 5번 조회하면 5번째부터 15분 동안 막는다. 번호는 해시로 바꿔 Redis에 원문이 남지 않는다. Redis 장애로 세지 못하면 로그인과 같이 통과시킨다.

## 로그인

「기능 명세서」 FR-029와 기존 `OwnerLoginController`·`OwnerLoginService`를 기준으로 한다.

1. 요청을 검증하고 이메일로 계정을 조회한다. 계정이 없어도 비밀번호를 검증용 BCrypt 해시와 비교한다. BCrypt 연산은 저장 트랜잭션 밖에서 수행한다.
2. 계정 없음·비밀번호 불일치·SUSPENDED·WITHDRAWN은 모두 AUTH-001로 처리한다.
3. 독립된 트랜잭션에서 `findByIdForLogin`으로 점주 행을 잠근다. 상태와 비밀번호 해시를 다시 확인한다.
4. `OwnerSessionService.issue`로 별도 세션을 저장하고 최근 로그인 시각을 갱신한다. 기존 기기의 세션은 유지한다.
5. DB 커밋 후 공통 `AuthCookieFactory`로 토큰 쿠키를 만들고 응답한다. ACTIVE인 경우에만 `tutorialViewed`를 포함한다.

기기별 세션의 저장 구조·갱신·폐기와 기존 토큰의 호환은 [점주 세션 설계](owner-sessions.md)를 따른다.
저장·커밋과 Redis 게시 전 DB 확인 실패는 `AUTH-002`다. DB 저장 후 Redis 게시만 실패하면 DB 백업으로 로그인을 유지한다. 최초 계정 조회 실패는 기존 공통 서버 오류를 따른다.

점주 상태는 JWT나 공통 인증 객체에 넣지 않는다. 로그인은 DB로 허용 여부를 판단하며, 일반 상태 조회·캐시 무효화 조건은 [점주 상태 조회 설계](owner-status-cache.md)를 따른다. 비밀번호·토큰 원문·해시는 응답이나 로그에 노출하지 않는다.

## 최초 튜토리얼 완료

계약은 [owner-api-spec.md](../../api-spec/owner-api-spec.md)를 따른다. 근거는 「기능 명세서」 FR-029의 튜토리얼 확인 상태와 첨부 owner.md의 완료 API다. 최신 브랜치의 아키텍처·공통 응답 규칙을 우선한다.

1. 공통 인증을 통해 OWNER 주체를 확인한다.
2. `OwnerTutorialService`의 트랜잭션에서 기존 `OwnerRepository.findByIdForLogin`으로 점주 행을 잠근다.
3. 캐시 대신 DB의 현재 상태가 `ACTIVE`인지 확인하고 `tutorialViewed`를 `true`로 저장한다.
4. 커밋 후 성공 응답을 반환한다. 저장·커밋 실패 시 롤백하고 기존 공통 예외 처리로 오류를 반환한다.

상태를 확인한 뒤 튜토리얼 완료를 저장할 때까지 점주 행 잠금을 유지한다. 먼저 커밋된 상태 변경은 조회에 반영하며, 잠금을 해제한 뒤에는 다른 요청이 상태를 바꿀 수 있다. 완료 요청이 반복되거나 동시에 도착해도 `tutorialViewed`는 `true`로 유지된다.

로그인·재발급·로그아웃도 같은 점주 행 잠금을 사용하므로 해당 작업과 DB 변경을 직렬화한다. 튜토리얼 완료는 토큰 정보·발급 순번·계정 상태·Redis 상태 캐시를 수정하지 않는다. 기존 `tutorial_viewed` 컬럼을 사용하므로 마이그레이션은 추가하지 않는다.

`OwnerSecurityConfig`에서 회원가입·로그인·재발급의 공개 경로, 내 정보 조회·로그아웃·튜토리얼 완료의 OWNER 규칙을 함께 유지한다. 공용 auth 수정은 필요하지 않다.

가게 최종 등록과 `ACTIVE` 전환은 가게 등록 흐름에서 처리한다. 튜토리얼 완료 API는 DB에 저장된 현재 점주 상태를 기준으로 허용 여부를 판단한다.

## 내 정보 조회

계약은 [owner-api-spec.md](../../api-spec/owner-api-spec.md)의 내 정보 조회 절을 따른다. 관련 이슈는 #151이다.

1. 공용 JWT 필터가 쿠키를 검증한다. 컨트롤러는 인증된 `CustomUserDetails`의 ID만 서비스에 전달한다.
2. 서비스는 읽기 전용 트랜잭션에서 점주를 한 번 조회한다. 상태 캐시나 토큰 클레임 대신 같은 DB 행의 이메일, 상태와 튜토리얼 확인 여부를 사용한다.
3. `ONBOARDING` 점주는 `store.contract.StoreRegistrationQuery`로 가게 등록 재개 단계를 조회해 `registrationStep`으로 반환한다. 그 외 상태에서는 `null`을 반환한다.

진행 상태가 없을 때의 기본 단계와 조회 계약은 [가게 등록 진행 상태 설계](../store/store-registration-progress.md#공개-조회-계약)를 따른다.
계정이 없으면 `LOGIN_REQUIRED`로 처리한다. 저장소 장애는 공통 예외 처리로 전파하며 정상 응답으로 대체하지 않는다.

현재 상태를 확인하는 API이므로 ONBOARDING을 차단하지 않고 별도의 상태별 업무 인가를 추가하지 않는다.
토큰 무효화는 공용 인증 필터의 검증을 따르며 인증 로직을 복제하지 않는다.
OwnerSecurityConfig의 회원가입·로그인·재발급·로그아웃·튜토리얼 완료 규칙과 조회 규칙을 함께 유지한다.

## 가게 기본 정보 저장의 점주 확인

OwnerStoreInfoController와 HTTP 요청·응답 DTO는 owner에 두고 OwnerStoreInfoService가 호출 순서를 담당한다.
가게 기본 정보의 업무 검증과 저장은 store가 담당하며 API 경로와 공개 요청·응답 형식은 유지한다.
OwnerStoreInfoService는 쓰기 트랜잭션 안에서 requireOnboarding으로 점주 행을 잠그고 현재 상태를 확인한다.
requireOnboarding은 owner 서비스의 내부 메서드이며 다른 도메인에 공개하지 않는다.
기존 findByIdForLogin의 비관적 쓰기 잠금을 사용한다.
점주 부재는 AUTH-005, ONBOARDING 이외의 상태는 기존 OWNER-002로 거부하고 DB 장애는 전파한다.
확인을 마치면 store.contract.StoreInfoSaver에 StoreInfoSaveCommand를 전달한다.
StoreInfoSaveResult는 owner의 StoreInfoResponse로 변환하며 HTTP DTO를 도메인 간 계약으로 사용하지 않는다.
토큰·계정 상태·튜토리얼·상태 캐시는 변경하지 않는다.
저장 계약과 트랜잭션의 단일 기준은 [가게 API 설계](../store/store-api-design.md#접근-확인과-트랜잭션)를 따른다.

## 입점 등록 진행 상태 조회의 점주 확인

OwnerStoreOnboardingController와 OwnerStoreOnboardingService가 기존 진행 상태 GET의 진입점을 담당한다.
읽기 전용 트랜잭션에서 OwnerRepository.findStatusById로 DB 현재 상태를 확인한다.
ONBOARDING·ACTIVE만 허용하며 계정 부재는 AUTH-005, 정지·탈퇴는 OWNER-002로 거부한다.
DB 장애는 그대로 전파하고 상태 캐시나 토큰 상태값으로 대체하지 않는다.
가게 판정은 store.contract.StoreOnboardingQuery에 위임하고 결과를 OwnerStoreOnboardingResponse로 변환한다.
owner → store 방향을 유지하며 store에서 owner 상태를 역으로 조회하지 않는다.
HTTP 계약은 [가게 API 명세](../../api-spec/store-api-spec.md#get-v1owneronboarding)가 소유한다.
