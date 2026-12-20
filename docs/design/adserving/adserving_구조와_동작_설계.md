# adserving 구조와 동작 설계

<!-- toc -->
- [1. 범위](#1-범위)
- [2. 애그리거트와 패키지](#2-애그리거트와-패키지)
  - [규칙을 두는 곳](#규칙을-두는-곳)
- [3. 저장](#3-저장)
  - [MySQL 인덱스](#mysql-인덱스)
  - [Valkey 데이터](#valkey-데이터)
  - [집계 조회의 귀속](#집계-조회의-귀속)
- [4. 계산 로직](#4-계산-로직)
  - [예산 소진 진행률](#예산-소진-진행률)
  - [가게별 대상 인원](#가게별-대상-인원)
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
  - [조정 값](#조정-값)
- [12. 테스트와 미정 사항](#12-테스트와-미정-사항)
<!-- /toc -->

이 문서는 광고 서빙 도메인의 구조와 동작을 설명한다. 엔드포인트별 처리와 성능 목표는
[`feed-api-design.md`](./feed-api-design.md) 가 갖는다.

## 1. 범위

| 맡는 것 | 근거 |
|---|---|
| 당일 광고 후보에서 사용자에게 카드 10장을 고른다 | FR-064, FR-093 |
| 배분 3장과 관련성 7장으로 배치하고 예산을 넘긴 캠페인을 뺀다 | FR-093, FR-094, FR-096 |
| 같은 캠페인을 하루 2회, 한 세션 1회까지만 내려준다 | 비즈니스 규칙(`feed-api-design.md` 4단계) |
| 사용자마다 최근 60초 동안 피드 요청을 6회까지만 받는다 | FR-064, 명세의 요청 제한 |
| 카드를 찜하거나 패스할 수 있다. 찜한 카드는 찜 목록에 넣는다 | FR-065, FR-071 |
| 내 피드 필터(업종, 정렬)를 돌려주고 통째로 바꾼다 | FR-067 |
| 내 찜 목록을 당일 광고 후보의 표시 값과 함께 돌려준다 | FR-071 |
| 가게 상세에서 당일 광고 후보인 캠페인을 찜한다 | FR-071 |
| 그날 피드에서 뺄 캠페인을 기억한다. 피드에서 찜하거나 패스한 캠페인과 가게 상세에서 찜한 캠페인이 대상이다 | FR-099 (9), BR-040 |
| 카드마다 serve 기록을 남겨 노출 검증에 쓰게 한다 | FR-097 |
| 서빙 로그와 그날 첫 접속 위치를 응답 뒤에 쓴다 | FR-027, FR-042, FR-064 |
| 카드가 보였다는 요청을 받으면 유효 여부를 판정한다. 유효 노출은 정산에 넘겨 차감한다 | FR-066, FR-097, FR-100 |
| 쿠폰에 회원의 찜 여부와 찜한 캠페인을 알려준다 | FR-080 |
| 쿠폰의 선착순 소진 통보를 받아 당일 광고 후보에 소진을 표시한다 | FR-093 |
| 영업일마다 노출, 찜, 패스를 캠페인과 회원 단위로 묶어 분석에 내준다. 유효 노출을 받은 회원과 스와이프한 회원의 ID를 각각 중복 없이 내준다 | 설계 문서 2.2 집계 조회, 규칙 4 |

| 맡지 않는 것 | 소유 |
|---|---|
| 온보딩 완료 여부, 저장 위치, 성별, 연령대 | member. `MemberQueryService` 로 읽는다 |
| 그날 예약액과 단가 | billing. `BudgetQueryService` 로 읽어 당일 광고 후보에 둔다(5장). 광고 서빙은 이 값과 자체 유효 노출 수로 진행률을 계산한다(4장, #837) |
| 노출 과금 판정(`BILLED`, `NOT_BILLED_BUDGET`) | billing. 상한을 넘겨 나간 노출도 과금은 정산이 막는다 |
| 잔여 수량 | coupon. 피드와 찜 목록에 싣지 않는다(`feed-api-design.md`) |

## 2. 애그리거트와 패키지

이 문서는 후보를 두 이름으로 나눠 부른다(#1397).

| 말 | 가리키는 것 | 코드 |
|---|---|---|
| 당일 광고 후보 | 그 영업일에 서빙할 수 있는 캠페인(ACTIVE 와 예약이 잡힌 PAUSED)을 00:00 에 적재한 하루치 모음이다. 모든 피드 요청과 찜 조회가 같은 행을 읽는다. 쿠폰이 소진되거나 캠페인이 중단, 재개, 종료돼도 행은 남긴다. 서빙 상태와 소진 표시만 바꿔 서빙 대상에서 뺀다 | `AdCandidate`, `ad_candidate` |
| 피드 후보 | 피드 요청 하나에서 `FeedService.getFeed` 가 반경 안의 당일 광고 후보마다 `FeedCandidate` 를 만든다. 피드 후보는 그 가운데 `FeedAssembler.assemble` 이 필터와 피드 제외 조건(패스, 찜, 차단 가게 등)으로 걸러 슬롯 배정 대상으로 남긴 캠페인이다. 명세서 용어 정의의 "후보" 다 | `FeedCandidate` |

| 애그리거트 | 테이블 | 지키는 규칙 | 나눈 근거 |
|---|---|---|---|
| 당일 광고 후보(`engine`) | `ad_candidate` | 서빙은 그날 행만 읽는다 | 00:00 에 통째로 다시 만들어 변경 주기가 다르다 |
| 피드(`feed`) | `feed_filter`, `feed_filter_category`, `swipe_log`, `serve_log`, `feed_visit_daily` | 필터가 없으면 전 업종을 거리순으로 보여 준다. 그날 첫 접속 위치만 남는다 | 아키텍처 1.3 의 `feed` 서브 도메인 |
| 찜 목록(`wishlist`) | `wishlist` | (사용자, 캠페인)마다 1건이다 | 캠페인이 끝날 때까지 남는다. 하루 단위로 남기는 피드 기록과 수명이 다르다(아키텍처 1.3) |
| 노출 로그(`impression`) | `impression_log` | (serveId, 사용자)마다 1건이다. 무효면 사유가 있고 유효면 없다. 정산에 넘겨야 할 유효 노출만 `dispatched_at` 이 비어 있다 | 노출 저장과 정산에 넘긴 표시가 서빙과 따로 바뀐다 |

```
adserving/
├── config/            설정 클래스. 조정 값 레코드(`ImpressionWriteBufferProperties` 등)는 11장 조정 값이 갖고 진행률 가중치는 `PacingProperties` 가 갖는다
├── contract/          쿠폰이 부르는 WishlistQueryService, CandidateStateUpdater. 분석이 부르는 AdservingStatsQueryService(#350)와 그 반환 타입 넷, SwipeAction
├── engine/
│   ├── FeedAssembler, FeedCandidate, FeedContext, SlotLabels   피드 배정의 진입점, 계산이 받는 record, 슬롯 이름표
│   ├── AllocationOrder, BudgetPacing, CampaignPacing           배분 순서, 진행률, 노출 상한 판정(순수 계산)
│   ├── CandidateChange          당일 광고 후보 변경 알림의 채널과 메시지 형식
│   ├── filter/                  CandidateFilter 와 구현 다섯(AudienceFilter, BudgetFilter, CategoryFilter, ExclusionFilter, FrequencyFilter)
│   ├── score/                   RelevanceSignal 과 구현 셋(거리, 카테고리 선호도, 할인), ScoringPool
│   ├── entity/AdCandidate, exception/CandidateErrorCode(ADSERVING-004)
│   ├── service/                 CandidateLoadService, CandidateStatusService, CandidateStateUpdaterImpl, CandidateBudgetService, CandidateCache
│   ├── job/                     LoadDailyCandidateJob(00:00 묶음 75), CandidateBudgetRefreshJob(1시간마다)
│   ├── listener/                CandidateStatusChangedListener, RechargeReservedListener, CandidateChangeSubscriber
│   └── repository/              AdCandidateRepository, AdCandidateLoadImpl(적재의 upsert), CandidateChangeNotifier
├── exclusion/
│   └── repository/ExclusionRepository   Valkey 당일 이력. 광고 서빙의 Valkey 저장소가 함께 쓰는 캐시 우회 지표 이름(`BYPASS_METRIC`)도 갖는다(#654)
├── id/UuidV7          UUIDv7(RFC 9562). 앞 48비트가 밀리초 시각이라 BINARY(16) 키로 저장하면 시간 순으로 쌓인다
├── feed/
│   ├── StoreAudienceCounter     가게별 반경 안 대상 인원 세기. 계층 밖의 순수 계산
│   ├── controller/              FeedController, SwipeController, FeedFilterController
│   ├── service/                 FeedService, SwipeService, FeedFilterService, MemberInfoCache, ServeLogBuffer, StoreAudienceService
│   ├── job/StoreAudienceJob     00:00 묶음 90
│   └── repository/              Valkey: FeedRateLimitRepository, FeedStateRepository, ServeFrequencyRepository, ImpressionCountRepository, ServeRecordRepository
│                                JDBC 배치: ServeLogRepository, FeedVisitRepository. JPA: SwipeLogRepository, FeedFilterRepository, FeedFilterCategoryRepository
├── wishlist/
│   ├── controller/WishlistController, entity/Wishlist
│   ├── service/WishlistService           조회, 가게 상세 찜, 찜 삭제, 종료 표시와 정리. WishlistQueryService 구현 포함
│   ├── listener/CampaignEndedListener, job/EndedWishlistCleanupJob(00:00 묶음 80)
│   └── repository/WishlistRepository     넣기는 INSERT IGNORE, 종료 표시와 정리는 벌크 UPDATE 와 DELETE
└── impression/
    ├── controller/ImpressionController, entity/ImpressionLog
    ├── service/                 ImpressionService, ImpressionWriteBuffer, QueuedImpression, ImpressionDispatchService, AdservingStatsQueryServiceImpl, LogRetentionService
    ├── job/                     ImpressionDispatchJob(1초마다), LogRetentionJob(매일 02:00, StandaloneJob)
    └── repository/              ImpressionLogRepository(읽기 JPA, 쓰기 묶음 INSERT IGNORE, 집계 네이티브 쿼리), ImpressionDispatchRepository, DispatchLeaseRepository
```

- `feed` 는 `engine` 의 후보를 엔티티가 아니라 `FeedCandidate` 로, 나머지 입력을 `FeedContext` 로 `FeedAssembler` 에 넘긴다. 계산은 `FeedAssembler` 가 맡는다.
- 애그리거트는 서로 ID 로만 참조한다. `serve_log` 와 `swipe_log` 는 연관 매핑 없이 `campaign_id` 로 후보를 가리킨다.
- `impression` 은 `feed` 의 serve 기록과 유효 노출 수 카운터, `engine` 의 후보 소진 여부를 읽는다. 반대 방향은 없다.
- 스와이프할 때 `feed` 가 `wishlist` 에 찜을 넣는다. 두 애그리거트는 따로 커밋하며 쓰는 순서로 상태를 맞춘다(7장).
- `wishlist` 의 찜 목록 조회는 `engine` 의 당일 광고 후보에서 표시 값을 읽는다. 반대 방향은 없다.
- 스와이프, 가게 상세 찜, 찜 삭제가 당일 이력을 쓰고 피드가 읽는다. 이력은 `feed` 와 `wishlist` 밖의 `exclusion` 에 둔다. `wishlist` 가 `feed` 를 부르지 않게 하려는 것이다(#420). 그러면 수명이 긴 찜 목록이 하루 단위의 피드에 기대지 않는다.
- 당일 광고 후보가 아니라는 판정(`ADSERVING-004`)은 스와이프와 가게 상세 찜이 함께 써서 `engine` 의 `CandidateErrorCode` 가 갖는다(#420).
- 집계 조회는 주로 노출을 세므로 구현은 `impression` 에 둔다. 찜은 `feed` 의 `swipe_log` 에서 센다.

| 입구 | 무엇 |
|---|---|
| 요청 | HTTP 요청 여덟. `GET /v1/feed`, `POST /v1/impressions`, `POST /v1/swipes`, `GET`, `PUT /v1/feed-filter`, `GET`, `POST /v1/wishlist`, `DELETE /v1/wishlist/{campaignId}` |
| 다른 도메인의 호출 | 쿠폰은 `WishlistQueryService`(`WishlistService` 가 받는다)와 `CandidateStateUpdater`(`CandidateStateUpdaterImpl` 이 받는다) 둘을 호출한다(#163). analytics 는 `AdservingStatsQueryService` 를 호출한다(#350) |
| 이벤트 | 캠페인의 상태 변경(`engine`, #565)과 종료(`wishlist`, #553), 정산의 충전 재예약(`engine`, `RechargeReservedListener`, #1540) |
| 스케줄 | 00:00 묶음의 후보 적재(#582), 끝난 찜 정리(#553), 가게별 대상 인원 집계(#592), 02:00 보관 기간 삭제(#610), 1시간마다의 후보 예산 갱신(`CandidateBudgetRefreshJob`, #837, #1540), 1초마다의 노출 릴레이(`ImpressionDispatchJob`) |

### 규칙을 두는 곳

공통 규칙의 예외와 금액이나 수량에 관한 규칙만 정리한다.

| 규칙 | 두는 곳 |
|---|---|
| 무효 노출은 사유가 있고 유효 노출은 없다 | `ImpressionLog` 의 정적 팩터리 셋(`valid`, `notOwner`, `unknown`). 스키마는 CHECK 로 강제하지 않는다 |
| 진행률 계산 | `BudgetPacing`(순수 계산) |
| 진행률 1.2 초과와 노출 상한 판정 | `CampaignPacing.blocked()`(순수 계산) |
| 노출의 유효 판정, 같은 노출이 다시 올 때의 처리, 영업일 | `ImpressionService` |
| 노출을 묶어 저장하고 큐가 차면 100ms 뒤 버리는 규칙, 실패한 묶음을 다시 쓰는 간격, 새로 들어간 노출만 카운터를 올리는 규칙 | `ImpressionWriteBuffer` |
| 커밋된 유효 노출을 정산에 넘기는 묶음, 점유, 실패한 노출의 시도 횟수 | `ImpressionDispatchService` |
| 소진을 다시 통보받거나 후보가 없을 때 처리한다 | `CandidateStateUpdaterImpl` |
| 서빙 가능 여부를 후보 상태로 바꾼다. 늦은 통보만 반영한다. 후보가 없으면 `adserving_status_candidate_missing_total` 로 세고 예외 없이 반환한다 | `CandidateStatusService` 와 `AdCandidateRepository.changeState` |
| 집계 조회의 시간대(0~23시), 판정과 사유를 세는 기준, 상위 회원을 고르는 순서 | `ImpressionLogRepository` 의 집계 쿼리 |

## 3. 저장

| 적을 것 | 결정 |
|---|---|
| 행의 식별자와 한 행의 기준 | 모든 테이블의 PK 는 `BIGINT AUTO_INCREMENT` 대리 키(`{테이블}_id`)이고 엔티티는 `BaseTimeEntity` 를 상속한다. UNIQUE 가 한 행의 기준을 정한다(같은 요청이 두 번 와도 한 행만 남기는 키). 업무 규칙이 바뀌어 그 기준이 달라지면 UNIQUE 만 바꾼다. PK 가 시간순으로 붙어 무효 노출의 serve ID 가 행 본문을 흩뜨리지 않는다. 대신 노출, 서빙 로그, 스와이프는 행마다 UNIQUE 하나를 더 고친다(#156). 노출의 중복 키는 엔티티 밖에서 `ImpressionKey` 로 다룬다. `INSERT IGNORE` 가 새 PK 를 돌려주지 않아 묶음 저장은 이 키로 새 노출을 구분한다 |
| 후보 조회 | 그날 후보 전체를 `uk_ad_candidate_date_campaign` 의 앞 열(`business_date`)로 읽어 서버 메모리(`CandidateCache`)에 둔다. 요청마다 최대 탐색 반경(5000m)을 덮는 사각 범위와 상태(`SERVABLE`), 소진 여부(`sold_out_at IS NULL`)로 메모리에서 거른다. 나머지 조건은 `FeedAssembler` 가 적용한다. DB 를 위치로 읽지 않아 위치 인덱스를 두지 않는다(#73) |
| 업종 선호도 | `idx_swipe_member_date` 로 최근 30일의 찜을 업종별로 센다. 집계 결과는 영업일과 회원마다 Valkey 에 1일 동안 둔다. 피드는 이 캐시를 읽는다(#1042). DB 는 회원의 그날 첫 피드, 찜 스와이프 뒤의 첫 피드, Valkey 를 읽지 못한 때만 읽는다 |
| 찜 목록 | `uk_wishlist_member_campaign`(`member_id`, `campaign_id`)의 앞 열로 회원의 찜을 읽고 `created_at`, `wishlist_id` 내림차순으로 정렬한다. 표시 값은 당일 광고 후보를 `uk_ad_candidate_date_campaign`(`business_date`, `campaign_id`)의 IN 으로 한 번 더 읽어 붙인다. 후보 행이 있으면 상태와 소진 여부는 확인하지 않는다(#416) |
| 필터 업종 | `feed_filter_category` 를 `uk_feed_filter_category_member_category`(`member_id`, `category_code`)로 읽고 업종 코드 오름차순으로 돌려준다(#405). 순서 컬럼이 없어 선택 순서는 남지 않는다 |
| 필터 저장 | `feed_filter` 는 `INSERT ... ON DUPLICATE KEY UPDATE` 로 정렬을 넣거나 바꾼다. `feed_filter_category` 는 그 회원의 행을 지우고 다시 넣는다. 같은 업종이 두 번 오면 임시로 하나만 넣기로 했다(#411) |
| 다른 도메인 데이터의 사본 | `ad_candidate` 는 00:00 의 캠페인과 가게 사본이다. 그날 안에서는 캠페인과 쿠폰의 통보로만 바뀐다. 정산의 그날 예약액과 단가(`reserved_amount`, `unit_price`, V5)는 5장의 시점에 덮는다. 둘 다 NULL 이면 아직 읽지 못한 값이다. 0 이면 그날 계획이 없다(#837) |
| 슬롯 이름표 | `serve_log`, `impression_log` 의 `slot_type` 은 닫힌 목록이 아니라 엔진이 붙인 이름표다(V6). CHECK 는 형식(대문자로 시작하고 대문자, 숫자, 밑줄)만 검사한다. serve 기록이 콜론으로 값을 이어 이름표에 콜론이 들어가면 안 된다. 자리(`slot_position`)는 1 이상만 검사한다. 상한은 피드 크기를 따른다 |
| 배정 근거 | `serve_log` 가 카드마다 배정 때의 진행률(`progress_rate`, 신규 우선 보정 전, 예산을 읽지 못했으면 NULL), 관련성 점수(`relevance_score`), 엔진 버전(`engine_version`)을 남긴다(V7). 배정 진단(FR-027)과 규칙 변경의 효과 비교에 쓴다. 판정과 과금에는 쓰지 않는다. 배정 규칙을 바꾸는 PR 에서 엔진 버전 `FeedAssembler.ENGINE_VERSION` 을 올린다 |
| 쿠폰의 찜 조회 | `uk_wishlist_member_campaign`(`member_id`, `campaign_id`)으로 단건은 있는지만 본다. 목록은 앞 열로 그 회원의 `campaign_id` 만 읽는다. 캠페인별 회원 일괄 조회는 같은 키로 입력한 회원(500명까지)의 행만 읽는다(#578). 셋 다 `campaign_ended_at IS NULL` 인 행만 유효로 본다. 순서는 정하지 않는다(#163, #553) |
| 끝난 캠페인의 찜 | 종료 표시는 `idx_wishlist_campaign` 으로 그 캠페인의 행 중 `campaign_ended_at` 이 비어 있는 것만 채운다. 정리는 `idx_wishlist_campaign_ended` 로 기준 시각 전에 끝난 행을 지운다(#553). 종료 이벤트 뒤에 찜을 넣으면 요청에서 캠페인을 읽고 같은 종료 표시를 남긴다(#780) |
| 소진 반영 | `ad_candidate` 의 `uk_ad_candidate_date_campaign`(`business_date`, `campaign_id`)로 `sold_out_at IS NULL` 인 행만 바꾼다. 받은 소진 시각을 그대로 저장한다. 호출 시각은 `updated_at` 에만 쓴다. 0행이면 같은 키로 후보가 있는지 한 번 더 본다(#163) |
| 집계를 세는 방식 | 그날 유효 노출 수는 `impression_log` 를 세지 않고 카운터를 읽는다. 카운터가 어긋나면 `impression_log` 에서 다시 센다(아래 "유효 노출 수 카운터를 언제 올리나"). 분석의 집계 조회는 카운터를 읽지 않고 아래 "집계 조회의 귀속" 대로 원본을 센다 |
| 집계 조회 | 노출은 `idx_imp_date_reason` 의 앞 열로 그날 행만 읽어 캠페인별로 한 번 훑는다. 판정, 사유, 슬롯을 같은 행에서 집계하므로 축마다 합이 같다. 시간대는 24칸이라 캠페인과 시로 묶는 쿼리를 따로 둔다. 두 쿼리는 한 읽기 전용 트랜잭션에서 불러 같은 스냅샷을 본다(#498). 회원 조회에 쓰는 인덱스는 아래 표에 있다. 찜과 패스는 `idx_swipe_date`로 그날 `WISH`와 `PASS`를 각각 센다. 두 테이블을 조인하지 않고 서비스가 캠페인 ID 로 합친다 |
| DB 제약으로 막을 것과 코드로 막을 것 | 같은 키의 두 번째 쓰기는 UNIQUE 와 `INSERT IGNORE` 로 막는다. 키는 `serve_log` 가 `uk_serve_log_serve`(`serve_id`), `feed_visit_daily` 가 `uk_feed_visit_daily_date_member`(`business_date`, `member_id`), `impression_log` 가 `uk_impression_log_serve_member`(`serve_id`, `member_id`), `swipe_log` 가 `uk_swipe_log_serve_member`, `wishlist` 가 `uk_wishlist_member_campaign` 이다. 노출을 묶어 저장할 때 새로 들어간 행을 가르는 방법은 7장 동시성 표의 "같은 노출이 다시 옴" 에 있다(#1044) |
| 이력 | 해당 없음. 당일 광고 후보의 `sold_out_at` 은 한 번만 채워지고 다시 바뀌지 않는다. `serve_log`, `feed_visit_daily`, `impression_log`, `swipe_log` 는 쌓기만 하고 고치지 않는다. `wishlist` 에서 찜을 삭제하면 행을 지운다. 캠페인이 끝나면 `campaign_ended_at` 을 한 번만 채우고 3일 뒤 행을 지운다 |

### MySQL 인덱스

[인덱스 설계 가이드 8장](../인덱스_설계_가이드.md#8-설계서에-적는-표)의 형식으로 기본 키와 유일 제약을 포함한다.
인덱스는 [마이그레이션](../../../src/main/resources/db/migration/adserving/)의 V1 ~ V20을 기준으로 한다. 각 인덱스를 쓰도록 쿼리를 설계했다. 운영 규모에서 실행 계획과 크기는 측정하지 않았다.

크기 계산에서 GB와 MB는 각각 10억 바이트와 100만 바이트다. 다음과 같이 가정한다.

- 로그는 하루 566,450건으로 잡는다([시스템 설계 부록 E](../시스템_설계.md#e-저장-공간4)). 서빙·노출·스와이프의 13개월은 395일로 잡아 테이블마다 약 2억 2,375만 행이다.
- 접속 위치는 DAU 11,329명 모두가 하루 한 번 피드를 읽는다고 본다([시스템 설계 부록 A](../시스템_설계.md)). 8일이면 약 9만 행이다.
- `C`는 하루 후보 수, `F`는 필터를 저장한 회원 수, `K`는 저장한 필터 업종의 총수, `W`는 남아 있는 찜의 총수다. 규모 목표가 없어 식으로 적는다. 후보는 D-7부터 D까지 최대 `8C`행이다. 진행 중인 캠페인의 찜은 고정 만료가 없어 하루 찜 수에 3일을 곱하지 않는다.
- 보조 인덱스는 인덱스 열과 중복되지 않는 PK 열에 항목 헤더 5B를 더한다. 순차 삽입은 페이지 여유 1.5배, 분산 삽입은 2배를 가정한다. 예산 추정에는 nullable 열의 표시와 내부 페이지 등을 뺐다.
- PK의 리프는 행 본문을 담는다. `R`은 해당 테이블의 평균 행 크기(B, 행 헤더 포함, 페이지 여유 제외)다. 문자열 길이를 재지 않아 PK 크기는 `R`의 식으로 적는다. PK 와 보조 인덱스 크기의 합이 테이블의 저장 공간이다.

| 테이블 | 인덱스와 열 | 사용하는 쿼리 | 인덱스 항목의 삽입 위치 | 보관 기간의 인덱스 크기 | 제거할 조건 |
|---|---|---|---|---|---|
| `ad_candidate` | `PRIMARY (ad_candidate_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `8C × R × 1.5 B`. 후보 1만 개/일이면 `0.12R MB` | 제거하지 않는다(기본 키) |
| `ad_candidate` | `uk_ad_candidate_date_campaign (business_date, campaign_id)` | `findByBusinessDate`로 캐시가 없거나 읽을 때 5초가 지났으면 그날 후보를 읽는다. 찜 조회와 상태·소진 통보는 날짜와 캠페인으로 읽거나 갱신한다. 하루 한 번 지난 후보를 지운다. 적재는 이 키로 `ON DUPLICATE KEY UPDATE` 를 적용한다 | 순차 삽입. 새 영업일 범위 안에서는 캠페인 순서에 따라 분산된다 | 항목 약 24B, 약 `8C × 48 B`. 후보 1만 개/일이면 약 3.8MB | 제거하지 않는다(날짜별 후보 유일) |
| `feed_filter` | `PRIMARY (feed_filter_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `F × R × 1.5 B`. 100만 행이면 `1.5R MB` | 제거하지 않는다(기본 키) |
| `feed_filter` | `uk_feed_filter_member (member_id)` | 필터 조회마다 `findByMemberId`로 읽는다. 피드는 필터 캐시가 없거나 읽지 못하면 조회한다. 저장할 때마다 upsert로 회원의 행을 갱신한다. `feed_filter_category` 의 FK 가 가리킨다 | 분산 삽입 | 항목 약 21B, 약 `F × 42 B`. 100만 행이면 약 42MB | 제거하지 않는다(회원별 한 행, FK 대상) |
| `feed_filter_category` | `PRIMARY (feed_filter_category_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `K × R × 1.5 B`. 100만 행이면 `1.5R MB` | 제거하지 않는다(기본 키) |
| `feed_filter_category` | `uk_feed_filter_category_member_category (member_id, category_code)` | 필터 조회와 피드의 필터 캐시에 값이 없을 때마다 `findCategoryCodes`로 읽는다. 저장마다 `deleteAllByMemberId`로 지운 뒤 다시 넣는다 | 분산 삽입 | 항목 약 `21 + L` B(`L` 은 업종 코드의 평균 길이), 약 `K × (21 + L) × 2 B` | 제거하지 않는다(업종 중복 방지, FK 앞 열) |
| `feed_visit_daily` | `PRIMARY (feed_visit_daily_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `90,632 × R × 1.5 B`, 즉 `0.136R MB` | 제거하지 않는다(기본 키) |
| `feed_visit_daily` | `uk_feed_visit_daily_date_member (business_date, member_id)` | 하루 한 번 `forEachPointBetween`으로 D-7 ~ D-1의 행을 읽는다. 행의 위치로 대상 인원을 센다. 02:00에 지난 행을 1,000행씩 지운다. 첫 접속 중복은 INSERT IGNORE로 막는다 | 순차 삽입. 당일 범위 안에서는 회원별로 분산된다 | 항목 약 24B, 약 `90,632 × 48 B`, 즉 약 4.4MB | 제거하지 않는다(영업일별 첫 위치 한 행) |
| `impression_log` | `PRIMARY (impression_log_id)` | 릴레이는 `findPending` 으로 읽은 PK 로 발행과 실패를 표시한다 | 순차 삽입(AUTO_INCREMENT). 무효 요청의 serve ID 도 행 본문을 흩지 않는다 | 약 `223,747,750 × R × 1.5 B`, 즉 `0.336R GB` | 제거하지 않는다(기본 키) |
| `impression_log` | `uk_impression_log_serve_member (serve_id, member_id)` | 노출을 묶어 저장할 때 키 목록의 `created_at`을 읽어 새 행을 가린다. `INSERT IGNORE` 의 중복 판정에 쓴다 | 분산 삽입. 정상 UUIDv7도 늦게 올 수 있다. 무효 요청의 serve ID는 서버가 발급하지 않은 값일 수 있다 | 항목 약 37B, 여유 2배로 약 16.6GB | 제거하지 않는다(같은 노출 중복 방지) |
| `impression_log` | `idx_imp_date_reason (business_date, invalid_reason, member_id)` | 분석이 일별 집계를 호출할 때 캠페인, 시간, 슬롯, 회원별 노출을 센다. 유효 회원 목록은 날짜와 NULL 사유로 이 인덱스만 읽어 만든다. 02:00에 지난 행을 1,000행씩 지운다 | 순차 삽입. 당일 범위 안에서는 사유와 회원에 따라 분산된다 | 항목 약 25B, 여유 2배로 약 11.2GB | 집계와 유효 회원 조회가 원본을 읽지 않고 보관 삭제도 다른 키로 바뀔 때 |
| `impression_log` | `idx_imp_dispatch (dispatched_at, created_at)` | 릴레이는 `findPending`으로 미발행 노출을 받은 순서대로 읽는다. 기본 실행 간격은 앞 실행이 끝나고 1초다. 실행 중 `countPending`으로 밀린 건수를 주기적으로 센다 | 순차 삽입이 두 곳이다. 넘길 노출은 맨 앞 NULL 범위에 `created_at` 순으로 들어간다. 발행하면 현재 시각으로 인덱스 끝에 옮긴다. 넘기지 않을 노출은 받은 시각으로 끝에 붙인다 | 항목 최대 약 29B, 여유 2배로 약 13.0GB. 발행한 행도 포함한다 | 넘길 노출과 밀린 수를 다른 저장소에서 읽을 때 |
| `serve_log` | `PRIMARY (serve_log_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `223,747,750 × R × 1.5 B`, 즉 `0.336R GB` | 제거하지 않는다(기본 키) |
| `serve_log` | `uk_serve_log_serve (serve_id)` | 읽는 쿼리는 없다. 묶음을 저장할 때 INSERT IGNORE가 중복을 가린다 | 순차 삽입(UUIDv7). 비동기로 쓰는 묶음 일부는 순서가 뒤바뀌어 도착할 수 있다 | 항목 약 29B, 여유 1.5배로 약 9.7GB | 제거하지 않는다(같은 카드 중복 방지) |
| `serve_log` | `idx_serve_date (business_date)` | 02:00에 `deleteBusinessDateBefore`로 보관 기간이 지난 행을 1,000행씩 지운다 | 순차 삽입 | 항목 약 16B, 약 5.4GB | 보관 삭제가 영업일 경계를 지키는 PK 범위로 바뀔 때 |
| `swipe_log` | `PRIMARY (swipe_log_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `223,747,750 × R × 1.5 B`, 즉 `0.336R GB` | 제거하지 않는다(기본 키) |
| `swipe_log` | `uk_swipe_log_serve_member (serve_id, member_id)` | 스와이프마다 `existsByServeIdAndMemberId`로 같은 카드를 이미 받았는지 확인한다. `INSERT IGNORE`의 중복 판정에도 쓴다 | 분산 삽입. 카드 발급 순서와 스와이프 순서가 다르다 | 항목 약 37B, 여유 2배로 약 16.6GB | 제거하지 않는다(같은 카드 중복 방지) |
| `swipe_log` | `idx_swipe_date (business_date, member_id)` | 일별 분석 호출마다 `countWishesByCampaign`과 `countPassesByCampaign`으로 캠페인별 찜·패스를 센다. `countWishesByMember`로 회원별 찜을 센다. `findSwipedMemberIds`는 이 인덱스만 읽어 스와이프 회원 ID를 중복 없이 반환한다. 02:00에 지난 행을 1,000행씩 지운다 | 순차 삽입. 같은 날에는 회원에 따라 분산된다 | 항목 약 24B, 여유 2배로 약 10.7GB | 찜·패스 집계와 회원 조회가 원본을 읽지 않고 보관 삭제도 다른 키로 바뀔 때 |
| `swipe_log` | `idx_swipe_member_date (member_id, business_date)` | 회원의 30일 찜 캐시가 없거나 읽지 못하면 `countWishesByCategory`로 D-29 ~ D의 WISH를 업종별로 센다. 찜 스와이프 뒤에는 캐시를 지운다 | 분산 삽입 | 항목 약 24B, 여유 2배로 약 10.7GB | 30일 업종 선호도를 미리 집계해 캐시를 잃어도 이 조회 없이 복구할 때 |
| `wishlist` | `PRIMARY (wishlist_id)` | 단독으로 읽거나 지우는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `W × R × 1.5 B`. 100만 행이면 `1.5R MB` | 제거하지 않는다(기본 키) |
| `wishlist` | `idx_wishlist_campaign (campaign_id)` | 종료 통보를 받거나 찜 저장 뒤 종료를 확인하면 `markCampaignEnded`로 캠페인의 행을 갱신한다 | 분산 삽입 | 항목 약 21B, 약 `W × 42 B`. 100만 행이면 약 42MB | 종료 표시를 행마다 쓰지 않을 때 |
| `wishlist` | `idx_wishlist_campaign_ended (campaign_ended_at)` | 하루 한 번 `deleteByCampaignEndedAtBefore`로 기준 시각 전에 끝난 찜을 지운다 | 분산 삽입. 초기 키는 NULL 이다. 종료 통보 때 시각 범위로 옮긴다 | 항목 최대 약 21B, 약 `W × 42 B`. 100만 행이면 약 42MB. 종료 전 행도 포함한다 | 끝난 찜 삭제가 다른 키로 바뀔 때 |
| `wishlist` | `uk_wishlist_member_campaign (member_id, campaign_id)` | 찜 목록·추가·삭제 요청과 쿠폰의 찜 조회 호출마다 회원과 캠페인으로 읽거나 지운다. 일괄 조회는 회원 500명까지 받는다. 목록은 시각 내림차순으로 따로 정렬한다 | 분산 삽입 | 항목 약 29B, 약 `W × 58 B`. 100만 행이면 약 58MB | 제거하지 않는다. 회원이 같은 캠페인을 두 번 찜하지 못하게 한다 |

`idx_swipe_member_date`는 최근 30일만 읽어도 13개월 동안 보관한 항목을 모두 유지한다. `idx_swipe_date`와 `idx_imp_date_reason`은 PK 가 대리 키라 보조 인덱스가 `member_id` 를 담지 않는다. 그래서 회원 ID 조회가 인덱스만 읽도록 `member_id` 를 열로 더했다(#156). 찜·패스 집계는 `action`과 집계할 열이 필요해 행 본문도 읽는다.
날짜가 앞 열이어도 같은 날의 뒤 열이 흩어지는 인덱스는 당일 범위 안에서 분산되어 여유 2배로 추정했다.
`R`과 `C`, `F`, `K`, `W`는 부하 시험 데이터나 운영 통계로 채운다. 실제 크기는 가이드 5장의 `mysql.innodb_index_stats` 조회로 잰다. 버퍼 풀과 비교할 때 함께 쓰는 테이블과 인덱스도 포함한다.

### Valkey 데이터

| 데이터 | 키 | 만료 | 원본 | 읽는 곳 |
|---|---|---|---|---|
| 피드 요청 시각 | `adserving:feedRequests:{memberId}` 정렬 집합. 요청 시각(ms)을 점수로 쓴다 | 마지막 요청 뒤 60초 | 없다. 키를 잃으면 그 60초의 횟수가 초기화된다 | `FeedRateLimitRepository` |
| 당일 이력 | `adserving:exclusion:{영업일}:{memberId}` 집합. 원소가 `campaignId` | 다음 영업일 00:00 까지 남은 시간. 이력 넣기와 만료 걸기를 `feed_exclusion_add.lua` 한 번에 보낸다(#783) | 없다. 잃으면 그날 넘긴 카드가 다시 보인다 | `ExclusionRepository`. 쓰는 쪽은 `SwipeService` 와 `WishlistService` 의 가게 상세 찜과 찜 삭제다 |
| 하루 내려준 횟수 | `adserving:servedDaily:{영업일}:{memberId}` 해시. 필드는 `campaignId`, 값은 횟수다 | 다음 영업일 00:00 까지 남은 시간 | 없다. 잃으면 그날 같은 카드가 더 나온다 | `ServeFrequencyRepository` |
| 세션에 내려준 캠페인 | `adserving:servedSession:{memberId}` 집합 | 피드 요청마다 30분을 다시 건다 | 없다. 키가 사라지면 새 세션이다 | `ServeFrequencyRepository` |
| 필터 캐시 | `adserving:feedFilter:{memberId}` 문자열. `정렬|업종,업종` | 하루. 필터 저장을 커밋한 뒤 캐시를 지운다 | `feed_filter`, `feed_filter_category` | `FeedStateRepository`. 지우는 쪽은 `FeedFilterService` 다 |
| 30일 찜 캐시 | `adserving:feedWishes:{영업일}:{memberId}` 문자열. `업종:건수,업종:건수`. 찜이 없으면 빈 문자열이다 | 하루. 찜 스와이프를 기록한 뒤 캐시를 지운다 | `swipe_log` 의 찜 | `FeedStateRepository`. 지우는 쪽은 `SwipeService` 다 |
| 당일 광고 후보 변경 알림 | `adserving:candidate:changed` pub/sub 채널. 메시지는 `영업일:campaignId`, 그날 전체는 `영업일:*` | 저장하지 않는다. 알림을 보낼 때 구독자가 연결돼 있지 않으면 사라진다 | `ad_candidate`. 놓친 알림은 서버 메모리가 5초 안에 다시 읽어 메운다 | 보내는 쪽 `CandidateChangeNotifier`, 받는 쪽 `CandidateChangeSubscriber` |
| 그날 유효 노출 수 | `adserving:validImpressions:{영업일}` 해시. 필드는 `campaignId`, 값은 건수다. 노출을 받은 날로 센다(#498). 정산도 이날 차감하므로 그날 예약액과 노출 상한의 기준일이 같다 | 올릴 때마다 이틀을 건다. 증가와 만료는 `feed_impression_count_increment.lua` 한 번으로 처리한다(#783) | `impression_log` 의 유효 노출 | `ImpressionCountRepository`. 올리는 쪽은 `ImpressionWriteBuffer` 다 |
| serve 기록 | `adserving:serve:{serveId}` 문자열. 회원:캠페인:가게:슬롯:자리:내려준 시각(ms) | 30분. 노출을 인정하는 시간이다. 정산에 별도 설정이 없어 과금을 인정하는 범위도 같다(#497, #498) | 없다. `serve_log` 는 판정에 쓰지 않는다. 잃으면 그동안의 노출이 무효다 | `ServeRecordRepository`, `ImpressionService` |
| 노출 릴레이 점유 | `adserving:impression-dispatch:lease` 문자열. 값은 서버 프로세스마다 만든 UUID. 비어 있을 때만 쓴다(`SET NX`) | 30초(`ImpressionDispatchService.LEASE_TTL`). 묶음이 꽉 차 다음 묶음을 넘길 때마다 자기 점유일 때만 연장한다(`renew`). 회차가 끝나면 푼다 | 없다. 잃으면 두 서버가 함께 넘길 수 있으나 정산이 serveId 로 멱등이라 과금은 한 번이다 | `DispatchLeaseRepository`. 쓰는 쪽은 노출 릴레이(`ImpressionDispatchService`)다 |

필터 캐시와 30일 찜 캐시의 히트와 미스는 `adserving_feed_cache_total` 이 `cache`(`feed_filter`, `feed_wishes`)와 `result`(`hit`, `miss`)로 나눠 센다.
미스는 DB 조회로 이어진다. Valkey 가 실패해 읽지 못한 것은 미스에 넣지 않고 `adserving_cache_bypass_total` 이 센다.

**결정: 당일 이력을 어디에 두나** (#236 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. `swipe_log` 당일분과 `wishlist` 로 읽는다 | 새 저장소가 없다 | 가게 상세에서 찜했다가 지운 캠페인은 스와이프가 없어 그날 다시 나온다. 명세의 "지운 캠페인은 그날 피드에 다시 나오지 않는다" 를 어긴다 |
| B. Valkey 에 사용자별 당일 집합을 둔다 | 명세를 다 지킨다 | 원본이 없어 캐시를 잃으면 그날 이력이 빠진다 |

B 를 고른다. 이력을 잃으면 넘긴 카드가 다시 보일 뿐이다. 과금과 권한은 그대로다.
이 선택은 [구조와 동작 설계 가이드](../구조와_동작_설계_가이드.md)의 "원본은 MySQL 에 둔다" 규칙에서 벗어난다. 스와이프 API 는 반영된 스와이프마다 당일 이력을 넣는다(#379). 가게 상세 찜 API 는 찜마다 넣는다(#420). 찜 삭제 API 는 지울 찜이 없거나 당일 광고 후보가 아니어도 이력을 넣는다(#547). 앞 요청이 Valkey 에 쓰지 못한 이력은 재요청이 채운다. 00:00 후보 적재 전에 지운 찜도 적재 뒤 그날 피드에 나오지 않는다.

**결정: 하루 2회와 세션 1회를 어디서 세나** (#307 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. `serve_log` 에서 그날 내려준 캠페인을 읽는다 | 새 저장소가 없다 | 응답 뒤 비동기로 쓰고(#315) 유실도 허용한다. 연달아 온 요청은 아직 안 쓴 기록을 읽지 못한다. 요청마다 DB 읽기가 하나 는다 |
| B. Valkey 에 사용자별 하루 해시와 세션 집합을 둔다 | 응답 전에 올려 다음 요청이 바로 본다 | 원본이 없어 캐시를 잃으면 그날 같은 카드가 더 나온다 |

B 를 고른다. B 도 가이드의 "원본은 MySQL 에 둔다" 규칙에서 벗어나지만 과금은 바뀌지 않는다.
하루 해시의 만료는 남은 시간(`PEXPIRE`)으로 건다. 시각(`EXPIREAT`)으로 걸면 앱이 정한 영업일과 Valkey 의 시계가 어긋날 때 키가 쓰자마자 사라진다.

**결정: 그날 유효 노출 수를 어디서 읽나** (#307 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 요청마다 `impression_log` 를 `GROUP BY` 로 센다 | 원본이라 정확하다 | 피드 요청 목표 TPS([시스템 설계](../시스템_설계.md) 5장)에서 후보 수백 개의 집계가 매번 돈다 |
| B. Valkey 카운터를 읽는다 | 요청마다 `HMGET` 한 번이다 | 원본과 어긋날 수 있다 |

B 를 고른다. 노출 저장 큐(`ImpressionWriteBuffer`)는 묶음을 커밋한 뒤 그 묶음에 새로 들어간 유효 노출만큼만 카운터를 올린다(7장).

**결정: serve 기록을 어디에 두나** (#315 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 서버마다 로컬 캐시(Caffeine) | 빠르고 외부에 기대지 않는다 | 노출 요청이 다른 서버로 가거나 배포로 서버가 내려가면 기록을 찾지 못해 유효 노출이 무효가 된다 |
| B. Valkey | 서버 여러 대가 함께 본다 | Valkey 가 멈추면 그동안의 노출이 모두 무효다. 피드마다 쓰기가 한 번 는다 |

B 를 고른다. 피드 서빙은 응답 전에 그 피드에 담은 카드의 serve 기록을 파이프라인 한 번으로 쓴다. 응답 뒤에 쓰면 곧바로 온 노출이 기록보다 먼저 닿는다.

### 집계 조회의 귀속

| 값 | 기준 |
|---|---|
| 영업일 | `impression_log.business_date`(노출을 받은 날). 정산의 차감 영업일과 같다(5장). 자정을 넘겨 받은 노출은 다음 영업일로 센다 |
| 유효 노출 | `validity = 'VALID'`. 쿠폰 소진 뒤 노출(`sold_out`)을 포함한다. 그래서 정산의 `BILLED + NOT_BILLED_BUDGET + NOT_BILLED_PAUSED + NOT_BILLED_NO_PLAN + NOT_BILLED_CLOSED` 에 소진 뒤 노출을 더한 값과 같다 |
| 무효 노출 | `invalid_reason` 의 두 값. `EXPIRED_OR_UNKNOWN` 의 캠페인은 요청이 보낸 값이라 없는 캠페인 ID 일 수 있다 |
| 시간대 | 노출을 받은 시각(`created_at`)의 시(0~23)를 그대로 쓴다. 카드를 내려준 시각을 저장하지 않아서다(#350 에서 정했다) |
| 슬롯 | 유효 노출의 `slot_type` 이름표별로 센다. 쿼리와 계약은 이름표 목록을 모르므로 새 이름표를 붙여도 그대로다. 유효 노출은 serve 기록이 있어 비지 않는다 |
| 찜과 패스 | `swipe_log` 의 `WISH` 와 `PASS`. 가게 상세 찜은 들어가지 않는다(#350 에서 정했다). 13개월이 지난 날은 보관 기간이 지나 0 이다. 분석은 자체 사본 대신 이 표에서 찜과 패스를 받아 재집계 보존 범위만큼 둔다(#34) |
| 회원 축 | 무효 노출은 (캠페인, 회원)마다 상한 없이 모두 내준다. A-09 가 기간 합계와 전체 건수를 내야 해서다. 유효 노출은 캠페인마다 회원 수와 상위 N명의 합을 내준다. 하루 전체로는 유효 노출을 받은 회원의 ID 를 중복 없이 내준다. 분석이 다른 이벤트의 회원과 합쳐 활성 회원을 세야 해서다. 스와이프도 같은 까닭으로 찜하거나 넘긴 회원의 ID 를 중복 없이 내준다. 찜은 회원마다 그날 건수를 내준다(#34) |

**결정: 시간대를 어느 시각으로 자르나** (#350 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 받은 시각 `created_at` 의 시(0~23) | 스키마를 바꾸지 않는다. 서버 시각이라 조작할 수 없다 | 10:59 에 내려준 카드를 11:00 에 받으면 11시로 센다 |
| B. `impression_log` 에 내려준 시각을 더한다 | 가장 정확하다 | 쓰기가 가장 많은 테이블의 스키마와 노출 저장 경로를 함께 바꾼다 |
| C. 클라이언트의 표시 시각 `displayed_at` | 사용자가 본 순간에 가깝다 | 조작하거나 기기 시계가 틀리면 분포가 틀어진다 |

A 를 고른다. 시간대 분포가 서빙 시각과 달라 리포트에 쓰기 어렵다는 요구가 오면 B 로 바꾼다. 서빙 시간대가 없어져 13시를 12시로 붙이는 규칙은 뺐다(#498).

**결정: 찜을 어디서 세나** (#350 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. `swipe_log` 의 `WISH` | 노출에서 찜으로 가는 퍼널과 분모가 맞는다. 찜을 풀어도 줄지 않는다 | 가게 상세 찜이 빠진다. 보관 기간(13개월)이 지난 날을 다시 집계하면 0 이다 |
| B. `wishlist` 의 그날 행 | 가게 상세 찜까지 센다 | 찜을 풀거나 캠페인이 끝나면 행을 지운다. 다시 집계하면 건수가 줄어든다 |

A 를 고른다. 가게 상세 찜을 리포트에 넣어야 하면 그 찜을 영업일과 함께 남기는 기록을 먼저 만든다.

## 4. 계산 로직

`FeedAssembler.assemble` 이 카드를 고른다. 영업일, 현재 시각, 위치, 예산은 `FeedService` 가 구해 `FeedContext` 로 넘긴다.
배정은 이 호출 하나로 시작한다. 두 번째 엔진을 추가할 때 호출을 인터페이스로 바꾸고 구현을 더한다.

1. 후보를 거른다. `CandidateFilter` 구현을 차례로 적용하고 모두 통과한 후보만 남긴다. 거르는 조건은 당일 이력, 필터 업종, 노출 대상 성별과 연령대, 하루 2회와 이번 세션, 예산이다. 캠페인 노출 반경(`target_radius`)은 거리를 잰 뒤 거른다
2. 후보의 예산을 모두 읽었을 때만 예산 조건을 적용한다. 그날 계획이 없으면(예약액 0) 캠페인을 뺀다. 진행률이 1.2 를 넘거나 유효 노출 수가 노출 상한(예약액 / 단가 x 1.05)에 닿아도 뺀다
3. 탐색 반경 1000, 2000, 3000, 5000 가운데 10장이 모이는 가장 좁은 반경을 고른다. 5000 에서도 모자라면 있는 카드만 내려준다.
   **임시**: 명세의 "후보가 모자라면" 을 10장 미만으로 읽었다(#236)
4. 배분 3장은 진행률, `campaign_created_at`, `campaignId` 순서로 오름차순 정렬해 고른다. 신규 우선 노출 기간(`new_priority_until` 이 영업일 이후)의 캠페인은 진행률에 0.8 을 곱해 줄 세운다(BR-035). 이 보정은 순서에만 쓰고 1.2 초과 제외에는 쓰지 않는다
5. 관련성은 남은 후보에서 점수 내림차순으로 `10 - 배분 장수` 만큼 고른다. 고른 카드는 피드 필터의 정렬로 줄 세운다.
   DISTANCE 면 거리 오름차순, DISCOUNT_RATE 면 할인 점수 내림차순이다
6. 배분을 1, 4, 7번에 두고 나머지 자리를 관련성으로 채운다. 전체가 10장보다 적으면 빈자리가 없도록 카드를 앞으로 당긴다

관련성 점수는 `RelevanceSignal` 구현마다 0~1 의 값에 가중치를 곱해 더한다(#307 에서 정했다). 항목을 더하려면 구현을 하나 더한다.

| 항목 | 가중치 | 식 |
|---|---|---|
| 거리 | 0.45 | `1 - 거리 / 이번 요청의 탐색 반경` |
| 카테고리 선호도 | 0.35 | 오늘을 포함한 최근 30일의 찜 중 해당 업종의 비율이다. 찜이 없으면 0 |
| 할인 | 0.20 | 이번 후보 가운데 같은 종류(PERCENT 끼리, AMOUNT 끼리)의 최댓값으로 나눈 값. 메뉴 가격이 없어 두 종류를 직접 비교할 수 없다 |

후보의 예산을 읽지 못했으면 2 와 4 를 건너뛰고 10장을 모두 관련성 슬롯으로 채운다(9장).

### 예산 소진 진행률

`BudgetPacing` 은 후보에 저장한 그날 예약액과 단가, 그날 유효 노출 수, 서빙 시각으로 진행률을 계산한다. 순수 계산이다(#828, #837).

```text
계획 소진액 = 지난 시간대의 목표 합 + 지금 시간대 목표 x 경과 분 / 60
소진액 = 그날 유효 노출 수 x 단가
진행률 = 소진액 / 계획 소진액
계획 소진액이 0 이면 진행률은 0
```

- 시간대는 0~23시 24개다. 시간대 목표는 예약액을 가중치 24개(`adserving.pacing.hourly-weights`)의 비율로 나눈 값이다. 나누어떨어지지 않는 몫은 내린다. 남은 금액은 가중치가 있는 마지막 시간대에 더한다. 시간대 목표의 합은 예약액과 같다.
- 분 단위 소수는 내린다. 계획은 하루가 끝나야 예약액 전체가 된다. 진행률은 1.0 으로 자르지 않는다.
- 예를 들어 예약액 24,000 을 24시간 균등 가중치로 나누면 시간대마다 1,000 이다. 11:30 의 계획은 11,500 이고 23:59 는 23,983 이다.
- 기본 가중치는 `[2, 1, 1, 1, 1, 1, 1, 3, 4, 5, 8, 10, 9, 7, 4, 4, 4, 5, 7, 8, 6, 4, 2, 2]`(합 100)다. 기본 가중치는 가정한 값이다. 운영 뒤 시간대별 노출 분포를 보고 고친다. 새벽을 0 으로 두면 노출 몇 건으로 진행률이 1.2 를 넘어 배분에서 빠진다.
- 광고 서빙은 자체 유효 노출 수로 소진액을 계산한다. 피드 요청마다 정산을 부르지 않으려는 것이다(#837). 과금하지 않은 유효 노출(예산 초과, 그날 계획 없음)도 섞여 정산의 소진액보다 클 수 있다. 이런 노출은 대부분 상한 근처와 자정 직후 30분에만 생긴다.
- 목표를 저장하지 않고 조회할 때마다 후보의 예약액으로 다시 나눈다. 충전 재예약으로 장중 예약액이 늘면 반영 뒤 지난 시간대 목표도 새 예약액에 맞춰 커진다. 지난 시간대를 그대로 두는 재계산은 저장과 예약액 변경 통보가 따로 필요해 두지 않았다(#828 에서 정했다).

### 가게별 대상 인원

`StoreAudienceCounter.count` 가 센다. 접속 위치, 회원 프로필, 가게 좌표는 `StoreAudienceService` 가 읽어 넘긴다(#592).

- 작은 반경은 큰 반경에 포함된다. 7일간의 접속 위치 중 가게에 가장 가까운 곳으로 거리를 잰다. 그 거리를 포함하는 반경마다 회원을 한 번 센다
- 성별 칸은 캠페인의 타겟 성별이다. `MALE`, `FEMALE` 은 그 성별의 회원이고 `ALL` 은 프로필이 있는 모든 회원이다. 회원 성별 `OTHER` 는 `ALL` 칸에만 든다(#218)
- 성별이나 연령대가 없는 회원은 세지 않는다
- 인원이 0 인 칸도 만들어 전날 값을 덮는다. 가게 하나에 반경 4 x 성별 3 x 연령대 4 = 48칸이다
- 접속 위치를 0.05도 격자로 나눈다. 가게마다 모든 위치의 거리를 재지 않도록 반경 3 km 상자에 걸치는 격자만 본다. 상자는 피드 후보 조회와 같은 `BoundingBox.around` 로 만들어 거리 계산과 같은 반지름으로 원을 반드시 덮는다. 상자가 원보다 작으면 격자선 너머의 회원이 빠진다(#774)
- 저장소가 한 행씩(스트리밍) 넘기는 접속 위치는 격자에만 넣는다. 메모리에는 한 벌만 둔다. 회원 ID 로 프로필을 찾아 센다. 메모리는 어림으로 (회원, 위치) 행마다 약 50B 를 쓴다(#774)

## 5. 모듈 연결

| 방향 | 대상 도메인 | 인터페이스 | 시점 |
|---|---|---|---|
| 읽기 | member | `MemberQueryService.findById` | 피드 요청에서 서버 메모리에 그 회원이 없을 때 1번(7장 "피드의 나머지 읽기를 어디서 하나") |
| 읽기 | campaign | `CampaignQueryService.findServableOn`, `findAllById` | 00:00 적재 대상 조회와 적재 직후 재조회에 1번씩 호출한다(#582). 재조회는 이번 적재가 넣은 캠페인과 기존 당일 광고 후보를 함께 읽는다(#782) |
| 읽기 | campaign | `CampaignQueryService.findAllById` | 찜 요청(가게 상세 찜, 스와이프 WISH)마다 1번. 찜을 넣은 뒤 캠페인이 `ENDED` 면 그 캠페인에서 종료 표시가 없는 찜에 `statusChangedAt` 으로 종료를 표시한다. 종료 이벤트는 다시 오지 않아서다(#780) |
| 읽기 | store | `StoreQueryService.findAdCandidatesByStoreIds`, `findMenusByIdIn` | 00:00 후보 적재 때 호출한다. 가게는 계약 상수 `MAX_AD_CANDIDATE_STORE_IDS` 단위로 나눠 부른다(#582) |
| 읽기 | billing | `BudgetQueryService.getProgress` | 00:00 적재 끝과 1시간마다 당일 광고 후보 전부로 1번 호출한다. 5000개를 넘으면 나눠 부른다. 피드 요청은 부르지 않는다(#837) |
| 쓰기 | campaign | `StoreAudienceUpdater.overwrite` | 00:00 묶음 90 에서 계약의 `MAX_CELLS`(1,000칸) 안에서 가게 단위로(960칸씩). 가게 하나의 칸을 두 호출로 나누지 않아 실패하면 가게 단위로 오늘 값과 전날 값이 갈린다(#774). 호출마다 캠페인의 트랜잭션이다. 캠페인이 광고 서빙을 조회하면 순환이 생겨 광고 서빙이 넣어 준다(FR-042, #592) |
| 읽기 | member | `MemberQueryService.findAllById` | 00:00 대상 인원 집계에서 최근 7일 접속 회원을 1,000명씩. 성별과 연령대만 쓴다(#592) |
| 쓰기 | billing | `PointDeductor.deductAll` | 릴레이가 1초마다 커밋된 유효 노출을 계약의 `MAX_BATCH_SIZE`(1,000건)씩 묶어 트랜잭션 밖에서 부른다. 무효 노출과 쿠폰 소진 뒤의 노출은 넘기지 않는다 |
| 받기 | campaign | `CampaignStatusChangedEvent` | 캠페인이 낮에 멈추거나 재개될 때마다. 발행자와 같은 트랜잭션에서 당일 광고 후보의 `campaign_state` 를 바꾼다(아키텍처 설계 2.4, #565) |
| 받기 | campaign | `CampaignEndedEvent` | 캠페인이 끝날 때 1번. 발행자와 같은 트랜잭션에서 그 캠페인의 찜을 종료로 표시한다(아키텍처 설계 2.4, #553) |
| 받기 | billing | `RechargeReservedEvent` | 충전 재예약으로 캠페인의 그날 예약액이 늘 때마다. 발행자와 같은 트랜잭션에서 그 캠페인의 당일 광고 후보 하나에 이벤트가 실은 예약액과 단가를 둔다. 정산을 다시 읽지 않는다. 소진 해시의 예약액은 커밋 뒤에야 바뀌어서다(아키텍처 설계 2.4, #1540) |
| 공개 | analytics 가 부른다 | `AdservingStatsQueryService` | 분석의 일별 집계 배치가 영업일마다 부른다. 읽기 전용 트랜잭션에서 묶은 건수와 회원 ID 만 돌려준다. 귀속은 3장 "집계 조회의 귀속" 을 따른다 |

- `getProgress` 에는 당일 광고 후보 전부를 넘긴다. 돌려준 예약액과 단가만 쓰고 소진액은 쓰지 않는다. 결과에 없는 캠페인은 그날 계획이 없어 예약액과 단가를 모두 0 으로 둔다.
- 정산에 넘기는 영업일은 노출을 받은 날이다(`PointDeductor` 계약, #497). 판정, 소진 확인, 카운터가 같은 날을 보도록 `ImpressionService` 는 받은 날을 한 번만 구해 `business_date` 로 저장한다. 릴레이는 그 값을 넘긴다. 내려준 날로 넘기면 23:59 에 내려준 카드의 00:10 노출이 00:00 에 해제가 끝난 전날 예산에 과금된다.
- 유효 노출의 과금 판정은 `adserving_impression_billing_total`(꼬리표 `status`)로 센다(#1273). 정산이 돌려준 판정 다섯은 릴레이가 모두 표시한 청크에서만 센다. 정산에 넘기지 않는 쿠폰 소진 뒤 노출은 노출 저장 워커가 새로 저장한 것만 `NOT_BILLED_SOLD_OUT` 으로 센다. 여섯 값 모두 기동 때 0 으로 둔다.
  - 두 배치 서버의 청크가 겹치면 이 서버가 표시한 노출을 가릴 수 없다. 해당 청크의 판정은 세지 않는다. 그래서 판정별 합은 겹침이 없으면 `deduction_result` 의 판정별 건수와 소진 노출 수의 합과 같고 겹치면 그보다 적다. 같은 노출을 두 번 세지는 않는다. 정확히 세려면 표시 전에 행을 잠가 읽어야 한다. 이 지표는 과금 정합성과 관계없는 관측이라 잠가 읽는 쿼리를 더하지 않았다.
- 무효 노출은 정산에 넘기지 않아 과금 판정에 없다. `adserving_impression_invalid_total`(꼬리표 `reason`)로 따로 센다(#1512). 노출 저장 워커는 커밋한 뒤 새로 저장한 노출만 센다. 다시 온 노출과 저장하지 못한 노출은 집계에서 빠진다. `reason` 은 `impression_log.invalid_reason` 의 두 값이고 둘 다 기동 때 0 으로 둔다.
- 그날 예산 계획이 없는 캠페인의 노출은 정산이 `NOT_BILLED_NO_PLAN` 으로 돌려준다. 00:00 묶음이 아직 계획을 만들지 않았거나 전날 집행이 끝난 캠페인에서 발생한다. serve 기록 TTL 때문에 자정 직후 30분 안에서만 생긴다.
- 예약액은 00:00 예약과 충전 재예약 때만 바뀐다. 충전 재예약은 정산의 `RechargeReservedEvent` 로 바로 반영한다. 1시간마다의 갱신은 DB 를 직접 고친 경우처럼 이벤트 없이 바뀐 값만 메운다. 10분마다 후보 전부를 다시 쓰던 갱신이 노출 릴레이와 DB 를 다퉈 발행 지연이 튀었다. 그래서 주기를 1시간으로 늘렸다([micro DB 노출 유입 한계 시험](../billing/loadtest/micro_DB_노출_유입_한계_시험_결과.md), #837, #1540 에서 정했다).
- 후보의 예약액은 더 작은 값으로 줄이지 않는다. 갱신이 정산을 읽은 뒤 재예약이 커밋되면 앞서 읽은 값은 낡는다. 그 값이 재예약한 값을 덮으면 다음 갱신까지 1시간 동안 그 캠페인이 노출 상한에 걸린다. 정산도 하루 안에 예약액을 늘리기만 해서(D-4) 이 규칙으로 놓치는 값이 없다. 갱신 내내 후보 행을 잠그면 노출 릴레이와 다툰다. 잠금은 두지 않았다(#1540).
- 메뉴 조회는 [store 조회 계약](../store/store-query-contract.md#메뉴-조회-결과-788)의 정상 메뉴 목록으로 메뉴명을 연결한다(#788). 데이터 오류 메뉴(`invalidMenuIds`)의 캠페인만 제외한다. 메뉴가 없는 경우와 구분해 `menu_invalid` 로 센다. 캠페인과 메뉴 ID 는 `ADSERVING_CANDIDATE_MENU_INVALID` 로 남긴다(#779). CDN 설정 오류와 DB 장애는 후보 제외로 바꾸지 않고 적재를 실패시킨다.

## 6. 구조와 동작 그림

### 모듈 구조

```mermaid
flowchart LR
    REQ(["요청<br/>feed, feed-filter, swipes"]) --> FEED
    REQ2(["요청<br/>impressions"]) --> IMP
    REQ3(["요청<br/>wishlist"]) --> WISH
    CP([coupon]) --> WISH
    CP --> ENG
    EVT(["이벤트<br/>CampaignStatusChanged, RechargeReserved"]) --> ENG
    EVT2(["이벤트<br/>CampaignEnded"]) --> WISH
    SCH([스케줄]) --> ENG & FEED & WISH & IMP

    subgraph adserving["adserving 모듈"]
        direction LR
        FEED["feed/<br/>FeedService, SwipeService"]
        IMP["impression/<br/>ImpressionService, ImpressionDispatchService"]
        WISH["wishlist/<br/>WishlistService"]
        ENG["engine/<br/>CandidateCache, FeedAssembler"]
        EXC[("exclusion/<br/>ExclusionRepository, Valkey")]
        FV[("feed/repository, Valkey<br/>요청 제한, 내려준 횟수, 피드 상태, serve 기록, 유효 노출 수")]
        CN[("CandidateChangeNotifier<br/>Valkey pub/sub")]
        DB[(MySQL)]

        FEED --> ENG
        IMP --> ENG
        WISH --> ENG
        FEED --> EXC
        WISH --> EXC
        FEED --> WISH
        FEED --> FV
        IMP --> FV
        ENG -->|변경 알림 보내기| CN
        CN -->|받기| ENG
        FEED -->|serve_log, feed_visit_daily, swipe_log, feed_filter| DB
        IMP -->|impression_log, 보관 기간 삭제| DB
        WISH -->|wishlist| DB
        ENG -->|ad_candidate| DB
    end

    FEED --> MQ["member.contract<br/>MemberQueryService"]
    ENG --> BQ["billing.contract<br/>BudgetQueryService"]
    IMP --> PD["billing.contract<br/>PointDeductor"]

    classDef out fill:#f5f5f5,stroke:#999,stroke-dasharray:4 3
    class MQ,BQ,PD,CP out
```

- 화살표는 `feed`, `impression`, `wishlist` 에서 `engine` 으로, `feed` 와 `wishlist` 에서 `exclusion` 으로, `impression` 에서 `feed` 로, `feed` 에서 `wishlist` 로만 간다. 반대 방향은 없다.
- 입구 넷은 2장의 입구 표에 있다.

### 상태 변경

당일 광고 후보의 `campaign_state` 는 캠페인의 통보로만 바뀐다. 이 도메인이 스스로 전이시키지 않는다.

| 통보 | 바뀌는 상태 | 조건 |
|---|---|---|
| `CampaignStatusChangedEvent(servable=false)` | `PAUSED` | 그 영업일, 그 캠페인의 행이고 `changedAt` 이 `state_changed_at` 보다 늦다 |
| `CampaignStatusChangedEvent(servable=true)` | `SERVABLE` | 같다 |

- 낮에 끝난 캠페인도 `PAUSED` 로 둔다. 이벤트는 서빙 가능 여부만 싣는다. 피드에서 빠지는 결과는 같고 다음 날 후보에도 들지 않는다. `ENDED` 는 쓰지 않는다(#565 에서 정했다)
- 소진(`sold_out_at`)은 상태와 따로 본다. 소진된 후보는 `SERVABLE` 로 돌아와도 피드에 나오지 않는다
- 늦은 통보만 반영한다. 그래서 같은 통보가 다시 오거나 순서가 바뀌어도 결과는 같다(아키텍처 설계 2.4)

### 주요 흐름

피드 서빙, 노출 수집, 노출 릴레이, 스와이프를 그림으로 설명한다. 다른 도메인은 같은 프로세스에서 호출한다. 가게 상세 찜과 찜 삭제는 실패 순서만 정리한다.

- **가게 상세 찜:** 찜을 넣은 뒤 당일 이력에 넣는다. 찜 넣기가 실패하면 당일 이력에 넣지 않는다. 당일 이력에 넣지 못해도 찜은 남는다. 다시 찜하면 `200` 으로 응답하고 당일 이력에 넣어 둘이 맞춰진다.
- **찜 삭제:** 찜 행을 지운 뒤 당일 이력에 넣는다. 행을 지우지 못하면 당일 이력에 넣지 않는다. 지우지 못한 찜을 그날 피드에서 빼지 않으려는 것이다(#547). 당일 이력에 넣지 못하면 다시 지울 때 찜이 없어도 넣는다.
- 두 흐름 모두 당일 이력에 넣지 못한 건을 `adserving_cache_bypass_total`(`use=exclusion`) 로 센다.

**피드 서빙.** 트랜잭션은 없고 DB 조회는 각각 따로 끝난다.

```mermaid
sequenceDiagram
    participant C as FeedController
    participant S as FeedService
    participant M as MemberInfoCache
    participant K as CandidateCache
    participant V as Valkey
    participant DB as MySQL
    participant W as ServeLogBuffer
    C->>S: getFeed(memberId, 위치)
    S->>M: 1. 회원 [서버 메모리. 없거나 30초가 지났으면 MemberQueryService.findById]
    Note over S: 온보딩 전 403, 위치 없음 422
    S->>V: 2. 요청 시각 넣기(Lua)
    Note over S: 6회 넘음 429 + Retry-After
    S->>K: 3. 그날 SERVABLE 후보(사각 범위) [서버 메모리. 5초가 지났으면 DB 에서 다시 읽기]
    S->>V: 4. 하루 횟수, 세션, 당일 이력, 유효 노출 수, 필터, 30일 찜 [FeedStateRepository.read, 파이프라인 하나]
    S->>DB: 5. 필터, 30일 찜 [4 에 캐시가 없을 때만 읽기]
    S->>V: 6. 5 에서 읽은 필터와 30일 찜을 캐시에 쓰기
    Note over S: 7. 후보의 예약액과 단가로 계획 소진액 계산(정산을 부르지 않는다)
    Note over S: FeedAssembler 로 10장
    S->>V: 8. 내려준 캠페인 올리기(Lua)
    S->>V: 9. serve 기록 쓰기(파이프라인)
    S->>W: 10. 서빙 로그와 접속 위치 넣기
    S-->>C: 응답
    W->>DB: 11. 묶어서 INSERT IGNORE [응답 뒤, 묶음마다 하나]
```

| 실패 지점 | 남는 상태 | 다시 요청하면 |
|---|---|---|
| 1, 3, 5 | 아무것도 남지 않는다. `500` 이다. 3 에서 다시 읽지 못하면 이전 후보를 쓴다. 3 은 그날 후보를 처음 읽을 때만 실패한다. 2 를 지났으면 요청 횟수에는 들어갔다 | 새로 처리한다 |
| 2, 4 | Valkey 가 멈추면 그 규칙만 빼고 계속한다. 4 는 다섯 모두 우회값을 쓰고 필터와 30일 찜은 DB 에서 읽는다. 남는 것이 없다 | 새로 처리한다 |
| 6 | 캐시를 쓰지 못해도 계속한다. 남는 것이 없다 | 다시 DB 에서 읽는다 |
| 8 | 내려준 횟수가 오르지 않아 다음 요청에서 같은 카드가 더 나올 수 있다 | 새 카드가 나간다 |
| 10 | 대기열이 차면 그 피드의 서빙 로그와 접속 위치가 빠진다 | 새 피드는 새로 넣는다 |
| 11 | 그 묶음의 서빙 로그와 접속 위치가 빠진다 | 해당 없음. 응답 뒤라 클라이언트는 모른다 |

**노출 수집.** 과금에 쓰이는 흐름이다. 요청에서는 판정만 한다. 큐는 응답 뒤 노출을 묶어 저장한다(노출 수집 v3, [노출 수집 v3 설계](./impression/adserving-impression-v3-design.md)). 정산은 부르지 않는다. 커밋된 유효 노출은 아래 릴레이가 정산에 넘긴다.

```mermaid
sequenceDiagram
    participant C as ImpressionController
    participant S as ImpressionService
    participant Q as ImpressionWriteBuffer
    participant DB as MySQL
    participant V as Valkey
    C->>S: record(memberId, 요청)
    S->>V: 2. serve 기록 읽기
    Note over S: 없으면 EXPIRED_OR_UNKNOWN, 다른 사용자면 NOT_OWNER
    Note over S: 3. 당일 광고 후보의 쿠폰 소진 여부(서버 메모리, #1042)
    S->>Q: 4. 큐에 넣는다. 차 있으면 100ms 기다린 뒤 버리고 센다
    S-->>C: 202
    Note over Q: 500건이 차거나 200ms 가 지나면
    Note over Q,DB: 트랜잭션 시작
    Q->>DB: 5. INSERT IGNORE 묶음. 넘길 유효 노출만 dispatched_at 을 비운다
    Q->>DB: 6. 그 키들의 created_at 으로 새로 들어간 행을 가린다
    Note over Q,DB: 커밋
    Q->>V: 7. 새로 들어간 유효 노출이면 카운터 올리기 [커밋 뒤]
```

| 실패 지점 | 남는 상태 | 다시 요청하면 |
|---|---|---|
| 3 | 아무것도 남지 않는다. `500` 이다. 당일 광고 후보를 메모리에 처음 채우다 DB 가 멈출 때만 실패한다 | 클라이언트가 1회 재시도하면 새로 처리한다 |
| 4 | 큐가 100ms 넘게 차 있으면 버린다. 응답은 `202` 다 | 클라이언트는 응답을 쓰지 않아 다시 보내지 않는다 |
| 5, 6 | 묶음이 롤백된다. 같은 묶음을 지수 백오프와 Full Jitter 로 10번까지 다시 쓴다. 그래도 실패하거나 서버가 종료 중이면 버리고 쓰지 못한 행으로 센다 | 저장 전이면 다시 판정해 큐에 넣는다. 같은 키는 하나만 저장된다 |
| 응답 뒤 서버가 강제로 종료됨 | 큐에 있던 노출이 빠진다. 유실 목표 1% 안에 둔다 | 클라이언트는 다시 보내지 않는다 |

**노출 릴레이.** 배치 서버에서 1초마다 돈다. 정산은 트랜잭션 안에서 호출하면 거절한다. 그래서 릴레이는 점유를 얻은 뒤 결과를 적기 전에 정산을 트랜잭션 밖에서 부른다.

```mermaid
sequenceDiagram
    participant J as ImpressionDispatchJob
    participant S as ImpressionDispatchService
    participant V as Valkey
    participant DB as MySQL
    participant P as PointDeductor
    J->>S: dispatchPending() [1초마다]
    S->>V: 1. 점유(30초). 다른 서버가 점유 중이면 끝낸다
    S->>DB: 2. dispatched_at 이 빈 어제 이후 유효 노출 1,000건(시도 10회 아래, 다시 넘길 시각이 지난 것)
    S->>P: 3. deductAll [트랜잭션 밖, 점주마다 정산의 트랜잭션]
    Note over S,DB: 트랜잭션 시작
    S->>DB: 4. 판정이 커밋된 노출은 dispatched_at, 실패한 노출은 시도 횟수 +1 과 다시 넘길 시각
    Note over S,DB: 커밋
    Note over S: 5. 1,000건이었고 실패가 없으면 점유를 연장하고 2 부터 다시
    S->>V: 6. 점유를 푼다
```

| 실패 지점 | 남는 상태 | 다음 주기 |
|---|---|---|
| 1 | Valkey 가 멈췄으면 이번 회차를 건너뛴다. 정산의 소진 카운터도 Valkey 에 있어 어차피 차감할 수 없다 | 다시 점유를 시도한다 |
| 3 | 정산이 예외를 던지면(정산의 DB 나 Valkey 장애) 아무것도 적지 않는다. 예외 전에 커밋된 점주 묶음의 판정은 정산에 남는다 | 같은 묶음을 다시 넘긴다. 정산이 커밋된 노출은 처음 판정을 돌려준다 |
| 3과 4 사이, 4 | 정산은 커밋됐다. 노출 행에는 결과를 적지 못했다 | 같은 묶음을 다시 넘긴다. 정산이 처음 판정을 돌려줘 과금은 한 번이다 |

**스와이프.** 찜 목록과 피드의 스와이프 기록을 쓰기마다 따로 커밋하고 쓰는 순서로 맞춘다.

```mermaid
sequenceDiagram
    participant C as SwipeController
    participant S as SwipeService
    participant DB as MySQL
    participant V as Valkey
    C->>S: swipe(memberId, 요청)
    S->>DB: 1. 같은 (serveId, 사용자) 의 스와이프가 있나
    Note over S: 있으면 applied false
    S->>DB: 2. 당일 광고 후보의 그 캠페인 행 [없으면 404]
    S->>DB: 3. WISH 면 찜 INSERT IGNORE [커밋]
    S->>DB: 4. 스와이프 INSERT IGNORE [커밋]
    Note over S: 0행이면 applied false
    S->>V: 5. 당일 이력에 넣기 [4 의 커밋 뒤]
    S-->>C: 200 applied
```

| 실패 지점 | 남는 상태 | 다시 요청하면 |
|---|---|---|
| 1, 2 | 아무것도 남지 않는다. `500` 이다 | 새로 처리한다 |
| 3 | 찜 넣기에서 실패하면 아무것도 남지 않는다. `500` 이다 | 새로 처리한다 |
| 4 | 찜만 남고 스와이프 기록이 없다. `500` 이다 | 기존 찜은 건너뛴다. 스와이프만 기록해 상태를 맞추고 `applied: true` 를 돌려준다 |
| 5 | 찜과 스와이프는 남았고 당일 이력만 빠진다. 그날 그 카드가 다시 보일 수 있다 | 스와이프가 이미 기록돼 `applied: false` 를 돌려준다. 당일 이력은 다시 넣지 않는다 |

## 7. 트랜잭션과 동시성

| 흐름 | 한 트랜잭션에 묶는 것 | 트랜잭션 밖 |
|---|---|---|
| 피드 서빙 | 없다. DB 조회는 각각 끝난다 | Valkey 호출, 서빙 로그와 접속 위치 쓰기 |
| 노출 수집 | 없다. 요청은 읽기만 한다 | serve 기록 읽기, 큐에 넣기 |
| 노출 묶음 저장 | 묶음의 `impression_log` 저장, 새로 들어간 행 가리기 | 커밋 뒤의 유효 노출 수 카운터, 정산 차감(릴레이) |
| 노출 릴레이 | 결과 적기(넘긴 시각, 시도 횟수) | Valkey 점유, 넘길 노출 읽기, `deductAll`(점주마다 정산의 트랜잭션) |
| 스와이프 | 없다. 찜과 스와이프 기록이 각자 커밋된다 | 당일 이력(Valkey) |
| 필터 조회 | 없다. 두 조회는 각각 끝난다 | 없음 |
| 가게 상세 찜 | 없다. 찜 넣기가 혼자 커밋된다 | 당일 이력(Valkey) |
| 찜 삭제 | 찜 행 지우기 하나(저장소 메서드의 트랜잭션) | 당일 이력(Valkey) |
| 필터 저장 | `feed_filter` 의 넣기 또는 바꾸기, `feed_filter_category` 의 지우기와 다시 넣기, 저장한 필터 다시 읽기 | 없음 |
| 쿠폰의 찜 조회 | 없다. 읽기 하나가 혼자 끝난다 | 없음 |
| 캠페인 상태 변경 | campaign 의 상태 전이 트랜잭션에 참여해 당일 광고 후보의 상태 UPDATE 를 한다. 반영이 실패하면 전이도 되돌아간다 | 없음 |
| 캠페인 종료 | campaign 의 종료 트랜잭션에 참여해 찜의 종료 표시 UPDATE 를 한다. 표시가 실패하면 종료도 되돌아간다 | 없음 |
| 끝난 찜 정리 | 기준 시각 전에 끝난 찜을 지우는 DELETE 하나(저장소 메서드의 트랜잭션) | 없음 |
| 대상 인원 집계 | 광고 서빙 쪽 쓰기는 없다. 캠페인에 넘기는 호출마다 캠페인의 트랜잭션이 따로 돈다. 그래서 도중에 실패하면 앞서 넘긴 가게만 오늘 값으로 남는다 | 없음 |
| 보관 기간 삭제 | 1,000행을 지우는 DELETE 하나마다 따로 커밋한다. 큰 테이블의 락과 복제 지연을 짧게 둔다 | 없음 |
| 후보 적재 | 당일 광고 후보 upsert 와 7일 지난 행 지우기를 한 트랜잭션으로 한다. 실패하면 아무것도 남지 않고 그 단계만 다시 돈다 | 없음 |
| 늦게 커밋된 이전 적재 | 이어받기 뒤 이전 서버가 끝까지 돌아 늦게 커밋할 수 있다. 원천을 읽은 시각(`snapshot_read_at`, V4)이 저장된 값보다 늦거나 같을 때만 스냅샷 값을 바꾼다. 그래서 먼저 읽은 적재가 나중에 읽은 값을 되돌리지 않는다. 서빙 상태와 소진 시각은 이 시각과 따로 지킨다(#582) | 없음 |
| 적재 직후 재조회 | 적재가 커밋된 뒤 새 트랜잭션에서 캠페인을 다시 읽고 늦은 전이만 상태를 바꾼다. 같은 트랜잭션이면 반복 읽기의 스냅샷 때문에 적재 중의 커밋이 보이지 않는다. 이번 적재가 넣지 않은 그날 행도 본다. 앞 실행이 행을 넣은 뒤 재조회 전에 멈출 수 있기 때문이다. 그사이 끝나거나 멈춘 캠페인은 다시 돈 적재의 대상에 없다(#782) | 없음 |
| 쿠폰의 소진 반영 | `ad_candidate` 갱신과 0행일 때의 후보 확인. 쿠폰 발급이 커밋된 뒤 트랜잭션 밖에서 불려 발급과 묶이지 않는다(#163) | 없음 |

**결정: 서빙 로그와 접속 위치를 무엇으로 미루나** (#315 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 요청 안에서 바로 쓴다 | 더 둘 것이 없다 | 피드 1회마다 카드 10장의 기록을 쓰느라 응답이 늦어진다. DB 쓰기가 실패하면 피드까지 실패한다 |
| B. 서버마다 크기가 정해진 대기열과 작업자 하나 | 응답은 쓰기를 기다리지 않는다. 작업자가 기록을 묶어 쓴다 | 프로세스가 죽거나 대기열이 차거나 쓰기가 실패하면 빠진다 |
| C. 같은 트랜잭션에 적고 폴러가 집어 올린다 | 빠지지 않는다 | 피드 서빙에 쓰기 트랜잭션이 생겨 A 의 지연이 그대로 남는다 |

B 를 고른다. 서빙 로그는 판정과 과금에 쓰이지 않고 유실을 1% 미만까지 허용한다(`feed-api-design.md` 유실 목표).
대기열은 서버마다 피드 5,000건이다. 피드 요청 목표의 상한(초당 50건, [시스템 설계](../시스템_설계.md) 5.1)이 서버 한 대에 모두 와도 100초 분량이다. 한 번에 피드 50건씩 JDBC 배치 INSERT 로 쓴다.
대기열이 차면 기다리지 않고 버린다. 대기열 크기 5,000건과 묶음 50건은 근거 없이 정한 값(등급 C)이라 부하 시험에서 바꾼다.
서버가 내려갈 때는 웹 서버가 요청을 다 받은 뒤(`SmartLifecycle` 단계 0) `ServeLogBuffer` 가 멈추고 대기열에 남은 것을 비운다. 작업 스레드는 interrupt 하지 않는다. 커넥션을 기다리다 쓰기에 실패하면 그 묶음은 이미 대기열에서 빠져 종료 때도 비울 수 없기 때문이다(#783). 작업 스레드는 대기(200ms)가 끝나면 쓰던 묶음을 마치고 나온다.

**결정: 당일 광고 후보를 어디서 읽나** (#1042)

부하 시험(노출 수집 v1)에서 DB 커넥션 풀이 바닥났다. 피드는 요청마다 당일 광고 후보를 범위 조회로 읽고 노출은 요청마다 쿠폰 소진을 읽었다.

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 서버 메모리에 두고 5초마다 통째로 다시 읽는다 | 코드가 가장 적다 | 변경 반영은 늘 최대 5초 늦다. 쿠폰 소진 뒤 5초 동안 받은 노출이 과금될 수 있다 |
| B. A 에 더해 바꾼 서버만 바로 반영한다 | 바꾼 서버는 바로 맞다 | 나머지 서버는 여전히 최대 5초 늦다 |
| C. 바꾼 서버가 커밋 뒤 Valkey 로 알리고 모든 서버가 그 후보를 다시 읽는다. A 를 안전망으로 둔다 | 보통 수 ms 안에 모든 서버가 맞다 | 발행과 구독이 필요하다. 구독자가 연결돼 있지 않으면 알림이 사라져 A 가 메운다 |

C 를 고른다. 노출의 쿠폰 소진도 메모리에서 읽는다. 드물게 알림을 놓친 경우에만 소진 뒤 최대 5초 동안의 노출이 과금될 수 있다. 이때 과금되는 노출도 실제로 보인 카드의 노출이다.
알리는 곳은 소진 반영, 상태 반영(후보 하나), 충전 재예약 반영(후보 하나), 적재와 재조회, 예산 갱신(그날 전체)이다. API 서버는 스케줄러를 켜지 않는다. 그래서 5초 안전망은 주기 작업 대신 후보를 읽을 때 5초가 지났으면 다시 읽는다.

**결정: 피드의 나머지 읽기를 어디서 하나** (#1042)

| 읽기 | 고른 것 | 잃는 것 |
|---|---|---|
| 회원 조회 | 서버 메모리에 30초 둔다. 온보딩 미완료와 없는 회원은 두지 않는다 | 위치와 노출 대상의 변경이 최대 30초 늦다. 피드는 보통 현재 좌표를 함께 보낸다 |
| 필터와 30일 찜 | 읽은 결과를 Valkey 에 캐시하고 바뀌면 지운다. 원본은 DB 다 | 첫 피드는 DB 를 읽는다. 지우지 못하면(Valkey 장애) 만료까지 낡을 수 있다. 30일 찜은 업종 선호도에만 쓴다. 값이 낡아도 카드 순서가 조금 바뀔 뿐이다 |
| 배정 전 Valkey 읽기 다섯 | 파이프라인 하나로 묶는다. 실패하면 다섯 모두 우회값을 쓴다 | 한 명령만 실패해도 다섯이 함께 우회한다. Valkey 실패는 대개 연결 단위라 달라지는 일이 드물다 |

Valkey 를 원본처럼 쓰는 안(필터 저장과 찜 때 Valkey 도 쓰고 30일 찜을 날짜별 카운터로 센다)은 DB 를 전혀 읽지 않는다. 그러나 두 곳의 값이 어긋날 수 있고 비었을 때 다시 채울 방법도 따로 필요하다. 그래서 이 안을 고르지 않았다.

**결정: 피드의 Valkey 읽기와 쓰기를 파이프라인으로 둘지 Lua 로 바꿀지** (#1107)

피드는 요청마다 파이프라인을 두 번 쓴다(배정 전 읽기 다섯, serve 기록). 파이프라인은 응답을 모으는 동안 연결 상태를 붙잡아 공유 연결에서 돌릴 수 없다. 그래서 앱 공통 Lettuce 연결 풀에서 전용 연결을 빌린다. 파이프라인은 명령을 묶어 보낼 뿐 한 덩어리로 실행하지 않는다. 그래서 Valkey 안에서는 다른 클라이언트의 명령이 사이에 낄 수 있다. 풀 크기와 대기 시간, 값을 정한 이유와 한계는 `application.yml` 의 `spring.data.redis` 주석에 있다.

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 파이프라인으로 두고 연결 풀의 연결을 빌린다 | 왕복이 1번이다. 다른 종류의 키 다섯을 자바 코드로 읽어 읽기 쉽다 | 풀이 바닥나면 기다리다 실패해 우회로 간다([장애 처리 설계](./adserving_장애_처리_설계.md)의 캐시 점검) |
| B. Lua 스크립트로 바꾼다 | 왕복이 1번이고 공유 연결로 보내 전용 연결이 필요 없다 | 스크립트가 끝날 때까지 Valkey 의 단일 스레드를 차지한다. 클러스터로 나누면 한 스크립트의 키가 모두 같은 해시 슬롯에 있어야 한다. 배정 전에 읽는 다섯 키는 종류가 다르고 원자성도 필요 없다. 그래서 Lua 로 바꿔도 전용 연결 하나를 아낄 뿐이다 |

A 를 고른다. 원자성이 필요한 곳(요청 제한, 유효 노출 수 카운터)은 Lua 로 둔다.

**결정: 유효 노출 수 카운터를 언제 올리나** (#323)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 트랜잭션 안에서 올린다 | 코드가 단순하다 | 롤백된 노출까지 세어 상한이 이르게 걸린다. Valkey 는 롤백되지 않는다 |
| B. 커밋 뒤에 올린다 | 커밋된 노출만 센다 | 커밋과 올리기 사이에 프로세스가 죽거나 Valkey 가 멈추면 빠진다 |
| C. 같은 트랜잭션에 올릴 일을 적고 폴러가 올린다 | 빠지지 않는다 | 테이블과 폴러가 늘고 상한이 늦게 걸린다 |

B 를 고른다. 카운터에서 빠진 만큼 상한이 늦게 걸릴 뿐이다. 상한을 넘긴 노출은 정산이 과금하지 않는다.
카운터가 원본과 어긋나면 사람이 `impression_log` 의 유효 노출로 다시 센다.

**결정: 찜과 스와이프 기록을 어떻게 함께 맞추나** (#379)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 한 트랜잭션에 묶는다 | 둘이 늘 함께 남는다 | 구조와 동작 설계 가이드 2장이 막는다. 찜 목록은 캠페인이 끝날 때까지 남고 스와이프는 하루 단위다. 두 애그리거트의 수명이 다르다 |
| B. 스와이프를 먼저, 찜을 나중에 쓴다 | 스와이프가 먼저 확정된다 | 찜이 실패하면 재시도가 `applied: false` 로 끝나 찜이 빠진 채 남는다 |
| C. 찜을 먼저, 스와이프를 나중에 쓴다 | 스와이프가 실패해도 재시도 때 기존 찜을 건너뛴다. 스와이프만 기록해 상태를 맞춘다 | 스와이프가 끝내 실패하면 찜만 남는다 |

C 를 고른다. 찜을 쓰기 전에 이미 넘긴 카드를 거른다. 먼저 패스한 카드를 찜으로 다시 보내도 찜에 들어가지 않는다.

| 상황 | 확인한 것 |
|---|---|
| 같은 회원의 요청이 동시에 옴 | 요청 제한은 한 Lua 스크립트로 세고 넣어 함께 들어오지 않는다. 하루 횟수는 후보를 고르기 전에 읽고 고른 뒤 올린다. 그래서 동시에 온 두 요청이 같은 캠페인을 함께 내려줄 수 있다. 같은 사용자의 동시 요청은 60초 6회 제한 안에서만 생겨 받아들였다 |
| 같은 노출이 다시 옴 | (serveId, 사용자) 가 멱등 키다. 요청은 저장된 노출을 확인하지 않고 늘 다시 판정해 큐에 넣는다(#1044). 묶음 저장은 `INSERT IGNORE` 로 한 건만 넣는다. 넣은 뒤 같은 트랜잭션에서 `created_at` 이 노출을 받은 시각과 같은 행만 새로 들어간 것으로 가린다. 같은 묶음에 같은 키가 둘이면 처음 것만 센다. 카운터는 새로 들어간 노출에서만 한 번 오른다. 정산도 같은 serveId 의 두 번째 차감을 첫 판정으로 돌려준다 |
| 같은 카드를 다시 넘김 | (serveId, 사용자) 가 멱등 키다. 먼저 읽어 있으면 `applied: false` 다. 동시에 두 건이 오면 `INSERT IGNORE` 가 한 건만 넣고 늦은 쪽은 `applied: false` 를 돌려준다. 당일 이력에 다시 넣지 않는다. 찜은 같은 캠페인에 한 건뿐이라 두 요청이 함께 넣어도 하나만 남는다. WISH 와 PASS 가 함께 오면 기록을 넣지 못한 WISH 가 자신이 새로 넣은 찜을 지운다. 그대로 두면 패스한 카드가 찜에 남는다(#783). 찜을 넣은 뒤 같은 사용자의 찜 삭제가 먼저 커밋되면 찜 id 없이 이어 간다 |
| 같은 캠페인을 가게 상세에서 다시 찜함 | (사용자, 캠페인) 이 멱등 키다(`uk_wishlist_member_campaign`). 동시에 두 건이 오면 `INSERT IGNORE` 가 한 건만 넣는다. 한쪽은 `201`, 다른 쪽은 `200` 을 받는다. 두 요청 모두 당일 이력에 넣는다. 집합이라 하나만 남는다. 둘 다 같은 행을 다시 읽어 처음 찜한 시각을 돌려준다. 넣은 뒤 같은 사용자의 찜 삭제가 먼저 커밋돼 읽을 행이 없으면 넣은 값과 지금 시각으로 답한다. 찜과 삭제가 순서대로 끝난 경우라 `500` 을 돌려주지 않는다(#783) |
| 같은 회원의 필터 저장이 동시에 옴 | 첫 `INSERT ... ON DUPLICATE KEY UPDATE` 가 회원의 `feed_filter` 행을 잠근다. 뒤 요청은 앞 요청의 커밋까지 기다린 뒤 업종을 지우고 다시 넣는다. 처음 저장이 둘 와도 `uk_feed_filter_member` 충돌 없이 한쪽이 넣고 다른 쪽이 바꾼다. 나중에 커밋한 필터가 남는다 |
| 같은 필터 저장이 다시 옴 | 통째로 바꾸므로 멱등 키 없이 결과가 같다 |
| 같은 소진 통보가 다시 옴 | `sold_out_at IS NULL` 인 행만 바꿔 처음 소진 시각이 남는다. 동시에 두 통보가 오면 행 잠금으로 한쪽만 바꾸고 다른 쪽은 0행이다. 쿠폰은 재고 소진으로 발급을 거절할 때마다 소진 통보를 다시 보내 복구한다. 이 복구는 처음 소진 시각이 남는 이 동작에 기댄다 |
| 같은 피드 요청이 다시 옴 | 멱등 키가 없다. 다시 오면 요청 횟수와 내려준 횟수에 한 번 더 반영한다. 새 serveId 로 새 카드를 내려준다. `serve_log` 와 `feed_visit_daily` 는 `INSERT IGNORE` 라 같은 키가 두 번 써져도 한 행이다 |
| 여러 회원이 같은 자원에 씀 | 노출 상한은 읽기만 하고 판정 시점의 수로 거른다. 여러 피드가 동시에 같은 캠페인을 내려 상한을 조금 넘길 수 있다. 넘긴 노출은 정산이 과금하지 않는다 |
| 이벤트가 늦거나 순서가 바뀜 | 해당 없음 |

- 영업일은 `FeedService` 와 `ImpressionService` 가 `Clock`(Asia/Seoul)으로 판단한다. 서빙 시간대는 없다(#500). 노출의 영업일은 받은 시각의 날짜다.
- 요청 제한의 지금 시각과 하루 해시의 남은 시간은 앱의 `Clock` 으로 정한다. 서버끼리 시계가 어긋나면 그만큼 밀린다.

## 8. 외부 API

해당 없음.

## 9. 실패 처리

| 흐름 | 불리하게 남는 경우 | 누구에게 | 막는 방법 |
|---|---|---|---|
| 예산을 아직 읽지 못한 피드 | 00:00 적재 때 정산이 멈췄으면 후보의 예약액이 빈다. 그 피드는 진행률 1.2 초과 제외와 노출 상한 제외를 하지 않아 예산을 넘긴 캠페인도 내려준다. 낮에 멈추면 마지막으로 읽은 값을 그대로 쓴다 | 공정성(다른 점주) | 차감은 정산이 따로 막아 점주가 더 내지 않는다. 1시간 갱신이 다시 채운다. `adserving_budget_unavailable_total` 로 센다(#837) |
| 노출 수 카운터가 멈춘 동안의 피드 | 0 으로 보고 상한을 넘겨 내보낸다 | 플랫폼 | 넘긴 노출은 과금되지 않는다. `adserving_cache_bypass_total` 로 센다 |
| serve 기록을 쓰지 못한 피드 | 그 카드의 노출이 무효라 과금되지 않는다. 다시 요청하면 새 serveId 로 새 기록이 남는다 | 플랫폼 | `adserving_cache_bypass_total`(`use=serve_record`) 로 센다 |
| serve 기록을 읽지 못한 노출 | 유효 노출이 `EXPIRED_OR_UNKNOWN` 으로 저장돼 과금되지 않는다. 다시 보내도 저장된 행은 처음 판정으로 남는다 | 플랫폼 | `adserving_cache_bypass_total`(`use=serve_record`) 로 센다 |
| 차감이 실패한 노출 | 노출은 남고 시도 횟수가 오른다. 릴레이가 지수 백오프와 Full Jitter 로 미룬 시각에 다시 넘긴다. 상한(10회)만큼 실패하면 `dispatch_abandoned_at` 을 채워 포기한 노출로 표시한다. 이 노출은 다시 읽지 않고 밀린 수에서도 뺀다(#1205) | 플랫폼 | 정산이 serveId 로 한 번만 과금해 점주에게 불리하게 남는 것은 없다. 포기한 건수는 `outbox_relay_abandoned{relay="adserving.impression"}` 로 확인한다. 원인을 고친 뒤 `dispatch_abandoned_at` 을 비우면 다시 넘긴다 |
| 카운터를 올리지 못한 노출 | 상한이 늦게 걸려 미과금 노출이 더 나간다 | 플랫폼 | `adserving_cache_bypass_total`(`use=impression_count`) 로 센다 |
| 소진 반영이 빠진 당일 광고 후보 | 소진된 캠페인이 계속 나간다. 소진 뒤 노출이 `NOT_BILLED_SOLD_OUT` 으로 걸러지지 않아 과금된다 | 점주 | 쿠폰이 `INVENTORY_EXHAUSTED` 로 발급을 거절할 때마다 `markSoldOut` 을 다시 부른다(#163 에서 정했다). 소진 뒤 발급 요청이 없으면 복구되지 않는다 |
| 대상 인원을 넘기다 실패 | 앞서 넘긴 가게만 오늘 값이고 나머지는 전날 값이다. 칸의 영업일로 구별된다 | 점주(추천값이 하루 늦다) | 단계를 실패로 남겨 묶음 규칙대로 다시 돈다. 덮어쓰기라 다시 돌면 모두 오늘 값이다. 그사이 캠페인은 전날 값으로 추천한다(FR-042, #592) |
| 가게나 메뉴명을 찾지 못한 캠페인 | 해당 캠페인만 적재에서 빠진다. 그날 피드에는 나오지 않는다 | 점주 | `adserving_candidate_load_skipped_total`(`reason=store_missing`, `menu_missing`, `menu_invalid`) 로 센다. 가게 계약이 메뉴 이미지의 데이터 오류로 돌려준 메뉴는 `menu_invalid` 다(#779). 메뉴명 없이 메뉴 할인을 넣으면 CHECK 가 적재 전체를 막는다. 그래서 그 캠페인을 뺀다. 메뉴가 캠페인의 가게 것이 아니어도 `menu_missing` 으로 뺀다. 가게 계약이 이 확인을 광고 서빙에 맡겼다(#783) |
| 서버 시계가 어긋난 두 상태 전이 | 같은 캠페인의 두 전이가 서버 시계 차이(NTP 로 보통 수 ms) 안에 오면 뒤 전이의 `changedAt` 이 더 이를 수 있다. 이때 뒤 전이는 반영되지 않는다. 당일 광고 후보가 캠페인과 다른 상태로 그날 남는다 | 점주(멈춤이 남으면 그날 서빙을 잃는다) 또는 플랫폼(재개가 남으면 멈춘 캠페인이 나간다) | 받아들인다. 순서를 `changedAt` 으로 가르는 것은 campaign 계약(`CampaignStatusChangedEvent`)의 규칙이고 정산과 쿠폰도 같다. 고치려면 campaign 이 늘기만 하는 순서 값을 이벤트에 담아야 한다(#775 에서 정했다) |

대상이 멈췄을 때의 처리는 [`adserving_장애_처리_설계.md`](./adserving_장애_처리_설계.md) 에 있다.

## 10. 배치

| 작업 | 순서 | 하는 일 | 다시 불리면 | 마감 |
|---|---|---|---|---|
| `ADSERVING_CANDIDATE_LOAD` | 00:00 묶음 75 | 그날 서빙 대상 캠페인(`findServableOn`)과 가게를 읽어 당일 광고 후보를 넣는다. ACTIVE 는 `SERVABLE`, 예약이 있는 PAUSED 는 `PAUSED` 다. 7일 지난 영업일의 행을 지운다. 커밋 뒤 캠페인을 다시 읽어 적재 중의 상태 전이를 반영한다(#582). 끝으로 그날 예약액과 단가를 정산에서 읽어 둔다. 읽지 못해도 단계는 성공이다(#837) | 행은 늘지 않고 소진 시각도 그대로다. 상태는 늦을 때만 바꾼다 | 00:00 묶음의 마감을 따른다(`런치캐치_배치_운영.md`) |
| 후보 예산 갱신 | 1시간마다, 묶음 밖. `batch_execution_log` 로 점유하지 않는다 | 당일 광고 후보 전부의 예약액과 단가를 정산에서 읽어 덮는다. 충전 재예약은 이벤트로 이미 반영한다. 이 작업은 이벤트 없이 바뀐 값을 반영한다(#837, #1540) | 같은 값을 덮어 결과가 같다. 배치 서버 두 대가 함께 돌아도 된다 | 10분 안 |
| 노출 릴레이 | 1초마다(`fixedDelay`), 묶음 밖. Valkey 점유로 배치 서버 한 대만 넘긴다 | 커밋된 유효 노출을 정산에 넘긴다. 노출을 넘긴 시각도 기록한다. 정상 실행 로그는 DEBUG 다(`@QuietSchedulerLog`) | 정산이 serveId 로 멱등이라 같은 노출을 다시 넘겨도 처음 판정을 돌려준다 | 없음. 실행 한 번의 시간 대신 발행 지연 p99 와 가장 오래 기다린 미발행 건의 대기 시간을 본다(11장) |
| `ADSERVING_ENDED_WISHLIST_CLEANUP` | 00:00 묶음 80 | 영업일 D 에 D-3 00:00 전에 끝난 캠페인의 찜을 지운다. 찜은 종료일을 빼고 3일 동안 보인다(#548) | 지울 행이 없어 결과가 같다 | 00:00 묶음의 마감을 따른다 |
| `ADSERVING_LOG_RETENTION` | 매일 02:00, 묶음 밖(`StandaloneJob`) | 영업일 D 에 `feed_visit_daily` 는 D-7 전(8일, LR-001)의 행을 지운다. `swipe_log`, `serve_log`, `impression_log` 는 D 의 13개월 전 같은 날보다 앞선 영업일의 행을 지운다. 삭제는 1,000행씩 한다(#610, #34) | 지울 행이 없어 결과가 같다 | 마감 없음. 실패하면 FAILED 로 끝내고 알린다. 삭제가 늦거나 하루 건너뛰면 다음 날 몰아서 지운다 |
| `ADSERVING_STORE_AUDIENCE` | 00:00 묶음 90 | 그날 서빙 대상 캠페인(`findServableOn`)의 가게마다 최근 7일(D-7 ~ D-1) 접속 회원을 점주 반경 500/1000/2000/3000 m x 성별(`MALE`, `FEMALE`, `ALL`) x 연령대 칸으로 세어 캠페인에 넘긴다(FR-099 (10), FR-042, #592) | 덮어쓰기라 결과가 같다 | 00:00 묶음의 마감을 따른다 |

- 마감은 작업 시작부터 잰 시간으로 `application.yml` 의 기준 설정(`lunchcatch.observability.targets.job`)에 둔다. 작업 타이머가 잰 걸린 시간을 이 값과 견준다. 후보 예산 갱신의 10분은 cron 기본값(`job-default`)과 같아 이름별로 적지 않는다(#1173 에서 정했다). 1시간 주기에서도 10분 안에 끝나야 노출 릴레이와 DB 를 오래 다투지 않는다(#1540).
- 적재는 정산의 예약(`DailyReservationJob`, 50)과 잔액 부족 판정(60) 뒤에 돈다. 끝난 찜 정리(80)가 뒤따른다. FR-099 의 (8) 적재가 (11) 찜 정리보다 앞인 순서다. 예약보다 먼저 돌면 계획이 없는 캠페인을 내려준다. 그 노출은 모두 `NOT_BILLED_NO_PLAN` 으로 과금되지 않는다(#582).
- 정리는 다른 단계의 결과를 읽지도 바꾸지도 않아 정산 단계(40~60) 뒤에 둔다. 앞 단계가 실패하면 정리가 하루 미뤄질 뿐이다(#553).
- 이어받기가 같은 단계를 겹쳐 돌릴 수 있다(`런치캐치_배치_운영.md` 2장). 적재는 멱등 upsert 라 다시 돌아도 같다. 두 서버가 같은 순간 같은 행을 upsert 하면 교착이 날 수 있다. 묶음 규칙은 일시적 오류로 보고 재시도한다.
- `DailyJob.run` 은 세대를 받지 않는다. 실행 세대 확인(`BatchAttemptGuard`) 대신 7장 표의 `snapshot_read_at` 을 쓴다(#582 에서 정했다).
- 지난 후보는 7일 보관하고 그날 행만 읽는다(#582 에서 정했다).
- 대상 인원 집계는 맨 뒤 90 에서 돈다. 다른 단계의 결과에는 손대지 않고 읽지도 않는다. 집계할 가게는 그날 서빙 대상 캠페인의 가게로 좁혔다. 첫 캠페인을 등록하는 가게는 집계에 없어 부트스트랩 하루 예산을 받는다. 점심 시간대를 구분하지 않고 최근 7일 접속 회원을 센다. 서빙 시간대를 없앴고(#498) `feed_visit_daily` 도 시각 구분 없이 그날 첫 위치만 남기기 때문이다(#592 에서 정했다).
- 7일치 접속 위치를 스트리밍으로 한 번 읽고 메모리에서 센다. 가게마다 조회하지 않는다(#592 에서 정했다). 힙은 격자의 (회원, 위치) 행마다 약 50B, 회원 프로필마다 약 150B 를 쓴다. 서빙과 같은 JVM 이라 이 합이 힙의 절반을 넘지 않게 본다(#774 에서 어림했다).
- 보관 기간 삭제는 00:00 묶음에 넣지 않는다. 큰 로그 테이블을 지우는 동안 예산 예약과 후보 적재가 늦어지지 않게 한다. 02:00 은 페이싱 기본 가중치가 가장 낮은 시간대이고 다른 새벽 작업(01:00 분석 집계, 03:00 카카오 연결 해제 재시도, 04:00 분석 로그 삭제)과 겹치지 않는다(#610 에서 정했다).
- 보관 기간은 당일을 포함한다. 접속 위치를 보관하는 D-7 ~ D 에는 집계가 읽는 D-7 ~ D-1 이 포함된다. 그래서 02:00 뒤에 집계를 다시 돌려도 값이 같다. 13개월은 분석의 재집계 보존 범위와 같은 달 단위다(#610 에서 정했다). `swipe_log` 도 분석이 찜과 패스를 다시 세는 원천이라 같은 13개월이다. 업종 선호도는 그 가운데 최근 30일만 읽는다(#34 에서 정했다).
- 스케줄러가 꺼진 로컬에서는 시드(`R__50_daily.sql`)의 당일 광고 후보로 피드를 본다. 적재가 도는 서버에서는 적재가 같은 키를 덮어쓴다. 두 값이 같은지 `SeedIntegrationTest` 가 본다(#582 에서 정했다).

## 11. 성능

**밀린 양의 기준.** 응답 뒤로 일을 넘기는 곳은 가장 오래 기다린 건의 대기 시간으로 본다. 앱은 공통 지표(`BacklogMetrics`)로 내보낸다. 기준값은 `application.yml` 의 기준 설정(`relay-default`, `worker-default` 와 이름별 `relay`, `worker`)에 둔다(#1173 에서 정했다).

| 곳 | 공통 지표의 이름 | 기준 | 이유 |
|---|---|---|---|
| 노출 릴레이 | `relay="adserving.impression"` | 발행 지연 p99 5초. 가장 오래 기다린 미발행 건의 대기 시간에도 같은 기준을 적용한다 | 품질 문서 데이터 무결성의 아웃박스 발행 지연이다. 시도 상한(10회)에 닿아 더는 넘기지 않는 행(`dispatch_abandoned_at` 이 찬 행)은 발행 지연에 넣지 않고 `outbox.relay.abandoned` 가 따로 센다. 못 넘긴 노출은 과금이 빠진 것이라 그 지표로 드러나야 한다 |
| 노출 저장 워커 | `worker="adserving.impression-write"` | 가장 오래 기다린 노출의 대기 5초 | 버퍼 용량이 부하 시험 상한(초당 480건)의 약 21초 분량이라 5초면 4분의 1에 이른 것이다. 용량은 공통 지표 `async_worker_queue_capacity` 로 함께 내보낸다. 대기열 길이 ÷ 용량으로 찬 정도를 본다(#1212) |
| 서빙 기록 워커 | `worker="adserving.serve-log-write"` | 가장 오래 기다린 피드의 대기 5초 | 위와 같다 |

| API | 요청 하나의 비용 | 처리량 계산 |
|---|---|---|
| 피드 서빙 | DB 읽기 0~3(필터, 필터 업종, 30일 찜은 Valkey 캐시가 없을 때만), 다른 도메인 호출 0~1(회원은 서버 메모리에 30초), Valkey 왕복 4(요청 제한, 배정 전 읽기 다섯을 묶은 파이프라인 1, 내려준 기록, serve 기록 파이프라인). 두 파이프라인은 풀에서 연결을 빌린다(#1107). 당일 광고 후보는 서버 메모리에서 읽는다(#1042) | 목표 처리량(Average-load 10, Stress 25, 상한 50, [시스템 설계](../시스템_설계.md) 5.1) x DB 읽기 최대 3 = 상한에서 초당 150 읽기, 회원 조회를 더하면 200. 캐시가 맞으면 0 이다. 응답 뒤 쓰기(`serve_log`, `feed_visit_daily`)는 서버마다 피드 50건씩 묶는다 |
| 노출 수집 | DB 읽기 0, Valkey 호출 1(serve 기록 읽기). 후보의 소진 여부는 서버 메모리에서 읽는다(#1042). 저장된 노출은 확인하지 않는다(#1044). 쓰기는 응답 뒤의 묶음 단위다. 묶음마다 INSERT 1문장, 새 행을 고르는 SELECT 1문장, 커밋 1회가 든다. 새 유효 노출마다 Valkey 를 1회 호출한다(카운터). 정산의 판정과 원장 쓰기는 릴레이가 한다 | 목표 처리량(Stress 240, 상한 480, [시스템 설계](../시스템_설계.md) 5.1)의 쓰기가 서버마다 200ms 에 한 묶음씩 커밋된다. 서버 3대면 초당 약 15 트랜잭션이다. 릴레이가 넘긴 노출마다 정산의 판정 쓰기 1건과 넘긴 표시 UPDATE 1건이 따로 든다. 표시는 묶음마다 한 문장이다 |
| 스와이프 | DB 읽기 2(중복 확인, 당일 광고 후보), 다른 도메인 호출 0~1(WISH 면 `endIfCampaignEnded` 가 `CampaignQueryService.findAllById` 1번), DB 쓰기 1~2(찜은 WISH 일 때만, 스와이프), 쓰기마다 커밋 1, Valkey 호출 1~2(당일 이력, WISH 면 `evictWishes` 로 30일 찜 캐시 지우기) | 목표 처리량(Stress 240, 상한 480, [시스템 설계](../시스템_설계.md) 5.1. 카드마다 1건이라 노출과 같다) x DB 쓰기 최대 2 = 상한에서 초당 최대 960 쓰기. 노출 수집과 같은 시간대에 몰린다 |
| 찜 목록 조회 | DB 읽기 2(회원의 찜, 당일 광고 후보). 찜이 없으면 1 이다. 다른 도메인과 Valkey 는 호출하지 않는다 | 목표 처리량(Average-load 5, Stress 10, 상한 20, [시스템 설계](../시스템_설계.md) 5.1) x DB 읽기 2 = 상한에서 초당 40 읽기. 두 조회 모두 인덱스를 쓴다. 행 수는 그 회원이 찜한 진행 중 캠페인 수다 |

- 확인은 k6 시나리오(광고 서빙 피크, 10:51 무렵)로 한다. 피드와 노출을 섞어 대기열 크기와 묶음 수까지 함께 잰다. 찜 목록 조회는 부하 시험으로 p99 300ms 를 잰다.
- 필터 조회와 저장, 가게 상세 찜, 찜 삭제는 `feed-api-design.md` 성능 목표에 TPS 와 응답 시간이 없다. 가게 상세 찜과 찜 삭제는 에러율 0.1% 미만만 둔다.
- 분석 배치는 집계를 하루 한 번 조회한다. 목표 TPS 는 없다. 조회 비용은 그날 노출 행 수에 비례한다. `idx_imp_date_reason` 은 날짜로 범위를 줄인다. 시간대, 슬롯, 회원 값은 행마다 클러스터 인덱스에서 다시 읽는다. 실제 하루치 규모로 실행 시간을 잰다. 느리면 날짜가 선두인 커버링 인덱스를 검토한다.

### 조정 값

부하 시험에서 조정할 버퍼, 릴레이, 캐시 값은 `application.yml` 의 `adserving.*` 에 설정한다(#1170). 시험 회차마다 다시 빌드할 필요 없이 환경변수로 값을 바꾼다. 이 문서에는 기본값을 적었다. 기본값을 고른 이유는 `application.yml` 의 해당 설정에 있다.

| 묶음 | 설정 키 | 설정 레코드 | 쓰는 곳 |
|---|---|---|---|
| 노출 저장 버퍼 | `adserving.impression.write-buffer.*` | `ImpressionWriteBufferProperties` | `ImpressionWriteBuffer` |
| 노출 릴레이 | `adserving.impression.dispatch.*` | `ImpressionDispatchProperties` | `ImpressionDispatchJob`(주기), `ImpressionDispatchService` |
| 서빙 기록 버퍼 | `adserving.serve-log.buffer.*` | `ServeLogBufferProperties` | `ServeLogBuffer` |
| 캐시 | `adserving.cache.*` | `AdservingCacheProperties` | `CandidateCache`, `MemberInfoCache` |

명세와 업무 규칙의 값(피드 10장, 요청 제한, 하루 노출 2회, 신규 우선 0.8, 진행률 상한 1.2, 보관 기간)과 Valkey 키의 보관 시간은 계약이라 코드에 둔다. 값끼리 맞물리는 것(묶음 <= 용량, 첫 백오프 <= 최대 백오프)을 어기면 앱이 뜨지 않는다.

## 12. 테스트와 미정 사항

6장 상태 변경의 통보, 7장 동시성 표의 행, 6장 주요 흐름의 실패 지점에서 시나리오를 뽑았다.

| 시나리오 | Given | When | Then | 테스트 |
|---|---|---|---|---|
| 캠페인이 멈추고 재개됨 | 같은 캠페인의 오늘 행과 내일 행, 다른 캠페인의 오늘 행이 있다 | 오늘 날짜로 멈춤과 재개를 통보한다 | 오늘 그 캠페인 행만 피드에서 빠졌다가 다시 나온다 | `CandidateStatusChangedIntegrationTest.멈추면_그날_그_캠페인_후보만_피드에서_빠지고_재개하면_다시_나온다` |
| 상태 통보의 순서가 바뀜 | 멈춤이 반영됐다 | 더 이른 재개와 같은 시각의 재개가 온다 | 멈춘 상태가 남는다 | `CandidateStatusChangedIntegrationTest.더_이른_전이가_늦게_와도_상태가_되돌아가지_않는다` |
| 같은 회원의 요청이 몰림 | 최근 60초에 6번 받았다 | 일곱째 요청이 온다 | `429` 와 남은 초를 올림한 `Retry-After` 를 받는다. 거부된 요청은 세지 않는다 | `FeedIntegrationTest.최근_60초_안의_일곱째_요청은_429_와_남은_초를_받는다` |
| 같은 날 다시 접속함 | 오늘 한 번 피드를 받았다 | 다른 위치에서 다시 받는다 | `feed_visit_daily` 에는 첫 위치만 남는다 | `FeedIntegrationTest.그날_두_번째_요청의_위치는_남기지_않는다` |
| 여러 피드가 한 캠페인을 내려줌 | 그날 유효 노출 수가 노출 상한에 닿았다 | 피드를 요청한다 | 그 캠페인이 나오지 않는다 | `FeedIntegrationTest.그날_유효_노출_수가_노출_상한에_닿은_캠페인은_내려주지_않는다` |
| 같은 노출이 다시 옴 | 유효 노출 1건이 저장됐다 | 같은 사용자가 같은 serveId 를 다시 보낸다 | 다시 판정해 돌려준다. 저장, 발행, 카운터 증가는 한 번뿐이다 | `ImpressionIntegrationTest.저장된_뒤_같은_사용자가_같은_카드를_다시_보내면_다시_판정하고_한_번만_넘기고_센다` |
| 같은 카드를 다시 넘김 | 그 카드를 패스했다 | 같은 카드를 찜으로 보낸다 | `applied: false` 이고 스와이프도 찜도 늘지 않는다 | `SwipeIntegrationTest.같은_카드를_다시_넘기면_applied_false_이고_기록이_늘지_않는다` |
| 가게 상세에서 다시 찜함 | 어제 찜했다 | 같은 캠페인을 찜한다 | `200` 과 처음 찜한 시각을 돌려준다. 행은 늘지 않는다 | `WishlistIntegrationTest.이미_찜한_캠페인이면_200_이고_행이_늘지_않으며_처음_찜한_시각을_돌려준다` |
| 같은 필터를 다시 저장함 | 필터를 저장했다 | 같은 요청을 다시 보낸다 | 정렬과 업종이 처음 저장과 같다 | `FeedFilterIntegrationTest.같은_요청을_두_번_보내도_결과가_같다` |
| 같은 소진 통보가 다시 옴 | 이미 소진됐다 | 더 늦은 시각으로 다시 통보한다 | 처음 소진 시각이 남는다 | `CandidateSoldOutIntegrationTest.다시_불러도_처음_소진_시각이_남는다` |
| 묶음 저장이 롤백됨(6) | 행을 넣은 뒤 묶음 트랜잭션 안에서 실패한다 | 큐를 비운다 | 노출도 카운터도 남지 않는다 | `ImpressionIntegrationTest.묶음_저장이_롤백되면_행도_카운터도_남지_않는다` |
| 다른 묶음이 먼저 저장함 | 다른 서버의 묶음이 같은 노출을 먼저 저장했다 | 이 묶음을 쓴다 | 행은 하나이고 카운터를 다시 올리지 않는다 | `ImpressionIntegrationTest.다른_묶음이_먼저_저장한_노출은_세지_않는다` |
| 릴레이가 넘김 | 유효 노출이 커밋됐다 | 릴레이를 두 번 돌린다 | 트랜잭션 밖에서 한 번만 넘기고 넘긴 시각을 적는다 | `ImpressionIntegrationTest.릴레이가_커밋된_유효_노출을_트랜잭션_밖에서_정산에_넘기고_넘긴_시각을_적는다` |
| 정산이 실패로 돌려줌 | 유효 노출이 커밋됐다 | 정산이 실패로 돌려준다 | 넘긴 시각을 적지 않고 시도 횟수만 올린다 | `ImpressionIntegrationTest.정산이_실패로_돌려준_노출은_넘긴_것으로_적지_않고_시도_횟수만_올린다` |
| 정산이 예외를 던짐(릴레이 3) | 넘길 노출이 있다 | 정산이 예외를 던진다 | 아무것도 적지 않고 다음 주기에 다시 넘긴다 | `ImpressionDispatchServiceTest.정산이_예외를_던지면_아무것도_적지_않고_다음_주기에_같은_묶음을_다시_넘긴다` |
| 예산이 빈 후보 | 후보의 예약액이 비어 있다 | 피드를 요청한다 | 예산 규칙 없이 `200 SERVING` 을 돌려준다. 정산은 부르지 않는다 | `FeedIntegrationTest.예약액을_아직_읽지_못한_후보가_있으면_예산_규칙_없이_서빙을_이어가고_정산을_부르지_않는다` |
| 가게 상세 찜이 실패함(2) | 찜 넣기가 실패한다 | 찜한다 | 당일 이력에 넣지 않는다 | `WishlistServiceTest.찜을_넣지_못하면_당일_이력에_넣지_않는다` |
| 찜 삭제가 실패함 | 행 지우기가 실패한다 | 지운다 | 당일 이력에 넣지 않는다 | `WishlistServiceTest.찜을_지우지_못하면_당일_이력에_넣지_않는다` |

| 미정 항목 | 어디까지 정해졌나 | 막는 것 |
|---|---|---|
| 탐색 반경을 넓히는 기준 | 10장 미만으로 임시로 정했다 | 없다. 기준이 정해지면 `FeedAssembler` 한 곳을 바꾼다 |
| 서빙 로그 대기열의 크기와 묶음 수 | 5,000건과 50건으로 임시로 정했다 | 없다. 부하 시험 뒤 `adserving.serve-log.buffer` 의 두 값을 바꾼다(11장 조정 값) |
| 노출 저장 큐의 크기, 묶음 수, 대기 상한 | 10,000건, 500건, 200ms 로 정했다(#1038) | 없다. 부하 시험 뒤 `adserving.impression.write-buffer` 의 값을 바꾼다(11장 조정 값) |
| 세션을 늘리는 활동 | 피드 요청으로만 임시로 정했다 | 스와이프와 노출 요청도 세션을 늘릴지 정해야 한다. 두 API 모두 아직 늘리지 않는다 |
| 가게 상세 찜의 퍼널 기록 | 스와이프 찜만 분석에 간다. 분석이 `swipe_log` 를 `AdservingStatsQueryService` 로 읽는다 | 가게 상세에서 찜한 것은 퍼널의 `wish` 에 잡히지 않는다. 분석이 원하면 집계 조회에 더한다 |
| 고를 수 있는 업종 코드 | store 의 CHECK 와 같은 목록을 광고 서빙 요청 타입(`FeedFilterSaveRequest` 의 애노테이션)에 임시로 따로 둔다(#411) | 업종이 늘면 두 곳을 고쳐야 한다. store 가 업종 목록을 `contract` 로 공개하면 그 목록으로 검사한다 |
| 필터가 없는 회원의 기본값 | `FeedFilterService` 와 `FeedService` 가 임시로 따로 정한다(#411) | 없다. 기본값이 바뀌면 두 곳을 고친다 |
