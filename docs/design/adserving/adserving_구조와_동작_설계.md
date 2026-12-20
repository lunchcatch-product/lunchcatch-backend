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

광고 서빙 도메인의 구조와 동작을 적는다. 엔드포인트마다의 처리와 성능 목표는
[`feed-api-design.md`](./feed-api-design.md) 가 갖는다. 지금은 `GET /v1/feed` 의 후보 선별(#236), 배정 규칙(#307), serve 기록과 서빙 로그(#315), `POST /v1/impressions`(#323), `POST /v1/swipes`(#379), `GET /v1/feed-filter`(#405), `PUT /v1/feed-filter`(#411), 쿠폰에 공개한 `WishlistQueryService` 와 `CandidateStateUpdater`(#163), 분석이 부르는 집계 조회(#350)까지 훑었다.
나머지 엔드포인트는 그 이슈가 이 문서를 채운다.

## 1. 범위

| 맡는 것 | 근거 |
|---|---|
| 당일 광고 후보에서 사용자에게 카드 10장을 고른다 | FR-064, FR-093 |
| 배분 3장과 관련성 7장으로 배치하고 예산을 넘긴 캠페인을 뺀다 | FR-093, FR-094, FR-096 |
| 같은 캠페인을 하루 2회, 한 세션 1회까지만 내려준다 | 비즈니스 규칙(`feed-api-design.md` 4단계) |
| 사용자마다 최근 60초 6회로 피드 요청을 막는다 | FR-064, 명세의 요청 제한 |
| 카드를 찜하거나 패스하고, 찜은 찜 목록에 넣는다 | FR-065, FR-071 |
| 내 피드 필터(업종, 정렬)를 돌려주고 통째로 바꾼다 | FR-067 |
| 내 찜 목록을 당일 광고 후보의 표시 값과 함께 돌려준다 | FR-071 |
| 가게 상세에서 당일 광고 후보인 캠페인을 찜한다 | FR-071 |
| 피드의 찜과 패스, 가게 상세의 찜으로 그날 피드에서 뺄 캠페인을 기억한다 | FR-099 (9), BR-040 |
| 카드마다 serve 기록을 남겨 노출 검증에 쓰게 한다 | FR-097 |
| 서빙 로그와 그날 첫 접속 위치를 응답 뒤에 쓴다 | FR-027, FR-042, FR-064 |
| 카드가 보인 순간을 받아 유효와 무효를 가르고, 유효 노출을 정산에 넘겨 차감한다 | FR-066, FR-097, FR-100 |
| 쿠폰에 회원의 찜 여부와 찜한 캠페인을 알려준다 | FR-080 |
| 쿠폰의 선착순 소진 통보를 받아 당일 광고 후보에 소진을 표시한다 | FR-093 |
| 영업일마다 노출과 찜, 패스를 캠페인과 회원 단위로 묶어 분석에 내준다. 유효 노출을 받은 회원과 스와이프한 회원의 ID를 각각 중복 없이 내준다 | 설계 문서 2.2 집계 조회, 규칙 4 |

| 맡지 않는 것 | 소유 |
|---|---|
| 온보딩 완료 여부, 저장 위치, 성별, 연령대 | member. `MemberQueryService` 로 읽는다 |
| 그날 예약액과 단가 | billing. `BudgetQueryService` 로 읽어 당일 광고 후보에 둔다(5장). 진행률은 광고 서빙이 이 값과 자기 유효 노출 수로 계산한다(4장, #837) |
| 노출 과금 판정(`BILLED`, `NOT_BILLED_BUDGET`) | billing. 상한을 넘겨 나간 노출도 과금은 정산이 막는다 |
| 잔여 수량 | coupon. 피드와 찜 목록에 싣지 않는다(`feed-api-design.md`) |

## 2. 애그리거트와 패키지

후보는 두 가지를 나눠 부른다(#1397).

| 말 | 가리키는 것 | 코드 |
|---|---|---|
| 당일 광고 후보 | 00:00 에 그 영업일에 서빙할 수 있는 캠페인(ACTIVE 와 예약이 잡힌 PAUSED)을 적재한 하루치 모음이다. 모든 피드 요청이 함께 읽는다. 쿠폰 소진, 캠페인 중단과 재개, 종료는 행을 지우지 않고 서빙 상태와 소진 표시를 바꾼다. 그래서 행은 모음에 남고 서빙 대상에서만 빠진다. 찜 조회도 같은 행을 읽는다 | `AdCandidate`, `ad_candidate` |
| 피드 후보 | 피드 요청 하나에서 당일 광고 후보 가운데 필터와 피드 제외 조건(패스, 찜, 차단 가게 등)을 통과해 슬롯 배정 대상이 된 캠페인이다. 명세서 용어 정의의 "후보" 다. `FeedCandidate` 객체는 필터 전에 반경 안의 당일 광고 후보마다 먼저 만들어지고(`FeedService.getFeed`), `FeedAssembler.assemble` 이 그 목록을 걸러 남긴 것이 피드 후보다 | `FeedCandidate` |

| 애그리거트 | 테이블 | 지키는 규칙 | 나눈 근거 |
|---|---|---|---|
| 당일 광고 후보(`engine`) | `ad_candidate` | 서빙은 그날 행만 읽는다 | 00:00 에 통째로 다시 만들어 변경 주기가 다르다 |
| 피드(`feed`) | `feed_filter`, `feed_filter_category`, `swipe_log`, `serve_log`, `feed_visit_daily` | 필터가 없으면 전 업종, 거리순이다. 그날 첫 접속 위치만 남는다 | 아키텍처 1.3 의 `feed` 서브 도메인 |
| 찜 목록(`wishlist`) | `wishlist` | (사용자, 캠페인)마다 1건이다 | 캠페인이 끝날 때까지 남아 그날 단위의 피드 기록과 수명이 다르다(아키텍처 1.3) |
| 노출 로그(`impression`) | `impression_log` | (serveId, 사용자)마다 1건이다. 무효면 사유가 있고 유효면 없다. 정산에 넘겨야 할 유효 노출만 `dispatched_at` 이 비어 있다 | 노출 저장과 정산에 넘긴 표시가 서빙과 따로 바뀐다 |

```
adserving/
├── config/AdservingCacheProperties.java          후보 캐시와 회원 정보 캐시의 시간(`adserving.cache`, 11장 조정 값)
├── config/AdservingSecurityConfig.java
├── config/AdservingTuningConfig.java             아래 조정 값 레코드를 빈으로 올린다
├── config/ImpressionDispatchProperties.java      노출 릴레이의 주기와 시도(`adserving.impression.dispatch`)
├── config/ImpressionWriteBufferProperties.java   노출 저장 버퍼의 용량, 묶음, 대기, 재시도(`adserving.impression.write-buffer`)
├── config/PacingProperties.java      진행률의 시간대별 가중치 24개(`adserving.pacing.hourly-weights`)
├── config/ServeLogBufferProperties.java          서빙 기록 버퍼의 용량과 묶음(`adserving.serve-log.buffer`)
├── config/TuningChecks.java                      조정 값 레코드가 함께 쓰는 검증
├── contract/
│   ├── WishlistQueryService.java     쿠폰이 부르는 찜 조회
│   ├── CandidateStateUpdater.java    쿠폰이 부르는 소진 반영
│   ├── AdservingStatsQueryService.java   분석의 집계 조회(#350)
│   ├── CampaignImpressionStats.java
│   ├── MemberInvalidImpressionCount.java
│   ├── MemberWishCount.java       한 영업일에 회원 하나가 피드 카드에서 찜한 건수. 가게 상세에서 한 찜은 들어가지 않는다
│   ├── SwipeAction.java
│   └── CampaignMemberConcentration.java
├── engine/
│   ├── AllocationOrder.java      배분 슬롯의 순서. 진행률 순과 신규 우선 노출 보정
│   ├── CandidateChange.java      당일 광고 후보가 바뀌었다는 서버 사이 알림의 채널과 메시지 형식
│   ├── BudgetPacing.java         예약액과 가중치로 시각까지의 계획 소진액과 진행률 계산
│   ├── CampaignPacing.java       진행률과 노출 상한 판정
│   ├── FeedAssembler.java        피드 배정의 진입점. 거르기, 반경 확장, 배분과 관련성 고르기, 자리 배치를 차례로 부른다
│   ├── FeedCandidate.java        계산이 받는 후보 record
│   ├── FeedContext.java          계산이 받는 영업일, 사용자, 예산 record
│   ├── SlotLabels.java           지금 엔진이 붙이는 슬롯 이름표(ALLOCATION, RELEVANCE)
│   ├── filter/AudienceFilter.java     노출 대상 성별과 연령대
│   ├── filter/BudgetFilter.java       진행률 1.2 초과와 노출 상한
│   ├── filter/CandidateFilter.java    거르기 조건 하나의 모양
│   ├── filter/CategoryFilter.java     피드 필터 업종
│   ├── filter/ExclusionFilter.java    그날 찜하거나 패스한 캠페인
│   ├── filter/FrequencyFilter.java    하루 2회와 세션 1회
│   ├── score/CategorySignal.java      카테고리 선호도 x 0.35
│   ├── score/DiscountSignal.java      할인 x 0.20
│   ├── score/DistanceSignal.java      거리 x 0.45
│   ├── score/RelevanceSignal.java     관련성 점수 항목 하나의 모양
│   ├── score/ScoringPool.java         점수에 쓰는 묶음 값(탐색 반경, 할인 종류별 최댓값)
│   ├── entity/AdCandidate.java
│   ├── exception/CandidateErrorCode.java   당일 광고 후보가 아니다(ADSERVING-004)
│   ├── service/CandidateStateUpdaterImpl.java   CandidateStateUpdater 구현
│   ├── service/CandidateStatusService.java      캠페인 상태 변경을 당일 광고 후보의 서빙 상태에 반영한다
│   ├── service/CandidateLoadService.java        00:00 에 당일 광고 후보를 적재하고 적재 중의 상태 전이를 다시 읽어 반영한다
│   ├── service/CandidateBudgetService.java      당일 광고 후보의 예약액과 단가를 정산에서 읽어 둔다(#837)
│   ├── service/CandidateCache.java              당일 광고 후보를 서버 메모리에 두고 피드와 노출이 읽는다. `adserving.cache.candidate-max-age`(기본 5초)가 지나면 다시 읽는다(#1042)
│   ├── job/LoadDailyCandidateJob.java           00:00 묶음 75. 적재와 재조회를 두 트랜잭션으로 부르고 끝에 예산을 읽는다
│   ├── job/CandidateBudgetRefreshJob.java       1시간마다 당일 광고 후보의 예산을 다시 읽는다(#837, #1540)
│   ├── repository/AdCandidateLoadImpl.java      적재의 upsert. 소진 시각을 덮지 않고 상태는 늦을 때만 바꾼다
│   ├── listener/CandidateChangeSubscriber.java  다른 서버가 바꾼 당일 광고 후보의 Valkey 알림을 받아 메모리에 반영한다
│   ├── listener/CandidateStatusChangedListener.java  CampaignStatusChangedEvent 를 받는다
│   ├── listener/RechargeReservedListener.java   RechargeReservedEvent 를 받아 그 후보의 예약액과 단가를 고친다(#1540)
│   ├── repository/CandidateChangeNotifier.java  당일 광고 후보를 바꾼 뒤 커밋되면 Valkey 로 모든 서버에 알린다
│   └── repository/AdCandidateRepository.java
├── exclusion/
│   └── repository/ExclusionRepository.java  Valkey. 스와이프와 가게 상세 찜, 찜 삭제가 쓰고 피드가 읽는다. 광고 서빙의 Valkey 저장소가 함께 쓰는 캐시 우회 지표 이름(`BYPASS_METRIC`)도 갖는다(#654)
├── id/UuidV7.java                              UUIDv7(RFC 9562)을 만든다. 앞 48비트가 밀리초 시각이라 BINARY(16) 키로 저장하면 시간 순으로 쌓인다
└── feed/
    ├── StoreAudienceCounter.java                    가게별 반경 안 대상 인원 세기. 계층 밖의 순수 계산
    ├── job/StoreAudienceJob.java                    00:00 묶음 90. 대상 인원을 세어 캠페인에 넘긴다
    ├── service/StoreAudienceService.java            접속 위치, 회원, 가게를 읽어 세고 가게 단위로 960칸씩 넘긴다
    ├── controller/FeedController.java
    ├── controller/SwipeController.java
    ├── controller/FeedFilterController.java
    ├── service/FeedService.java
    ├── service/SwipeService.java
    ├── service/FeedFilterService.java
    ├── service/MemberInfoCache.java                 피드의 회원 조회를 서버 메모리에 `adserving.cache.member-info-ttl`(기본 30초) 동안 둔다. 온보딩 미완료는 두지 않는다
    ├── service/ServeLogBuffer.java                  서빙 로그 대기열과 작업자
    ├── repository/FeedRateLimitRepository.java      Valkey
    ├── repository/FeedStateRepository.java          Valkey. 배정 전 다섯(하루와 세션 횟수, 당일 이력, 유효 노출 수, 필터, 30일 찜)을 파이프라인 하나로 읽는다
    ├── repository/ServeFrequencyRepository.java     Valkey
    ├── repository/ImpressionCountRepository.java    Valkey
    ├── repository/ServeRecordRepository.java        Valkey
    ├── repository/ServeLogRepository.java           JDBC 배치
    ├── repository/FeedVisitRepository.java          JDBC 배치
    ├── repository/SwipeLogRepository.java
    ├── repository/FeedFilterRepository.java
    └── repository/FeedFilterCategoryRepository.java
wishlist/
    ├── controller/WishlistController.java
    ├── service/WishlistService.java                 조회, 가게 상세 찜, 찜 삭제, 종료 표시와 정리. WishlistQueryService 구현 포함
    ├── listener/CampaignEndedListener.java          캠페인 종료를 받아 찜을 종료로 표시한다
    ├── job/EndedWishlistCleanupJob.java             00:00 묶음 80. 끝난 날을 빼고 3일이 지난 찜을 지운다
    ├── repository/WishlistRepository.java           넣기는 INSERT IGNORE, 종료 표시와 정리는 벌크 UPDATE 와 DELETE
    └── entity/Wishlist.java
impression/
    ├── controller/ImpressionController.java
    ├── service/ImpressionService.java
    ├── service/ImpressionWriteBuffer.java           노출 저장 큐와 작업자. 응답 뒤 묶어 저장한다
    ├── service/QueuedImpression.java                판정을 마치고 저장을 기다리는 노출 1건
    ├── service/ImpressionDispatchService.java       커밋된 유효 노출을 모아 정산에 넘긴다. 노출 요청은 정산을 부르지 않는다
    ├── job/ImpressionDispatchJob.java               커밋된 유효 노출을 주기(기본 1초)마다 정산에 넘긴다. Valkey 점유로 배치 서버 한 대만 넘긴다
    ├── repository/ImpressionDispatchRepository.java 정산에 넘길 유효 노출을 찾고 넘긴 결과를 노출 행에 적는다
    ├── repository/DispatchLeaseRepository.java      노출 릴레이를 배치 서버 한 대만 돌리게 하는 Valkey 점유
    ├── service/AdservingStatsQueryServiceImpl.java  집계 조회 구현. 찜은 feed 의 SwipeLogRepository 로 센다
    ├── repository/ImpressionLogRepository.java      읽기는 JPA, 쓰기는 묶음 INSERT IGNORE, 집계는 네이티브 쿼리
    ├── job/LogRetentionJob.java                     매일 02:00. 묶음 밖 작업(StandaloneJob)으로 보관 기간이 지난 행을 지운다
    ├── service/LogRetentionService.java             접속 위치, 스와이프, 서빙, 노출 로그를 1,000행씩 지운다. feed 의 저장소를 쓴다
    └── entity/ImpressionLog.java
```

- `feed` 는 `engine` 의 후보를 엔티티가 아니라 `FeedCandidate` 로, 나머지 입력을 `FeedContext` 로 넘겨 계산한다.
- 애그리거트끼리는 객체로 쥐지 않고 ID 로만 잇는다. `serve_log`, `swipe_log` 는 `campaign_id` 로 후보를 가리키고 연관 매핑이 없다.
- `impression` 은 `feed` 의 serve 기록과 유효 노출 수 카운터, `engine` 의 후보 소진 여부를 읽는다. 반대 방향은 없다.
- `feed` 의 스와이프는 `wishlist` 에 찜을 넣는다. 두 애그리거트를 한 트랜잭션에 묶지 않고 쓰는 순서로 맞춘다(7장).
- `wishlist` 의 찜 목록 조회는 `engine` 의 당일 광고 후보에서 표시 값을 읽는다. 반대 방향은 없다.
- 당일 이력은 스와이프와 가게 상세 찜, 찜 삭제가 함께 쓰고 피드가 읽어 `feed` 와 `wishlist` 밖의 `exclusion` 에 둔다. `wishlist` 가 `feed` 를 부르지 않게 하려는 것이다(#420). 오래 사는 찜 목록이 그날 단위의 피드에 기대지 않는다.
- 당일 광고 후보가 아니라는 판정(`ADSERVING-004`)은 스와이프와 가게 상세 찜이 함께 써서 `engine` 의 `CandidateErrorCode` 가 갖는다(#420).
- 입구는 HTTP 요청 여덟(`GET /v1/feed`, `POST /v1/impressions`, `POST /v1/swipes`, `GET`, `PUT /v1/feed-filter`, `GET`, `POST /v1/wishlist`, `DELETE /v1/wishlist/{campaignId}`)이다. 다른 도메인의 호출은 쿠폰이 부르는 `WishlistQueryService` 와 `CandidateStateUpdater` 둘(#163)과 analytics 가 부르는 `AdservingStatsQueryService`(#350)다. 이벤트는 캠페인의 상태 변경(#565)과 종료(#553), 정산의 충전 재예약(`RechargeReservedListener`, #1540) 셋이고, 스케줄은 00:00 묶음의 후보 적재(#582), 끝난 찜 정리(#553), 가게별 대상 인원 집계(#592) 셋과 02:00 보관 기간 삭제(#610), 1시간마다의 후보 예산 갱신(`CandidateBudgetRefreshJob`, #837, #1540), 1초마다의 노출 릴레이(`ImpressionDispatchJob`)다.
- 집계 조회의 구현은 노출을 주로 세서 `impression` 에 둔다. 찜은 `feed` 의 `swipe_log` 에서 센다.

### 규칙을 두는 곳

| 규칙 | 두는 곳 |
|---|---|
| 엔티티 하나의 상태로 판정되는 규칙 | 무효 노출은 사유가 있고 유효 노출은 없다. `ImpressionLog` 의 정적 팩터리 셋(`valid`, `notOwner`, `unknown`)이 지킨다. 스키마가 CHECK 로 막지 않는다 |
| 후보 조건과 하루 2회, 세션 1회 | `filter/` 의 `CandidateFilter` 구현마다 하나(순수 계산) |
| 관련성 점수 항목과 가중치 | `score/` 의 `RelevanceSignal` 구현마다 하나(순수 계산) |
| 배분 슬롯의 순서와 신규 우선 노출 보정 | `AllocationOrder`(순수 계산) |
| 탐색 반경, 자리 배치, 슬롯 이름표 | `FeedAssembler`(순수 계산) |
| 진행률 계산 | `BudgetPacing`(순수 계산) |
| 진행률 1.2 초과와 노출 상한 판정 | `CampaignPacing.blocked()`(순수 계산) |
| 온보딩, 위치, 요청 제한의 순서, 입력을 모으는 순서, 기록을 남기는 시점 | `FeedService` |
| 서빙 로그를 묶어 쓰고 차면 버리는 규칙 | `ServeLogBuffer` |
| 노출의 유효 판정, 같은 노출이 다시 올 때의 처리, 영업일 | `ImpressionService` |
| 노출을 묶어 저장하고 큐가 차면 100ms 뒤 버리는 규칙, 실패한 묶음을 다시 쓰는 간격, 새로 들어간 노출만 카운터를 올리는 규칙 | `ImpressionWriteBuffer` |
| 커밋된 유효 노출을 정산에 넘기는 묶음, 점유, 실패한 노출의 시도 횟수 | `ImpressionDispatchService` |
| 집계 조회의 시간대(0~23시), 판정과 사유를 세는 기준, 상위 회원을 고르는 순서 | `ImpressionLogRepository` 의 집계 쿼리 |
| 노출과 찜을 캠페인 ID 로 합치는 규칙, 시간대를 24칸으로 채우는 규칙 | `AdservingStatsQueryServiceImpl` |
| 같은 카드를 다시 넘길 때의 처리, 찜과 스와이프 기록과 당일 이력을 쓰는 순서 | `SwipeService` |
| 필터를 저장하지 않은 회원의 기본값(전체 업종, 거리순) | `FeedFilterService`. 피드는 같은 기본값을 `FeedService` 에서 따로 정한다. 한 곳으로 모으지 않은 것은 #411 에서 임시로 정했다 |
| 필터를 통째로 바꾸는 순서, 같은 업종이 두 번 올 때의 처리 | `FeedFilterService` |
| 현재 유효한 찜의 기준(행이 있고 캠페인이 끝나지 않았으면 유효) | `WishlistService` 의 `WishlistQueryService` 구현. 단건과 목록이 같은 기준을 쓴다(#163) |
| 소진을 다시 통보받을 때와 후보가 없을 때의 처리 | `CandidateStateUpdaterImpl` |
| 서빙 가능 여부를 후보 상태로 바꾸는 규칙, 늦은 통보만 반영하는 규칙, 후보가 없을 때의 처리 | `CandidateStatusService` 와 `AdCandidateRepository.changeState` |
| 고를 수 있는 업종 코드와 정렬 값 | `FeedFilterSaveRequest` 의 애노테이션. 업종 코드는 store 가 소유하고 `contract` 로 공개하지 않아 `store.category_code` 의 CHECK 와 같은 목록을 따로 둔다(#411 에서 임시로 정했다) |
| 찜 목록의 표시 값을 당일 광고 후보 행 유무로 채우고 없으면 `null` 로 두는 규칙 | `WishlistService`, `WishlistItemResponse` |
| 가게 상세 찜이 받는 캠페인(당일 광고 후보 행), 처음 찜과 다시 찜의 구분, 찜과 당일 이력을 쓰는 순서, 찜 삭제가 당일 이력에 넣는 조건 | `WishlistService` |

`ServeLogBuffer` 를 `FeedService` 와 나눈 것은 입구가 달라서다. 앞은 요청 스레드가, 뒤는 작업자 스레드가 부른다. `ImpressionWriteBuffer` 를 `ImpressionService` 와 나눈 것도 같은 이유다.

## 3. 저장

| 적을 것 | 결정 |
|---|---|
| 행의 식별자와 한 행의 기준 | 모든 테이블의 PK 는 `BIGINT AUTO_INCREMENT` 대리 키(`{테이블}_id`)이고 엔티티는 `BaseTimeEntity` 를 상속한다. 무엇이 한 행인지(같은 요청이 두 번 와도 한 행만 남기는 키)는 UNIQUE 가 갖는다. 업무 규칙이 바뀌어 한 행의 기준이 달라지면 UNIQUE 만 바꾸고 PK 와 엔티티의 식별자는 그대로 둔다. PK 가 시간순으로 붙어 무효 노출의 serve ID 가 행 본문을 흩지 않는다. 대신 노출, 서빙 로그, 스와이프는 행마다 UNIQUE 하나를 더 고친다(#156). 노출의 중복 키는 엔티티 밖의 `ImpressionKey` 로 들고 다닌다. `INSERT IGNORE` 가 새 PK 를 돌려주지 않아 묶음 저장이 새로 들어간 노출을 이 키로 가른다 |
| 후보 조회 | 그날 후보 전체를 `uk_ad_candidate_date_campaign` 의 앞 열(`business_date`)로 읽어 서버 메모리(`CandidateCache`)에 둔다. 요청마다 최대 탐색 반경(5000m)을 덮는 사각 범위와 상태(`SERVABLE`), 소진(`sold_out_at IS NULL`)으로 메모리에서 거른다. 나머지는 `FeedAssembler` 가 거른다. DB 를 위치로 읽지 않아 위치 인덱스를 두지 않는다(#73) |
| 업종 선호도 | `idx_swipe_member_date` 로 최근 30일의 찜을 업종별로 센다. 센 값은 영업일과 회원마다 Valkey 에 1일 동안 두고 피드는 그 캐시를 읽는다(#1042). DB 는 회원의 그날 첫 피드, 찜 스와이프 뒤의 첫 피드, Valkey 를 읽지 못한 때만 읽는다 |
| 찜 목록 | `uk_wishlist_member_campaign`(`member_id`, `campaign_id`)의 앞 열로 회원의 찜을 읽고 `created_at`, `wishlist_id` 내림차순으로 정렬한다. 표시 값은 당일 광고 후보를 `uk_ad_candidate_date_campaign`(`business_date`, `campaign_id`)의 IN 으로 한 번 더 읽어 붙인다. 후보 행이 있으면 상태와 소진은 보지 않는다(#416) |
| 필터 업종 | `feed_filter_category` 를 `uk_feed_filter_category_member_category`(`member_id`, `category_code`)로 읽고 업종 코드 오름차순으로 돌려준다(#405). 순서 컬럼이 없어 고른 순서는 남지 않는다 |
| 필터 저장 | `feed_filter` 는 `INSERT ... ON DUPLICATE KEY UPDATE` 로 정렬을 넣거나 바꾸고, `feed_filter_category` 는 그 회원의 행을 지우고 다시 넣는다. 같은 업종이 두 번 오면 하나만 넣는다(#411 에서 임시로 정했다) |
| 다른 도메인 데이터의 사본 | `ad_candidate` 는 00:00 의 캠페인과 가게 사본이다. 그날 안에서는 캠페인과 쿠폰의 통보로만 바뀐다. 정산의 그날 예약액과 단가(`reserved_amount`, `unit_price`, V5)는 5장의 시점에 덮는다. 둘 다 NULL 이면 아직 읽지 못한 것이고 0 이면 그날 계획이 없다(#837) |
| 슬롯 이름표 | `serve_log`, `impression_log` 의 `slot_type` 은 닫힌 목록이 아니라 엔진이 붙인 이름표다(V6). CHECK 는 모양(대문자로 시작하고 대문자, 숫자, 밑줄)만 막는다. serve 기록이 콜론으로 값을 이어 이름표에 콜론이 들어가면 안 된다. 자리(`slot_position`)는 1 이상만 막고 상한은 피드 크기를 따른다 |
| 배정 근거 | `serve_log` 가 카드마다 배정 때의 진행률(`progress_rate`, 신규 우선 보정 전, 예산을 읽지 못했으면 NULL), 관련성 점수(`relevance_score`), 엔진 버전(`engine_version`)을 남긴다(V7). 판정과 과금에는 쓰지 않고 배정 진단(FR-027)과 규칙 변경의 효과 비교에 쓴다. 엔진 버전은 `FeedAssembler.ENGINE_VERSION` 이고 배정 규칙을 바꾸는 PR 이 올린다. 열은 테이블을 복사하지 않고(INSTANT) 더했다 |
| 쿠폰의 찜 조회 | `uk_wishlist_member_campaign`(`member_id`, `campaign_id`)으로 단건은 있는지만 보고, 목록은 앞 열로 그 회원의 `campaign_id` 만 읽는다. 캠페인별 회원 일괄 조회는 같은 키로 입력한 회원(500명까지)의 행만 읽는다(#578). 셋 다 `campaign_ended_at IS NULL` 인 행만 유효로 본다. 순서는 정하지 않는다(#163, #553) |
| 끝난 캠페인의 찜 | 종료 표시는 `idx_wishlist_campaign` 으로 그 캠페인의 행 중 `campaign_ended_at` 이 비어 있는 것만 채운다. 정리는 `idx_wishlist_campaign_ended` 로 기준 시각 전에 끝난 행을 지운다(#553). 종료 이벤트 뒤에 들어온 찜은 찜 요청이 넣은 뒤 캠페인을 읽어 같은 표시를 부른다(#780) |
| 소진 반영 | `ad_candidate` 의 `uk_ad_candidate_date_campaign`(`business_date`, `campaign_id`)로 `sold_out_at IS NULL` 인 행만 바꾼다. 받은 소진 시각을 그대로 쓰고 부른 시각은 `updated_at` 에만 쓴다. 0행이면 같은 키로 후보가 있는지 한 번 더 본다(#163) |
| 집계를 세는 방식 | 그날 유효 노출 수는 `impression_log` 를 세지 않고 카운터를 읽는다. 틀리면 `impression_log` 에서 다시 센다. 분석의 집계 조회는 카운터를 읽지 않고 아래 "집계 조회의 귀속" 대로 원본을 센다 |
| 집계 조회 | 노출은 `idx_imp_date_reason` 의 앞 열로 그날 행만 읽어 캠페인별로 한 번 훑는다. 판정, 사유, 슬롯을 같은 행들에서 세어 축끼리의 합이 맞는다. 시간대는 24칸이라 캠페인과 시로 묶는 쿼리를 따로 두고, 한 읽기 전용 트랜잭션에서 불러 같은 스냅샷을 본다(#498). 회원별 무효 노출은 그 인덱스의 두 열을 탄다. 유효 노출을 받은 회원 ID 는 `validity` 대신 `invalid_reason IS NULL` 로 걸러 같은 인덱스만 읽고 끝난다. 찜과 패스는 `idx_swipe_date`로 그날 `WISH`와 `PASS`를 각각 센다. 두 테이블을 조인하지 않고 서비스가 캠페인 ID 로 합친다 |
| DB 제약으로 막을 것과 코드로 막을 것 | 같은 카드가 `serve_log` 에 두 번 들어가는 것은 `uk_serve_log_serve`(`serve_id`)와 `INSERT IGNORE` 로, 같은 날 두 번째 접속 위치는 `uk_feed_visit_daily_date_member`(`business_date`, `member_id`)와 `INSERT IGNORE` 로 막는다. 같은 노출의 두 번째 저장은 `uk_impression_log_serve_member`(`serve_id`, `member_id`)와 `INSERT IGNORE` 로, 같은 카드의 두 번째 스와이프는 `uk_swipe_log_serve_member` 로, 같은 캠페인의 두 번째 찜은 `uk_wishlist_member_campaign` 으로 막는다. 노출은 묶음을 넣은 뒤 같은 트랜잭션에서 그 키들의 `created_at` 을 읽어 그 노출을 받은 시각과 같은 행을 처음 저장으로 가른다. 배치 INSERT 가 행마다의 결과를 돌려주지 않아서다. 요청은 저장된 노출을 미리 읽지 않고(#1044) 같은 노출의 두 번째 저장은 UNIQUE 가 막는다 |
| 이력 | 해당 없음. 당일 광고 후보의 `sold_out_at` 은 한 번만 채워지고 다시 바뀌지 않는다. `serve_log`, `feed_visit_daily`, `impression_log`, `swipe_log` 는 쌓기만 하고 고치지 않는다. `wishlist` 는 지울 때 행을 지우고, 캠페인이 끝나면 `campaign_ended_at` 을 한 번만 채운 뒤 3일 뒤 지운다 |

### MySQL 인덱스

[인덱스 설계 가이드 8장](../인덱스_설계_가이드.md#8-설계서에-적는-표)의 형식으로 기본 키와 유일 제약을 포함한다.
인덱스 목록은 [마이그레이션](../../../src/main/resources/db/migration/adserving/)의 V1 ~ V20을 기준으로 한다.
아래 쿼리는 각 인덱스로 읽도록 설계한 쿼리다. 운영 규모에서 실행 계획과 실제 크기를 측정한 결과는 아니다.

크기는 다음 가정으로 계산한다. GB와 MB는 각각 10억 바이트와 100만 바이트다.

- 로그의 하루 행 수는 [시스템 설계 부록 E](../시스템_설계.md#e-저장-공간4)의 566,450건을 쓴다. 서빙·노출·스와이프의 13개월은 계산을 위해 395일로 잡아 테이블마다 약 2억 2,375만 행이다.
- 접속 위치는 [시스템 설계 부록 A](../시스템_설계.md)의 DAU 11,329명 모두가 하루 한 번 피드를 읽는다고 가정한다. 8일이면 약 9만 행이다.
- `C`는 하루 후보 수, `F`는 필터를 저장한 회원 수, `K`는 저장한 필터 업종의 총수, `W`는 남아 있는 찜의 총수다. 이 네 값은 규모 목표가 없어 식으로 남긴다. 후보는 D-7부터 D까지 남아 최대 `8C`행이다. 찜은 진행 중인 캠페인에 고정 만료가 없으므로 하루 찜 수에 3일을 곱하지 않는다.
- 보조 인덱스는 인덱스 열과 중복되지 않는 PK 열에 항목 헤더 5B를 더한다. 순차 삽입은 페이지 여유 1.5배, 분산 삽입은 2배를 가정한다. nullable 열의 표시와 내부 페이지 등은 생략한 예산 추정이다.
- PK의 리프에는 행 본문이 함께 들어간다. PK 크기의 `R`은 해당 테이블의 평균 행 크기(B, 행 헤더 포함, 페이지 여유 제외)다. 문자열 길이를 측정하지 않았으므로 전체 크기는 `R`을 넣는 식으로 적는다. 보조 인덱스 크기와 PK 크기를 합해야 테이블의 저장 공간이 된다.

| 테이블 | 인덱스와 열 | 사용하는 쿼리 | 인덱스 항목의 삽입 위치 | 보관 기간의 인덱스 크기 | 제거할 조건 |
|---|---|---|---|---|---|
| `ad_candidate` | `PRIMARY (ad_candidate_id)` | 단독으로 읽는 쿼리는 없다. 보조 인덱스가 행을 찾아갈 때 쓴다 | 순차 삽입(AUTO_INCREMENT) | 약 `8C × R × 1.5 B`. 후보 1만 개/일이면 `0.12R MB` | 제거하지 않는다. 후보 행의 식별자다 |
| `ad_candidate` | `uk_ad_candidate_date_campaign (business_date, campaign_id)` | `findByBusinessDate`로 캐시가 없거나 읽을 때 5초가 지났으면 그날 후보를 읽는다. 찜 조회와 상태·소진 통보는 날짜와 캠페인으로 읽거나 갱신한다. 하루 한 번 지난 후보를 지운다. 적재의 `ON DUPLICATE KEY UPDATE` 도 이 키로 걸린다 | 순차 삽입. 새 영업일 범위 안에서는 캠페인 순서에 따라 분산된다 | 항목 약 24B, 약 `8C × 48 B`. 후보 1만 개/일이면 약 3.8MB | 제거하지 않는다. 날짜별 후보의 유일성과 갱신 대상을 보장한다 |
| `feed_filter` | `PRIMARY (feed_filter_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `F × R × 1.5 B`. 100만 행이면 `1.5R MB` | 제거하지 않는다. 필터 행의 식별자다 |
| `feed_filter` | `uk_feed_filter_member (member_id)` | 필터 조회마다 `findByMemberId`로 읽는다. 피드는 필터 캐시가 없거나 읽지 못하면 조회한다. 저장마다 upsert로 같은 회원의 행을 갱신한다. `feed_filter_category` 의 FK 가 가리킨다 | 분산 삽입 | 항목 약 21B, 약 `F × 42 B`. 100만 행이면 약 42MB | 제거하지 않는다. 회원별 필터 한 행을 보장하고 FK 의 대상이다 |
| `feed_filter_category` | `PRIMARY (feed_filter_category_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `K × R × 1.5 B`. 100만 행이면 `1.5R MB` | 제거하지 않는다. 업종 행의 식별자다 |
| `feed_filter_category` | `uk_feed_filter_category_member_category (member_id, category_code)` | 필터 조회와 피드의 필터 캐시 미스마다 `findCategoryCodes`로 읽는다. 저장마다 `deleteAllByMemberId`로 지운 뒤 다시 넣는다 | 분산 삽입 | 항목 약 `21 + L` B(`L` 은 업종 코드의 평균 길이), 약 `K × (21 + L) × 2 B` | 제거하지 않는다. 회원별 업종 중복을 막고 부모 필터를 참조하는 FK의 앞 열을 제공한다 |
| `feed_visit_daily` | `PRIMARY (feed_visit_daily_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `90,632 × R × 1.5 B`, 즉 `0.136R MB` | 제거하지 않는다. 접속 위치 행의 식별자다 |
| `feed_visit_daily` | `uk_feed_visit_daily_date_member (business_date, member_id)` | 하루 한 번 `forEachPointBetween`으로 D-7 ~ D-1의 범위를 읽고 위치는 행에서 읽어 대상 인원을 센다. 02:00에 지난 행을 1,000행씩 지운다. 첫 접속 중복은 INSERT IGNORE로 막는다 | 순차 삽입. 당일 범위 안에서는 회원별로 분산된다 | 항목 약 24B, 약 `90,632 × 48 B`, 즉 약 4.4MB | 제거하지 않는다. 회원의 영업일별 첫 위치 한 행을 보장한다 |
| `impression_log` | `PRIMARY (impression_log_id)` | 릴레이가 `findPending` 으로 읽은 PK 로 넘긴 표시와 실패 표시를 갱신한다 | 순차 삽입(AUTO_INCREMENT). 무효 요청의 serve ID 도 행 본문을 흩지 않는다 | 약 `223,747,750 × R × 1.5 B`, 즉 `0.336R GB` | 제거하지 않는다. 노출 행의 식별자다 |
| `impression_log` | `uk_impression_log_serve_member (serve_id, member_id)` | 노출 저장 묶음마다 키 목록의 `created_at`을 읽어 처음 저장한 행을 가른다. `INSERT IGNORE` 의 중복 판정에 쓴다 | 분산 삽입. 정상 UUIDv7도 지연 도착하며 무효 요청의 serve ID는 서버가 발급한 값이 아닐 수 있다 | 항목 약 37B, 여유 2배로 약 16.6GB | 제거하지 않는다. 같은 회원의 같은 노출이 두 번 저장되는 것을 막는다 |
| `impression_log` | `idx_imp_date_reason (business_date, invalid_reason, member_id)` | 일별 분석 호출마다 캠페인·시간·슬롯·회원별 노출을 센다. 유효 회원 목록은 날짜와 NULL 사유로 이 인덱스만 읽는다. 02:00에 지난 행을 1,000행씩 지운다 | 순차 삽입. 당일 범위 안에서는 사유와 회원에 따라 분산된다 | 항목 약 25B, 여유 2배로 약 11.2GB | 날짜별 집계와 유효 회원 조회가 원본을 읽지 않고 보관 기간 삭제도 다른 키 범위로 바뀌면 제거한다 |
| `impression_log` | `idx_imp_dispatch (dispatched_at, created_at)` | 릴레이가 실행될 때 `findPending`으로 미발행 노출을 받은 순서대로 읽는다. 기본 실행 간격은 앞 실행 종료 뒤 1초다. `countPending`은 실행 중 간격을 두고 밀린 수를 센다 | 순차 삽입이 두 곳이다. 넘길 노출은 맨 앞의 NULL 범위에 `created_at` 순으로 넣고, 발행하면 지금 시각으로 키를 옮겨 인덱스 끝에 붙인다. 넘길 필요가 없는 노출은 받은 시각으로 인덱스 끝에 붙는다 | 항목 최대 약 29B, 여유 2배로 약 13.0GB. 발행이 끝난 행도 인덱스에 남는다 | 정산에 넘길 노출을 별도 저장소에서 읽고 밀린 수의 집계도 옮기면 제거한다 |
| `serve_log` | `PRIMARY (serve_log_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `223,747,750 × R × 1.5 B`, 즉 `0.336R GB` | 제거하지 않는다. 서빙 로그 행의 식별자다 |
| `serve_log` | `uk_serve_log_serve (serve_id)` | 읽는 쿼리는 없다. 저장 묶음마다 INSERT IGNORE의 중복 판정에 쓴다 | 순차 삽입(UUIDv7). 비동기 묶음의 도착 순서는 일부 뒤바뀔 수 있다 | 항목 약 29B, 여유 1.5배로 약 9.7GB | 제거하지 않는다. 같은 카드의 중복 저장을 막는다 |
| `serve_log` | `idx_serve_date (business_date)` | 02:00에 `deleteBusinessDateBefore`로 보관 기간이 지난 행을 1,000행씩 지운다 | 순차 삽입 | 항목 약 16B, 약 5.4GB | 삭제 쿼리가 영업일 경계를 보장하는 PK 범위로 바뀌면 제거한다 |
| `swipe_log` | `PRIMARY (swipe_log_id)` | 단독으로 읽는 쿼리는 없다 | 순차 삽입(AUTO_INCREMENT) | 약 `223,747,750 × R × 1.5 B`, 즉 `0.336R GB` | 제거하지 않는다. 스와이프 행의 식별자다 |
| `swipe_log` | `uk_swipe_log_serve_member (serve_id, member_id)` | 스와이프마다 `existsByServeIdAndMemberId`로 같은 카드를 이미 받았는지 먼저 읽는다. `INSERT IGNORE`의 중복 판정에도 쓴다 | 분산 삽입. 카드 발급 순서와 스와이프 순서가 다르다 | 항목 약 37B, 여유 2배로 약 16.6GB | 제거하지 않는다. 회원이 같은 카드를 두 번 넘겨도 한 행만 남긴다 |
| `swipe_log` | `idx_swipe_date (business_date, member_id)` | 일별 분석 호출마다 `countWishesByCampaign`과 `countPassesByCampaign`으로 캠페인별 찜·패스를 센다. `countWishesByMember`로 회원별 찜을 세고 `findSwipedMemberIds`로 중복 없는 스와이프 회원 ID를 이 인덱스만 읽어 얻는다. 02:00에 지난 행을 1,000행씩 지운다 | 순차 삽입. 같은 날에는 회원에 따라 분산된다 | 항목 약 24B, 여유 2배로 약 10.7GB | 캠페인별 찜·패스와 회원별 찜·스와이프 회원 조회가 원본을 읽지 않고 보관 기간 삭제도 다른 키 범위로 바뀌면 제거한다 |
| `swipe_log` | `idx_swipe_member_date (member_id, business_date)` | 회원의 30일 찜 캐시가 없거나 읽지 못하면 `countWishesByCategory`로 D-29 ~ D의 WISH를 업종별로 센다. 찜 스와이프 뒤에는 캐시를 지운다 | 분산 삽입 | 항목 약 24B, 여유 2배로 약 10.7GB | 30일 업종 선호도를 사전 집계하고 캐시를 잃어도 이 조회 없이 복구하면 제거한다 |
| `wishlist` | `PRIMARY (wishlist_id)` | 단독으로 읽거나 지우는 쿼리는 없다. 보조 인덱스가 행을 찾아갈 때 쓴다 | 순차 삽입(AUTO_INCREMENT) | 약 `W × R × 1.5 B`. 100만 행이면 `1.5R MB` | 제거하지 않는다. 찜 행의 식별자다 |
| `wishlist` | `idx_wishlist_campaign (campaign_id)` | 캠페인 종료 통보와 찜 저장 뒤 종료 확인 때 `markCampaignEnded`로 해당 캠페인의 행을 갱신한다 | 분산 삽입 | 항목 약 21B, 약 `W × 42 B`. 100만 행이면 약 42MB | 캠페인 종료 표시를 행마다 쓰지 않는 구조로 바뀌면 제거한다 |
| `wishlist` | `idx_wishlist_campaign_ended (campaign_ended_at)` | 하루 한 번 `deleteByCampaignEndedAtBefore`로 기준 시각 전에 끝난 찜을 지운다 | 분산 삽입. 처음에는 NULL이고 종료 통보 때 시각 범위로 키를 옮긴다 | 항목 최대 약 21B, 약 `W × 42 B`. 100만 행이면 약 42MB. 종료 전 행도 포함한다 | 끝난 찜 삭제가 다른 키 범위로 바뀌면 제거한다 |
| `wishlist` | `uk_wishlist_member_campaign (member_id, campaign_id)` | 찜 목록·추가·삭제 요청과 쿠폰의 찜 조회 호출마다 회원과 캠페인으로 읽거나 지운다. 일괄 조회는 회원 500명까지 받는다. 목록의 시각 내림차순은 따로 정렬한다 | 분산 삽입 | 항목 약 29B, 약 `W × 58 B`. 100만 행이면 약 58MB | 제거하지 않는다. 회원이 같은 캠페인을 두 번 찜하지 못하게 한다 |

`idx_swipe_member_date`는 최근 30일만 읽어도 보관한 13개월 전체의 항목을 유지한다. `idx_swipe_date`의 스와이프 회원 ID 조회는 인덱스에 넣은 `member_id`로 인덱스만 읽도록 설계했다. PK 가 `swipe_log_id` 로 바뀌어 보조 인덱스가 `member_id` 를 담지 않게 되어 열로 더했다(#156). `idx_imp_date_reason` 의 `member_id` 도 같은 까닭이다. 찜·패스 집계는 `action`과 집계할 열이 필요해 행 본문도 읽는다.

날짜가 앞 열이어도 같은 날의 뒤 열이 흩어지면 당일 범위 안에서 분산된다. 위 추정은 그 인덱스에 여유 2배를 적용했다.
PK의 `R`과 `C`, `F`, `K`, `W`는 부하 시험 데이터나 운영 통계로 채운다. 실제 인덱스 크기는 가이드 5장의 `mysql.innodb_index_stats` 조회로 측정한다.
버퍼 풀과 비교할 때는 분산 삽입 인덱스뿐 아니라 함께 사용하는 테이블과 인덱스의 크기도 포함한다.

### Valkey 데이터

| 데이터 | 키 | 만료 | 원본 | 읽는 곳 |
|---|---|---|---|---|
| 피드 요청 시각 | `adserving:feedRequests:{memberId}` 정렬 집합. 점수가 요청 시각(ms) | 마지막 요청 뒤 60초 | 없다. 잃으면 그 60초의 횟수가 비워진다 | `FeedRateLimitRepository` |
| 당일 이력 | `adserving:exclusion:{영업일}:{memberId}` 집합. 원소가 `campaignId` | 다음 영업일 00:00 까지 남은 시간. 넣기와 만료를 `feed_exclusion_add.lua` 한 번으로 보낸다(#783) | 없다. 잃으면 그날 넘긴 카드가 다시 보인다 | `ExclusionRepository`. 쓰는 쪽은 `SwipeService` 와 `WishlistService` 의 가게 상세 찜과 찜 삭제다 |
| 하루 내려준 횟수 | `adserving:servedDaily:{영업일}:{memberId}` 해시. 필드 `campaignId`, 값 횟수 | 다음 영업일 00:00 까지 남은 시간 | 없다. 잃으면 그날 같은 카드가 더 나온다 | `ServeFrequencyRepository` |
| 세션에 내려준 캠페인 | `adserving:servedSession:{memberId}` 집합 | 피드 요청마다 30분을 다시 건다 | 없다. 키가 사라지면 새 세션이다 | `ServeFrequencyRepository` |
| 필터 캐시 | `adserving:feedFilter:{memberId}` 문자열. `정렬|업종,업종` | 하루. 필터를 저장하면 커밋 뒤 지운다 | `feed_filter`, `feed_filter_category` | `FeedStateRepository`. 지우는 쪽은 `FeedFilterService` 다 |
| 30일 찜 캐시 | `adserving:feedWishes:{영업일}:{memberId}` 문자열. `업종:건수,업종:건수`, 찜이 없으면 빈 문자열 | 하루. 찜 스와이프가 기록되면 지운다 | `swipe_log` 의 찜 | `FeedStateRepository`. 지우는 쪽은 `SwipeService` 다 |
| 당일 광고 후보 변경 알림 | `adserving:candidate:changed` pub/sub 채널. 메시지는 `영업일:campaignId`, 그날 전체는 `영업일:*` | 저장하지 않는다. 받는 쪽이 그 순간 붙어 있지 않으면 사라진다 | `ad_candidate`. 놓친 알림은 서버 메모리가 5초 안에 다시 읽어 메운다 | 보내는 쪽 `CandidateChangeNotifier`, 받는 쪽 `CandidateChangeSubscriber` |
| 그날 유효 노출 수 | `adserving:validImpressions:{영업일}` 해시. 필드 `campaignId`, 값 건수. 영업일은 노출을 받은 날이다(#498). 정산이 차감하는 영업일과 같아 노출 상한과 그날 예약액이 같은 날을 본다 | 올릴 때마다 이틀. 올리기와 만료를 `feed_impression_count_increment.lua` 한 번으로 보낸다(#783) | `impression_log` 의 유효 노출 | `ImpressionCountRepository`. 올리는 쪽은 `ImpressionWriteBuffer` 다 |
| serve 기록 | `adserving:serve:{serveId}` 문자열. 회원:캠페인:가게:슬롯:자리:내려준 시각(ms) | 30분. 노출 인정 시간이고 정산은 이 값을 따로 두지 않아 과금을 인정하는 범위가 된다(#497, #498) | 없다. `serve_log` 는 판정에 쓰지 않는다. 잃으면 그동안의 노출이 무효다 | `ServeRecordRepository`, `ImpressionService` |
| 노출 릴레이 점유 | `adserving:impression-dispatch:lease` 문자열. 값은 서버 프로세스마다 만든 UUID. 비어 있을 때만 쓴다(`SET NX`) | 30초(`ImpressionDispatchService.LEASE_TTL`). 묶음이 가득 차 다음 묶음을 넘길 때마다 내 점유일 때만 연장하고(`renew`) 회차가 끝나면 푼다 | 없다. 잃으면 두 서버가 함께 넘길 수 있으나 정산이 serveId 로 멱등이라 과금은 한 번이다 | `DispatchLeaseRepository`. 쓰는 쪽은 노출 릴레이(`ImpressionDispatchService`)다 |

필터 캐시와 30일 찜 캐시의 히트와 미스는 `adserving_feed_cache_total` 이 센다. `cache`(`feed_filter`, `feed_wishes`)와 `result`(`hit`, `miss`)로 나눈다.
미스는 DB 조회로 이어진다. Valkey 가 실패해 읽지 못한 것은 미스에 넣지 않고 `adserving_cache_bypass_total` 이 센다.

**결정: 당일 이력을 어디에 두나** (#236 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. `swipe_log` 당일분과 `wishlist` 로 읽는다 | 새 저장소가 없다 | 가게 상세에서 찜했다가 지운 캠페인은 스와이프가 없어 그날 다시 나온다. 명세의 "지운 캠페인은 그날 피드에 다시 나오지 않는다" 를 어긴다 |
| B. Valkey 에 사용자별 당일 집합을 둔다 | 명세를 다 지킨다 | 원본이 없어 캐시를 잃으면 그날 이력이 빠진다 |

B 를 고른다. 빠질 때 잃는 것이 이미 넘긴 카드가 다시 보이는 것뿐이고 과금과 권한은 바뀌지 않는다.
이 문서의 "원본은 MySQL" 규칙에서 벗어난다. 스와이프 API 가 반영된 스와이프마다 넣고(#379), 가게 상세 찜 API 가 찜마다 넣는다(#420). 찜 삭제 API 는 지울 찜이 없어도, 당일 광고 후보가 아니어도 넣는다(#547). 앞 요청이 Valkey 에 넣지 못했으면 다시 보낼 때 채워지고, 00:00 후보 적재 전에 지운 찜도 적재 뒤 그날 피드에 나오지 않는다.

**결정: 하루 2회와 세션 1회를 어디서 세나** (#307 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. `serve_log` 에서 그날 내려준 캠페인을 읽는다 | 새 저장소가 없다 | 응답 뒤 비동기로 쓰고(#315) 유실을 허용해 연달아 온 요청에서 아직 안 쓰인 기록을 못 본다. 요청마다 DB 읽기가 하나 는다 |
| B. Valkey 에 사용자별 하루 해시와 세션 집합을 둔다 | 응답 전에 올려 다음 요청이 바로 본다 | 원본이 없어 캐시를 잃으면 그날 같은 카드가 더 나온다 |

B 를 고른다. 이것도 "원본은 MySQL" 규칙에서 벗어난다. 잃을 때 같은 카드가 더 나올 뿐 과금은 바뀌지 않는다.
하루 해시의 만료는 남은 시간(`PEXPIRE`)으로 건다. 시각(`EXPIREAT`)으로 걸면 앱이 정한 영업일과 Valkey 의 시계가 어긋날 때 키가 쓰자마자 사라진다.

**결정: 그날 유효 노출 수를 어디서 읽나** (#307 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 요청마다 `impression_log` 를 `GROUP BY` 로 센다 | 원본이라 정확하다 | 피드 목표 TPS([시스템 설계](../시스템_설계.md) 5장)에서 후보 수백 개의 집계가 매번 돈다 |
| B. Valkey 카운터를 읽는다 | 요청마다 `HMGET` 한 번이다 | 원본과 어긋날 수 있다 |

B 를 고른다. 노출 저장 큐(`ImpressionWriteBuffer`)가 묶음을 커밋한 뒤, 그 묶음에서 새로 들어간 유효 노출만 올린다(7장).

**결정: serve 기록을 어디에 두나** (#315 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 서버마다 로컬 캐시(Caffeine) | 빠르고 외부에 기대지 않는다 | 노출 요청이 다른 서버로 가거나 배포로 서버가 내려가면 기록을 못 찾아 유효 노출이 무효가 된다 |
| B. Valkey | 서버 여러 대가 함께 본다 | Valkey 가 멈추면 그동안의 노출이 모두 무효다. 피드마다 쓰기가 한 번 는다 |

B 를 고른다. 응답 전에 피드 1회의 카드를 파이프라인 한 번으로 쓴다. 응답 뒤에 쓰면 곧바로 온 노출이 기록보다 먼저 닿는다.

### 집계 조회의 귀속

| 값 | 기준 |
|---|---|
| 영업일 | `impression_log.business_date`(노출을 받은 날). 정산의 차감 영업일과 같다(5장). 자정을 넘겨 받은 노출은 다음 영업일로 센다 |
| 유효 노출 | `validity = 'VALID'`. 쿠폰 소진 뒤 노출(`sold_out`)을 포함한다. 그래서 정산의 `BILLED + NOT_BILLED_BUDGET + NOT_BILLED_PAUSED + NOT_BILLED_NO_PLAN + NOT_BILLED_CLOSED` 에 소진 뒤 노출을 더한 값과 같다 |
| 무효 노출 | `invalid_reason` 의 두 값. `EXPIRED_OR_UNKNOWN` 의 캠페인은 요청이 보낸 값이라 없는 캠페인 ID 일 수 있다 |
| 시간대 | 받은 시각(`created_at`)의 시(0~23)를 그대로 센다. 내려준 시각이 저장되지 않아서다(#350 에서 정했다). 서빙 시간대가 없어져 10시와 12시에 붙이던 규칙을 지웠다(#498) |
| 슬롯 | 유효 노출의 `slot_type` 이름표별로 센다. 이름표 목록을 알지 않아 엔진이 새 이름표를 붙여도 쿼리와 계약을 바꾸지 않는다. 유효 노출은 serve 기록이 있어 비지 않는다 |
| 찜과 패스 | `swipe_log` 의 `WISH` 와 `PASS`. 가게 상세 찜은 들어가지 않는다(#350 에서 정했다). 13개월이 지난 날은 보관 기간이 지나 0 이다. 분석이 찜과 패스를 자기 사본 대신 이 표에서 받아 재집계 보존 범위만큼 둔다(#34) |
| 회원 축 | 무효 노출은 (캠페인, 회원)마다 상한 없이 전부 내준다. A-09 가 기간 합계와 전체 건수를 내야 해서다. 유효 노출은 캠페인마다 회원 수와 상위 N명의 합을 내주고, 하루 전체는 받은 회원의 ID 를 중복 없이 내준다. 분석이 다른 이벤트의 회원과 합쳐 활성 회원을 세야 해서다. 스와이프도 같은 까닭으로 찜하거나 넘긴 회원의 ID 를 중복 없이 내준다. 찜은 회원마다 그날 건수를 내준다(#34) |

**결정: 시간대를 어느 시각으로 자르나** (#350 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 받은 시각 `created_at`, 13시는 12시로 붙인다 | 스키마를 바꾸지 않는다. 서버 시각이라 조작할 수 없다 | 10:59 에 내려준 카드를 11:00 에 받으면 11시로 센다 |
| B. `impression_log` 에 내려준 시각을 더한다 | 가장 정확하다 | 쓰기가 가장 많은 테이블의 스키마와 노출 저장 경로를 함께 바꾼다 |
| C. 클라이언트의 표시 시각 `displayed_at` | 사용자가 본 순간에 가깝다 | 조작하거나 기기 시계가 틀리면 분포가 틀어진다 |

A 를 고른다. 시간대 분포가 서빙 시각과 달라 리포트에 쓰기 어렵다는 요구가 오면 B 로 옮긴다. 13시를 12시로 붙이던 부분은 서빙 시간대를 없애며 지웠다(#498).

**결정: 찜을 어디서 세나** (#350 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. `swipe_log` 의 `WISH` | 노출에서 찜으로 가는 퍼널과 분모가 맞는다. 찜을 풀어도 줄지 않는다 | 가게 상세 찜이 빠진다. 보관 기간(13개월)이 지난 날을 다시 집계하면 0 이다 |
| B. `wishlist` 의 그날 행 | 가게 상세 찜까지 센다 | 찜을 풀거나 캠페인이 끝나면 행을 지워 다시 집계하면 줄어든다 |

A 를 고른다. 가게 상세 찜을 리포트에 넣어야 하면 그 찜을 영업일과 함께 남기는 기록을 먼저 만든다.

## 4. 계산 로직

`FeedAssembler.assemble` 이 카드를 고른다. 영업일, 현재 시각, 위치, 예산은 `FeedService` 가 구해 `FeedContext` 로 넘긴다.
피드 배정의 진입점은 이 호출 하나다. 다른 엔진으로 바꿀 때는 이 호출을 인터페이스로 바꾸고 구현을 더한다. 두 번째 엔진이 생기기 전에는 인터페이스를 두지 않는다.

1. 거른다. `CandidateFilter` 구현을 차례로 적용하고 모두 통과한 후보만 남긴다. 당일 이력, 필터 업종, 노출 대상 성별과 연령대, 하루 2회와 이번 세션, 예산이다. 캠페인 노출 반경(`target_radius`)은 거리를 잰 뒤 거른다
2. 예산 조건은 후보의 예산을 모두 읽었을 때만 건다. 그날 예산 계획이 없거나(예약액 0), 진행률이 1.2 를 넘거나, 유효 노출 수가 노출 상한(예약액 / 단가 x 1.05)에 닿은 캠페인을 뺀다
3. 탐색 반경 1000, 2000, 3000, 5000 가운데 10장이 모이는 가장 좁은 반경을 고른다. 5000 에서도 모자라면 있는 만큼이다.
   **임시**: 명세의 "후보가 모자라면" 을 10장 미만으로 읽었다(#236)
4. 배분 3장: 진행률 오름차순, 같으면 `campaign_created_at`, 그다음 `campaignId` 오름차순이다. 신규 우선 노출 기간(`new_priority_until` 이 영업일 이후)의 캠페인은 진행률에 0.8 을 곱해 줄 세운다(BR-035). 이 보정은 순서에만 쓰고 1.2 초과 제외에는 쓰지 않는다
5. 관련성: 남은 후보를 점수 내림차순으로 `10 - 배분 장수` 만큼 고르고, 피드 필터 정렬로 줄 세운다.
   DISTANCE 면 거리 오름차순, DISCOUNT_RATE 면 할인 점수 내림차순이다
6. 배분을 1, 4, 7번에 두고 나머지 자리를 관련성으로 채운다. 전체가 10장보다 적으면 빈 자리 없이 앞으로 당긴다

관련성 점수는 `RelevanceSignal` 구현마다 0~1 의 값에 가중치를 곱해 더한다(#307 에서 정했다). 항목을 더하려면 구현을 하나 더한다.

| 항목 | 가중치 | 식 |
|---|---|---|
| 거리 | 0.45 | `1 - 거리 / 이번 요청의 탐색 반경` |
| 카테고리 선호도 | 0.35 | 오늘을 넣은 최근 30일의 찜 가운데 그 업종의 비율. 찜이 없으면 0 |
| 할인 | 0.20 | 이번 후보 가운데 같은 종류(PERCENT 끼리, AMOUNT 끼리)의 최댓값으로 나눈 값. 메뉴 가격이 없어 두 종류를 직접 비교할 수 없다 |

예산을 읽지 못했으면 2 와 4 를 건너뛰고 10장 모두 관련성이다(9장).

### 예산 소진 진행률

`BudgetPacing` 이 계산한다. 후보에 둔 그날 예약액과 단가, 그날 유효 노출 수, 그리고 서빙 시각을 받는 순수 계산이다(#828, #837).

```text
계획 소진액 = 지난 시간대의 목표 합 + 지금 시간대 목표 x 경과 분 / 60
소진액 = 그날 유효 노출 수 x 단가
진행률 = 소진액 / 계획 소진액
계획 소진액이 0 이면 진행률은 0
```

- 시간대는 0~23시 24개다. 시간대 목표는 예약액을 가중치 24개(`adserving.pacing.hourly-weights`)의 비율로 나눈 값이다. 나누어떨어지지 않는 몫은 내림하고 남는 금액은 마지막으로 가중치가 있는 시간대에 더해 합이 예약액과 같다.
- 분 단위 소수는 내린다. 계획을 예약액 전체로 고정하는 시각은 없고 하루가 끝나야 예약액 전체가 된다. 진행률은 1.0 으로 자르지 않는다.
- 예를 들어 예약액 24,000 을 24시간 균등 가중치로 나누면 시간대마다 1,000 이다. 11:30 의 계획은 11,500 이고 23:59 는 23,983 이다.
- 기본 가중치는 `[2, 1, 1, 1, 1, 1, 1, 3, 4, 5, 8, 10, 9, 7, 4, 4, 4, 5, 7, 8, 6, 4, 2, 2]`(합 100)다. 측정값이 아닌 가정이라 운영 뒤 시간대별 노출 분포로 고친다. 새벽을 0 으로 두면 노출 몇 건으로 진행률이 1.2 를 넘어 배분에서 빠진다.
- 소진액을 정산에서 읽지 않고 자기 유효 노출 수로 센다. 피드 요청마다 정산을 부르지 않으려는 것이다(#837). 과금하지 않은 유효 노출(예산 초과, 그날 계획 없음)도 섞여 정산의 소진액보다 클 수 있다. 대부분 상한 근처와 자정 직후 30분에만 생긴다.
- 목표를 저장하지 않고 조회할 때마다 후보의 예약액으로 다시 나눈다. 충전 재예약으로 예약액이 장중에 늘면 그 반영 뒤 지난 시간대 목표도 새 예약액으로 커진다. 지난 시간대를 그대로 두는 재계산은 저장과 예약액 변경 통보가 따로 필요해 두지 않았다(#828 에서 정했다).

### 가게별 대상 인원

`StoreAudienceCounter.count` 가 센다. 접속 위치, 회원 프로필, 가게 좌표는 `StoreAudienceService` 가 읽어 넘긴다(#592).

- 반경은 포함 관계다. 회원은 7일 동안 접속한 위치 가운데 가게에서 가장 가까운 곳으로 재고, 그 거리 안의 반경 칸마다 한 번 센다
- 성별 칸은 캠페인의 타겟 성별이다. `MALE`, `FEMALE` 은 그 성별의 회원이고 `ALL` 은 프로필이 있는 모든 회원이다. 회원 성별 `OTHER` 는 `ALL` 칸에만 든다(#218)
- 성별이나 연령대가 없는 회원은 세지 않는다
- 인원이 0 인 칸도 만들어 전날 값을 덮는다. 가게 하나에 반경 4 x 성별 3 x 연령대 4 = 48칸이다
- 가게마다 모든 접속 위치와 거리를 재지 않도록 위치를 0.05도 격자로 나누고 반경 3 km 상자에 걸치는 격자만 본다. 상자는 피드 후보 조회와 같은 `BoundingBox.around` 로 만들어 거리 계산과 같은 반지름으로 원을 반드시 덮는다. 상자가 원보다 작으면 격자선 너머의 회원이 빠진다(#774)
- 접속 위치는 저장소가 한 행씩(스트리밍) 넘기는 대로 격자에만 넣어 한 벌만 든다. 프로필은 셀 때 회원 ID 로 찾는다. 어림으로 (회원, 위치) 행마다 약 50B 다(#774)

## 5. 모듈 연결

| 방향 | 대상 도메인 | 인터페이스 | 시점 |
|---|---|---|---|
| 읽기 | member | `MemberQueryService.findById` | 피드 요청에서 서버 메모리에 그 회원이 없을 때 1번(7장 "피드의 나머지 읽기를 어디서 하나") |
| 읽기 | campaign | `CampaignQueryService.findServableOn`, `findAllById` | 00:00 후보 적재에 1번씩. 적재 대상과 적재 직후 재조회다(#582). 재조회는 이번 적재가 넣은 캠페인과 당일 광고 후보에 이미 있는 캠페인을 함께 읽는다(#782) |
| 읽기 | campaign | `CampaignQueryService.findAllById` | 찜 요청(가게 상세 찜, 스와이프 WISH)마다 1번. 찜을 넣은 뒤 캠페인이 `ENDED` 면 그 캠페인의 끝나지 않은 찜을 `statusChangedAt` 으로 종료 표시한다. 종료 이벤트는 다시 오지 않아서다(#780) |
| 읽기 | store | `StoreQueryService.findAdCandidatesByStoreIds`, `findMenusByIdIn` | 00:00 후보 적재에서. 가게는 계약 상수 `MAX_AD_CANDIDATE_STORE_IDS` 단위로 나눠 부른다(#582) |
| 읽기 | billing | `BudgetQueryService.getProgress` | 00:00 후보 적재 끝과 1시간마다 당일 광고 후보 전부로 1번. 5000개를 넘으면 나눠 부른다. 피드 요청은 부르지 않는다(#837) |
| 쓰기 | campaign | `StoreAudienceUpdater.overwrite` | 00:00 묶음 90 에서 계약의 `MAX_CELLS`(1,000칸) 안에서 가게 단위로(960칸씩). 가게 하나의 칸이 두 호출로 갈리지 않아 실패하면 가게 단위로 오늘 값과 전날 값이 갈린다(#774). 호출마다 캠페인의 트랜잭션이다. 캠페인이 광고 서빙을 조회하면 순환이 생겨 광고 서빙이 넣어 준다(FR-042, #592) |
| 읽기 | member | `MemberQueryService.findAllById` | 00:00 대상 인원 집계에서 최근 7일 접속 회원을 1,000명씩. 성별과 연령대만 쓴다(#592) |
| 쓰기 | billing | `PointDeductor.deductAll` | 릴레이가 1초마다 커밋된 유효 노출을 계약의 `MAX_BATCH_SIZE`(1,000건)씩 묶어 트랜잭션 밖에서 부른다. 무효 노출과 쿠폰 소진 뒤의 노출은 넘기지 않는다 |
| 받기 | campaign | `CampaignStatusChangedEvent` | 캠페인이 낮에 멈추거나 재개될 때마다. 발행자와 같은 트랜잭션에서 당일 광고 후보의 `campaign_state` 를 바꾼다(아키텍처 설계 2.4, #565) |
| 받기 | campaign | `CampaignEndedEvent` | 캠페인이 끝날 때 1번. 발행자와 같은 트랜잭션에서 그 캠페인의 찜을 종료로 표시한다(아키텍처 설계 2.4, #553) |
| 받기 | billing | `RechargeReservedEvent` | 충전 재예약으로 캠페인의 그날 예약액이 늘 때마다. 발행자와 같은 트랜잭션에서 그 캠페인의 당일 광고 후보 하나에 이벤트가 실은 예약액과 단가를 둔다. 정산을 다시 읽지 않는다. 소진 해시의 예약액은 커밋 뒤에야 바뀌어서다(아키텍처 설계 2.4, #1540) |
| 공개 | analytics 가 부른다 | `AdservingStatsQueryService` | 분석의 일별 집계 배치가 영업일마다 부른다. 읽기 전용 트랜잭션에서 묶은 건수와 회원 ID 만 돌려준다. 귀속은 3장 "집계 조회의 귀속" 을 따른다 |

- `getProgress` 에는 당일 광고 후보 전부를 넘긴다. 돌려준 예약액과 단가만 쓰고 소진액은 쓰지 않는다. 결과에 없는 캠페인은 그날 계획이 없어 0 으로 둔다.
- 정산에 넘기는 영업일은 노출을 받은 날이다(그 계약, #497). 판정, 소진 확인, 카운터가 같은 날을 보도록 `ImpressionService` 가 받은 날을 한 번만 구해 `business_date` 로 저장하고, 릴레이는 그 값을 넘긴다. 내려준 날로 넘기면 23:59 에 내려준 카드의 00:10 노출이 00:00 에 해제가 끝난 전날 예산에 과금된다.
- 유효 노출의 과금 판정은 `adserving_impression_billing_total`(꼬리표 `status`)로 센다(#1273). 정산의 판정 다섯은 릴레이가 다 표시한 청크에서만 센다. 정산에 넘기지 않는 쿠폰 소진 뒤 노출은 노출 저장 워커가 새로 저장한 것만 `NOT_BILLED_SOLD_OUT` 으로 센다. 여섯 값 모두 기동 때 0 으로 둔다.
  - 두 배치 서버의 청크가 겹치면 어느 노출을 이 서버가 표시했는지 알 수 없어 그 청크의 판정을 세지 않는다. 그래서 겹침이 없으면 판정별 합이 `deduction_result` 의 판정별 건수와 소진 노출 수의 합과 같다. 겹치면 그보다 적다. 두 번 세지는 않는다. 정확히 세려면 표시 전에 행을 잠가 읽어야 한다. 과금 정합성과 관계없는 관측이라 릴레이에 그 쿼리를 더하지 않았다(작성자가 2026-11-20 대화에서 정했다)
- 무효 노출은 정산에 넘기지 않아 과금 판정에 없다. `adserving_impression_invalid_total`(꼬리표 `reason`)로 따로 센다(#1512). 노출 저장 워커가 커밋한 뒤 새로 저장한 것만 세므로, 다시 온 노출과 저장하지 못한 노출은 들어가지 않는다. `reason` 은 `impression_log.invalid_reason` 의 두 값이고 둘 다 기동 때 0 으로 둔다.
- 그날 예산 계획이 없는 캠페인의 노출은 정산이 `NOT_BILLED_NO_PLAN` 으로 돌려준다. 00:00 묶음이 계획을 만들기 전이거나 전날 집행이 끝난 캠페인이고, serve 기록 TTL 때문에 자정 직후 30분 안에서만 생긴다.
- **후보 적재는 정산의 예약(`DailyReservationJob`, 00:00 묶음 50) 뒤에 돌아야 한다.** 먼저 돌면 계획이 없는 캠페인을 내려주고 그 노출은 모두 `NOT_BILLED_NO_PLAN` 으로 과금되지 않는다. 후보 적재는 00:00 묶음 75 다(10장, #582).
- 예약액은 00:00 예약과 충전 재예약 때만 바뀐다. 충전 재예약은 정산의 `RechargeReservedEvent` 로 바로 반영하고, 1시간마다의 갱신은 DB 를 직접 고친 것처럼 이벤트 없이 바뀐 값만 메운다. 10분마다 후보 전부를 다시 쓰던 갱신이 노출 릴레이와 DB 를 다퉈 발행 지연이 튀었다([micro DB 노출 유입 한계 시험](../billing/loadtest/micro_DB_노출_유입_한계_시험_결과.md), #837, #1540 에서 정했다).
- 후보의 예약액은 더 작은 값으로 줄이지 않는다. 갱신이 정산을 읽은 뒤 재예약이 커밋되면 갱신이 읽어 둔 값은 낡았다. 그 값이 재예약한 값을 덮으면 다음 갱신까지 1시간 동안 그 캠페인이 노출 상한에 걸린다. 정산도 하루 안에 예약액을 늘리기만 해서(D-4) 이 규칙으로 놓치는 값이 없다. 잠금은 갱신 내내 후보 행을 묶어 노출 릴레이와 다투게 해 두지 않았다(#1540).
- 메뉴 조회는 [store 조회 계약](../store/store-query-contract.md#메뉴-조회-결과-788)의 정상 메뉴 목록으로 메뉴명을 연결한다(#788). 데이터 오류 메뉴(`invalidMenuIds`)의 캠페인만 제외하며 메뉴가 없는 것과 가르도록 `menu_invalid` 로 세고 `ADSERVING_CANDIDATE_MENU_INVALID` 로 캠페인과 메뉴 ID 를 남긴다(#779). CDN 설정 오류와 DB 장애는 후보 제외로 바꾸지 않고 적재를 실패시킨다.

## 6. 구조와 동작 그림

### 모듈 구조

```mermaid
flowchart LR
    REQ([요청 GET /v1/feed]) --> FC
    REQ2([요청 POST /v1/impressions]) --> IMC
    REQ3([요청 POST /v1/swipes]) --> SWC
    REQ4([요청 GET, PUT /v1/feed-filter]) --> FFCT
    REQ5([요청 GET, POST /v1/wishlist]) --> WC

    subgraph adserving["adserving 모듈"]
        direction LR

        subgraph feed["feed/ (피드)"]
            FC[FeedController] --> FS[FeedService]
            FS --> RL[("FeedRateLimitRepository<br/>Valkey")]
            FS --> SF[("ServeFrequencyRepository<br/>Valkey")]
            FS --> FST[("FeedStateRepository<br/>Valkey 파이프라인 한 번")]
            FS --> SR[("ServeRecordRepository<br/>Valkey")]
            FS --> SW[(SwipeLogRepository)]
            FS --> FF[(FeedFilterRepository)]
            FS --> FFC[(FeedFilterCategoryRepository)]
            FFCT[FeedFilterController] --> FFS[FeedFilterService]
            FFS --> FF
            FFS --> FFC
            SWC[SwipeController] --> SWS[SwipeService]
            SWS --> SW
            SWS --> DE
            FS --> SB[ServeLogBuffer]
            SB --> SL[(ServeLogRepository)]
            SB --> FV[(FeedVisitRepository)]
        end

        subgraph exclusion["exclusion/ (당일 이력)"]
            DE[("ExclusionRepository<br/>Valkey")]
        end

        subgraph engine["engine/ (당일 광고 후보)"]
            AR[(AdCandidateRepository)]
            CC[CandidateCache] --> AR
            CN[("CandidateChangeNotifier<br/>Valkey pub/sub")]
            CSB[CandidateChangeSubscriber] --> CC
            FA["FeedAssembler<br/>CampaignPacing<br/>순수 계산"]
        end

        subgraph wishlist["wishlist/ (찜 목록)"]
            WC[WishlistController] --> WS[WishlistService]
            WL[CampaignEndedListener] --> WS
            WJ[EndedWishlistCleanupJob] --> WS
            WS --> WR[(WishlistRepository)]
        end

        CSU[CandidateStateUpdaterImpl] --> AR
        CSU --> CN
        CSL[CandidateStatusChangedListener] --> CSS[CandidateStatusService] --> AR
        CSS --> CN

        subgraph impression["impression/ (노출 로그)"]
            IMC[ImpressionController] --> IMS[ImpressionService]
            IMS --> IML[(ImpressionLogRepository)]
            IMS --> IMW[ImpressionWriteBuffer] --> IML
            LRJ[LogRetentionJob] --> LRS[LogRetentionService] --> IML
        end

        FS --> CC
        FS --> FA
        IMS --> SR
        IMW --> IC[("ImpressionCountRepository<br/>Valkey")]
        IMS --> CC
        SWS --> WR
        SWS --> AR
        WS --> AR
        WS --> DE
    end

    CP([coupon]) --> WS
    CP --> CSU
    FS --> MIC[MemberInfoCache] --> MQ["member.contract<br/>MemberQueryService"]
    CBS[CandidateBudgetService] --> BQ["billing.contract<br/>BudgetQueryService"]
    IDS[ImpressionDispatchService] --> PD["billing.contract<br/>PointDeductor"]

    classDef out fill:#f5f5f5,stroke:#999,stroke-dasharray:4 3
    class MQ,BQ,PD,CP out
```

- `feed` 와 `impression` 과 `wishlist` 에서 `engine` 으로, `feed` 와 `wishlist` 에서 `exclusion` 으로, `impression` 에서 `feed` 로, `feed` 에서 `wishlist` 로만 화살표가 간다. 반대 방향은 없다
- 다른 도메인의 호출로 들어오는 입구는 쿠폰의 두 `contract` 다. 찜 조회는 `WishlistService` 가, 소진 반영은 `engine` 의 `CandidateStateUpdaterImpl` 이 받는다(#163). 이벤트로 들어오는 입구는 캠페인의 상태 변경(`engine`)과 종료(`wishlist`), 정산의 충전 재예약(`engine`) 셋이고, 스케줄로 들어오는 입구는 후보 적재(`engine`), 후보 예산 갱신(`engine`), 끝난 찜 정리(`wishlist`), 대상 인원 집계(`feed`), 보관 기간 삭제(`impression`), 노출 릴레이(`impression`) 여섯이다

### 상태 변경

당일 광고 후보의 `campaign_state` 는 캠페인의 통보로만 바뀐다. 이 도메인이 스스로 전이시키지 않는다.

| 통보 | 바뀌는 상태 | 조건 |
|---|---|---|
| `CampaignStatusChangedEvent(servable=false)` | `PAUSED` | 그 영업일, 그 캠페인의 행이고 `changedAt` 이 `state_changed_at` 보다 늦다 |
| `CampaignStatusChangedEvent(servable=true)` | `SERVABLE` | 같다 |

- 낮에 끝난 캠페인도 `PAUSED` 로 둔다. 이벤트가 서빙 가능 여부만 싣고, 피드에서 빠지는 결과가 같으며 다음 날 후보에 들어가지 않는다. `ENDED` 는 쓰지 않는다(#565 에서 정했다)
- 소진(`sold_out_at`)은 상태와 따로 본다. 소진된 후보는 `SERVABLE` 로 돌아와도 피드에 나오지 않는다
- 늦은 통보만 반영해 같은 통보가 다시 오거나 순서가 바뀌어 와도 결과가 같다(아키텍처 설계 2.4)

### 주요 흐름

피드 조회, 노출 수집, 스와이프 셋이다. 필터 조회는 회원 UNIQUE 로 두 번 읽고 끝나고, 필터 저장은 한 트랜잭션에서 넣거나 바꾸고 지우고 다시 넣어 끝나 흐름 그림을 두지 않는다. 다른 도메인 호출은 같은 프로세스 안의 호출이다.

**피드 조회.** 트랜잭션은 없고 DB 읽기가 각자 끝난다.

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
| 1, 3, 5 | 아무것도 남지 않는다. `500` 이다. 1 은 서버 메모리에 없는 회원만, 5 는 캐시가 없을 때만 DB 를 읽는다. 3 은 다시 읽다 실패하면 이전 후보를 쓰고 그날 후보를 처음 읽을 때만 실패한다. 2 를 지났으면 요청 횟수에는 들어갔다 | 새로 처리한다 |
| 2, 4 | Valkey 가 멈추면 그 규칙만 빼고 계속한다. 4 는 다섯 모두 우회값을 쓰고 필터와 30일 찜은 DB 에서 읽는다. 남는 것이 없다 | 새로 처리한다 |
| 6 | 캐시를 쓰지 못해도 계속한다. 남는 것이 없다 | 다시 DB 에서 읽는다 |
| 7 | 실패하지 않는다. 예약액이 빈 후보가 있으면 예산 규칙 없이 계속한다(9장) | 새로 처리한다 |
| 8 | 내려준 횟수가 오르지 않아 다음 요청에서 같은 카드가 더 나올 수 있다 | 새 카드가 나간다 |
| 9 | 응답은 나가지만 그 카드의 노출이 무효다 | 새 serveId 로 새 기록이 남는다 |
| 10 | 대기열이 차면 그 피드의 서빙 로그와 접속 위치가 빠진다 | 새 피드는 새로 넣는다 |
| 11 | 그 묶음의 서빙 로그와 접속 위치가 빠진다 | 해당 없음. 응답 뒤라 클라이언트는 모른다 |

**노출 수집.** 돈이 걸린 흐름이다. 요청은 판정만 하고 응답한다. 저장은 응답 뒤에 큐가 묶어서 한다(노출 수집 v3, [노출 수집 v3 설계](./impression/adserving-impression-v3-design.md)). 정산은 부르지 않는다. 커밋된 유효 노출은 아래 릴레이가 정산에 넘긴다.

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
| 3 | 아무것도 남지 않는다. `500` 이다. 서버 메모리가 당일 광고 후보를 처음 읽다 DB 가 멈춘 때만 실패한다 | 클라이언트가 1회 재시도하면 새로 처리한다 |
| 2 | Valkey 가 멈추면 기록 없음으로 보고 `EXPIRED_OR_UNKNOWN` 으로 저장한다 | 다시 판정해 돌려준다. 저장된 행은 처음 판정(무효)으로 남아 Valkey 가 돌아와도 유효로 바뀌지 않는다 |
| 4 | 큐가 100ms 넘게 차 있으면 버린다. 응답은 `202` 다 | 클라이언트는 응답을 쓰지 않아 다시 보내지 않는다 |
| 5, 6 | 묶음이 롤백된다. 같은 묶음을 지수 백오프와 Full Jitter 로 10번까지 다시 쓴다. 그래도 실패하거나 서버가 내려가는 중이면 버리고 쓰지 못한 행으로 센다 | 저장 전이면 다시 판정해 큐에 넣는다. 같은 키는 하나만 저장된다 |
| 7 | 노출은 커밋됐고 카운터만 오르지 않는다. 상한이 그만큼 늦게 걸린다 | 다시 판정해 돌려주고 새로 들어간 행이 아니라 카운터는 다시 올리지 않는다 |
| 응답 뒤 서버가 강제로 죽음 | 큐에 있던 노출이 빠진다. 유실 목표 1% 안에 둔다 | 클라이언트는 다시 보내지 않는다 |

**노출 릴레이.** 배치 서버에서 1초마다 돈다. 정산은 트랜잭션 안에서 부르면 거절하므로 점유와 결과 적기 사이에서 트랜잭션 밖으로 부른다.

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
| 1 | Valkey 가 멈췄으면 이번 회차를 건너뛴다. 정산의 소진 카운터도 Valkey 라 어차피 차감이 되지 않는다 | 다시 점유를 시도한다 |
| 3 | 정산이 예외를 던지면(정산의 DB 나 Valkey 장애) 아무것도 적지 않는다. 예외 전에 커밋된 점주 묶음의 판정은 정산에 남는다 | 같은 묶음을 다시 넘긴다. 정산이 커밋된 노출은 처음 판정을 돌려준다 |
| 3과 4 사이, 4 | 정산은 커밋됐고 노출 행에는 적지 못했다 | 같은 묶음을 다시 넘긴다. 정산이 처음 판정을 돌려줘 과금은 한 번이다 |
| 점주 묶음 실패 | 그 노출들은 결과에 실패로 와 시도 횟수가 오르고 다시 넘길 시각이 지수 백오프와 Full Jitter 로 미뤄진다 | 그 시각이 지나면 다시 넘긴다. 상한(10회)에 닿으면 `dispatch_abandoned_at` 을 채워 포기한 노출로 가른다. 다시 읽지 않고 밀린 수에서도 빠진다(#1205) |

**스와이프.** 두 애그리거트(찜 목록과 피드의 스와이프 기록)를 쓴다. 한 트랜잭션에 묶지 않고 쓰는 순서로 맞춘다. 쓰기마다 따로 커밋된다.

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
| 4 | 찜만 남고 스와이프 기록이 없다. `500` 이다 | 찜은 이미 있어 넘어가고 스와이프만 들어가 `applied: true` 다. 맞춰진다 |
| 5 | 찜과 스와이프는 남았고 당일 이력만 빠진다. 그날 그 카드가 다시 보일 수 있다 | 이미 스와이프가 있어 `applied: false` 이고 당일 이력은 다시 넣지 않는다 |

**가게 상세 찜.** 찜 목록 하나를 쓰고 당일 이력에 넣는다. 당일 광고 후보가 아니면 이미 찜한 캠페인이어도 `404` 다(#420).

**찜 삭제.** 찜 행을 지우고 당일 이력에 넣는다. 당일 광고 후보를 읽지 않고 찜이 없어도 `204` 다. 행을 지우지 못하면 당일 이력에 넣지 않는다. 지우지 못한 찜을 그날 피드에서 빼지 않으려는 것이다(#547).

```mermaid
sequenceDiagram
    participant C as WishlistController
    participant S as WishlistService
    participant DB as MySQL
    participant V as Valkey
    C->>S: wish(memberId, campaignId)
    S->>DB: 1. 당일 광고 후보의 그 캠페인 행 [없으면 404]
    S->>DB: 2. 찜 INSERT IGNORE [커밋]
    Note over S: 1행이면 201, 0행이면 200
    S->>V: 3. 당일 이력에 넣기 [2 의 커밋 뒤]
    S->>DB: 4. 찜 다시 읽기
    S-->>C: 201 또는 200 과 찜 항목
```

| 실패 지점 | 남는 상태 | 다시 요청하면 |
|---|---|---|
| 1, 2 | 아무것도 남지 않는다. `500` 이다 | 새로 처리한다 |
| 3 | 찜은 남고 당일 이력만 빠진다. 응답은 나간다. 그날 그 캠페인이 피드에 다시 보일 수 있다 | 이미 찜이 있어 `200` 이고 당일 이력에 다시 넣어 맞춰진다 |
| 4 | 찜과 당일 이력이 남았다. `500` 이다 | 이미 찜이 있어 `200` 이다 |

## 7. 트랜잭션과 동시성

| 흐름 | 한 트랜잭션에 묶는 것 | 트랜잭션 밖 |
|---|---|---|
| 피드 조회 | 없다. DB 읽기가 각자 끝난다 | Valkey 호출, 서빙 로그와 접속 위치 쓰기 |
| 노출 수집 | 없다. 요청은 읽기만 한다 | serve 기록 읽기, 큐에 넣기 |
| 노출 묶음 저장 | 묶음의 `impression_log` 저장, 새로 들어간 행 가리기 | 커밋 뒤의 유효 노출 수 카운터, 정산 차감(릴레이) |
| 노출 릴레이 | 결과 적기(넘긴 시각, 시도 횟수) | Valkey 점유, 넘길 노출 읽기, `deductAll`(점주마다 정산의 트랜잭션) |
| 스와이프 | 없다. 찜과 스와이프 기록이 각자 커밋된다 | 당일 이력(Valkey) |
| 필터 조회 | 없다. 읽기 둘이 각자 끝난다 | 없음 |
| 가게 상세 찜 | 없다. 찜 넣기가 혼자 커밋된다 | 당일 이력(Valkey) |
| 찜 삭제 | 찜 행 지우기 하나(저장소 메서드의 트랜잭션) | 당일 이력(Valkey) |
| 필터 저장 | `feed_filter` 의 넣기 또는 바꾸기, `feed_filter_category` 의 지우기와 다시 넣기, 저장한 필터 다시 읽기 | 없음 |
| 쿠폰의 찜 조회 | 없다. 읽기 하나가 혼자 끝난다 | 없음 |
| 캠페인 상태 변경 | campaign 의 상태 전이 트랜잭션에 참여해 당일 광고 후보의 상태 UPDATE 를 한다. 반영이 실패하면 전이도 되돌아간다 | 없음 |
| 캠페인 종료 | campaign 의 종료 트랜잭션에 참여해 찜의 종료 표시 UPDATE 를 한다. 표시가 실패하면 종료도 되돌아간다 | 없음 |
| 끝난 찜 정리 | 기준 시각 전에 끝난 찜을 지우는 DELETE 하나(저장소 메서드의 트랜잭션) | 없음 |
| 대상 인원 집계 | 광고 서빙 쪽 쓰기는 없다. 캠페인에 넘기는 호출마다 캠페인의 트랜잭션이라 도중에 실패하면 앞의 가게만 오늘 값으로 남는다 | 없음 |
| 보관 기간 삭제 | 1,000행을 지우는 DELETE 하나마다 따로 커밋한다. 큰 테이블의 락과 복제 지연을 짧게 둔다 | 없음 |
| 후보 적재 | 당일 광고 후보 upsert 와 7일 지난 행 지우기를 한 트랜잭션으로 한다. 실패하면 아무것도 남지 않고 그 단계만 다시 돈다 | 없음 |
| 늦게 커밋된 이전 적재 | 이어받기 뒤 이전 서버가 끝까지 돌아 늦게 커밋할 수 있다. 적재가 원천을 읽은 시각(`snapshot_read_at`)이 가진 값보다 늦거나 같을 때만 스냅샷 값을 바꿔, 먼저 읽은 적재가 나중에 읽은 값을 되돌리지 않는다. 서빙 상태와 소진 시각은 이 시각과 따로 지킨다(#582) | 없음 |
| 적재 직후 재조회 | 적재가 커밋된 뒤 새 트랜잭션에서 캠페인을 다시 읽고 늦은 전이만 상태를 바꾼다. 같은 트랜잭션이면 반복 읽기의 스냅샷 때문에 적재 중의 커밋이 보이지 않는다. 이번 적재가 넣지 않은 그날 행도 본다. 앞 실행이 넣고 재조회 전에 멈춘 뒤 끝나거나 멈춘 캠페인은 다시 돈 적재의 대상에 없기 때문이다(#782) | 없음 |
| 쿠폰의 소진 반영 | `ad_candidate` 갱신과 0행일 때의 후보 확인. 쿠폰 발급이 커밋된 뒤 트랜잭션 밖에서 불려 발급과 묶이지 않는다(#163) | 없음 |

**결정: 서빙 로그와 접속 위치를 무엇으로 미루나** (#315 에서 정했다)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 요청 안에서 바로 쓴다 | 더 둘 것이 없다 | 피드 1회마다 카드 10장의 기록을 쓰는 시간이 응답 지연에 들어가고, DB 쓰기가 실패하면 피드까지 실패한다 |
| B. 서버마다 크기가 정해진 대기열과 작업자 하나 | 응답이 쓰기를 기다리지 않고 묶어서 쓴다 | 프로세스가 죽거나 대기열이 차거나 쓰기가 실패하면 빠진다 |
| C. 같은 트랜잭션에 적고 폴러가 집어 올린다 | 빠지지 않는다 | 피드 조회에 쓰기 트랜잭션이 생겨 A 의 지연이 그대로 남는다 |

B 를 고른다. 서빙 로그는 판정과 과금에 쓰이지 않고 유실을 1% 미만까지 허용한다(`feed-api-design.md` 유실 목표).
대기열은 서버마다 피드 5,000건이다. 피드 목표의 상한(초당 50건, [시스템 설계](../시스템_설계.md) 5.1)이 서버 한 대에 모두 와도 100초 분량이다. 한 번에 피드 50건씩 JDBC 배치 INSERT 로 쓴다.
차면 기다리지 않고 버린다. 두 값은 근거 없는 값(C)이라 부하 시험에서 바꾼다.
종료할 때는 웹 서버가 요청을 다 받은 뒤(`SmartLifecycle` 단계 0) 멈추고 남은 것을 비운다. 작업 스레드를 interrupt 하지 않는다. 쓰던 묶음이 커넥션을 기다리다 실패하면 대기열에서 이미 빠져 비우기에도 없기 때문이다. 작업 스레드는 대기(200ms)가 끝나면 쓰던 묶음을 마치고 나온다(#783).

**결정: 당일 광고 후보를 어디서 읽나** (#1042)

부하 시험(노출 수집 v1)에서 피드 초당 약 30건에 DB 커넥션 풀이 바닥났다(대기 최대 약 420, RDS CPU 약 70%). 피드는 요청마다 당일 광고 후보를 범위 조회로 읽고 노출은 요청마다 쿠폰 소진을 읽었다.

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 서버 메모리에 두고 5초마다 통째로 다시 읽는다 | 코드가 가장 적다 | 바뀐 것이 늘 최대 5초 늦다. 쿠폰 소진 뒤 5초 동안 받은 노출이 과금될 수 있다 |
| B. A 에 더해 바꾼 서버만 바로 반영한다 | 바꾼 서버는 바로 맞다 | 나머지 서버는 여전히 최대 5초 늦다 |
| C. 바꾼 서버가 커밋 뒤 Valkey 로 알리고 모든 서버가 그 후보를 다시 읽는다. A 를 안전망으로 둔다 | 보통 수 ms 안에 모든 서버가 맞다 | 알림 보내기와 받기가 는다. 알림은 받는 쪽이 붙어 있지 않으면 사라져 A 가 메운다 |

C 를 고른다. 노출의 쿠폰 소진도 메모리에서 읽는다. 알림을 놓친 드문 경우에만 소진 뒤 최대 5초 동안의 노출이 과금될 수 있고, 그 노출도 실제로 보인 카드의 노출이다.
알리는 곳은 소진 반영, 상태 반영(후보 하나), 충전 재예약 반영(후보 하나), 적재와 재조회, 예산 갱신(그날 전체)이다. API 서버는 스케줄러를 켜지 않아 5초 안전망은 주기 작업 대신 읽을 때 다시 읽는다.

**결정: 피드의 나머지 읽기를 어디서 하나** (#1042)

당일 광고 후보를 메모리로 옮긴 뒤에도 피드는 요청마다 DB 를 4번(필터, 필터 업종, 30일 찜, 회원) 읽고 Valkey 를 따로 7번 불렀다.

| 읽기 | 고른 것 | 잃는 것 |
|---|---|---|
| 회원 조회 | 서버 메모리에 30초 둔다. 온보딩 미완료와 없는 회원은 두지 않는다 | 위치와 노출 대상의 변경이 최대 30초 늦다. 피드는 보통 현재 좌표를 함께 보낸다 |
| 필터와 30일 찜 | 읽은 결과를 Valkey 에 캐시하고 바뀌면 지운다. 원본은 DB 다 | 첫 피드는 DB 를 읽는다. 지우지 못하면(Valkey 장애) 만료까지 낡을 수 있다. 30일 찜은 업종 선호도에만 쓰여 낡아도 카드 순서가 조금 바뀔 뿐이다 |
| 배정 전 Valkey 읽기 다섯 | 파이프라인 하나로 묶는다. 실패하면 다섯 모두 우회값을 쓴다 | 한 명령만 실패해도 다섯이 함께 우회한다. Valkey 실패는 대개 연결 단위라 달라지는 일이 드물다 |

Valkey 를 원본처럼 쓰는 안(필터 저장과 찜 때 Valkey 도 쓰고 30일 찜을 날짜별 카운터로 센다)은 DB 를 전혀 읽지 않지만 두 곳이 어긋날 수 있고 비었을 때 다시 채우는 길이 따로 필요해 고르지 않았다.

**결정: 피드의 Valkey 읽기와 쓰기를 파이프라인으로 둘지 Lua 로 바꿀지** (#1107)

피드는 요청마다 파이프라인을 두 번 쓴다(배정 전 읽기 다섯, serve 기록). 파이프라인은 보낸 명령의 응답을 모으는 동안 연결의 상태를 붙잡아, 여러 스레드가 함께 쓰는 공유 연결에서는 돌릴 수 없다. 그래서 앱 공통의 Lettuce 연결 풀에서 전용 연결을 빌린다. 명령을 묶어 보낼 뿐 한 덩어리로 실행하지는 않아, Valkey 안에서는 다른 클라이언트의 명령이 사이에 낄 수 있다. 풀의 크기와 기다리는 시간, 그 이유와 한계는 `application.yml` 의 `spring.data.redis` 주석이 갖는다.

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 파이프라인으로 두고 연결 풀의 연결을 빌린다 | 왕복이 1번이다. 다른 종류의 키 다섯을 자바 코드로 읽어 읽기 쉽다 | 풀이 바닥나면 기다리다 실패해 우회로 간다([장애 처리 설계](./adserving_장애_처리_설계.md)의 캐시 점검) |
| B. Lua 스크립트로 바꾼다 | 왕복이 1번이고 공유 연결로 보내 전용 연결이 필요 없다 | 스크립트가 끝날 때까지 Valkey 의 단일 스레드를 차지한다. 클러스터로 나누면 한 스크립트의 키가 모두 같은 해시 슬롯에 있어야 한다. 배정 전 읽기는 원자성이 필요 없는 다른 종류의 키 다섯이라 얻는 것이 전용 연결 하나뿐이다 |

A 를 고른다.

- 풀이 없던 때는 파이프라인마다 TCP 연결을 새로 맺고 닫았다. 로컬 JFR 에서 피드 초당 10건으로 200초 동안 연결 맺기를 63번, 합계 3.7초, 최대 126ms 기다렸다(#1065). 연결 풀을 켜자 1분 회차에 Valkey 가 받은 새 연결이 3,735개에서 34개로 줄었다.
- 원자성이 필요한 곳(요청 제한, 유효 노출 수 카운터)은 지금처럼 Lua 로 둔다.

**결정: 유효 노출 수 카운터를 언제 올리나** (#323)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 트랜잭션 안에서 올린다 | 코드가 단순하다 | 롤백된 노출까지 세어 상한이 이르게 걸린다. Valkey 는 롤백되지 않는다 |
| B. 커밋 뒤에 올린다 | 커밋된 노출만 센다 | 커밋과 올리기 사이에 프로세스가 죽거나 Valkey 가 멈추면 빠진다 |
| C. 같은 트랜잭션에 올릴 일을 적고 폴러가 올린다 | 빠지지 않는다 | 테이블과 폴러가 늘고 상한이 늦게 걸린다 |

B 를 고른다. 노출 저장 큐가 묶음 트랜잭션이 커밋되어 돌아온 뒤에 올린다. 빠지면 상한이 그만큼 늦게 걸릴 뿐이고 상한을 넘긴 노출은 정산이 과금하지 않는다.
카운터가 원본과 어긋나면 `impression_log` 의 유효 노출로 다시 센다.

**결정: 찜과 스와이프 기록을 어떻게 함께 맞추나** (#379)

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 한 트랜잭션에 묶는다 | 둘이 늘 함께 남는다 | 구조와 동작 설계 가이드 2장이 막는다. 찜 목록은 캠페인이 끝날 때까지, 스와이프는 그날 단위라 수명이 다른 애그리거트다 |
| B. 스와이프를 먼저, 찜을 나중에 쓴다 | 스와이프가 먼저 확정된다 | 찜이 실패하면 재시도가 `applied: false` 로 끝나 찜이 빠진 채 남는다 |
| C. 찜을 먼저, 스와이프를 나중에 쓴다 | 스와이프가 실패해도 재시도에서 찜은 넘어가고 스와이프만 들어가 맞춰진다 | 스와이프가 끝내 실패하면 찜만 남는다 |

C 를 고른다. 이미 넘긴 카드는 찜을 쓰기 전에 먼저 걸러, 먼저 패스한 카드를 찜으로 다시 보내도 찜에 들어가지 않게 한다.

| 상황 | 확인한 것 |
|---|---|
| 같은 회원의 요청이 동시에 옴 | 요청 제한은 한 Lua 스크립트로 세고 넣어 함께 들어오지 않는다. 하루 횟수는 읽고 고른 뒤 올려서, 동시에 온 두 요청이 같은 캠페인을 함께 내려줄 수 있다. 같은 사용자의 동시 요청은 60초 6회 제한 안에서만 생겨 받아들였다 |
| 같은 노출이 다시 옴 | (serveId, 사용자) 가 멱등 키다. 요청은 저장된 노출을 확인하지 않고 늘 다시 판정해 큐에 넣는다(#1044). 묶음 저장은 `INSERT IGNORE` 로 한 건만 넣고, 넣은 뒤 같은 트랜잭션에서 `created_at` 이 그 노출을 받은 시각과 같은 행만 새로 들어간 것으로 가린다. 같은 묶음에 같은 키가 둘이면 처음 것만 센다. 카운터는 새로 들어간 노출에서만 한 번 오른다. 정산도 같은 serveId 의 두 번째 차감을 첫 판정으로 돌려준다 |
| 같은 카드를 다시 넘김 | (serveId, 사용자) 가 멱등 키다. 먼저 읽어 있으면 `applied: false` 다. 동시에 두 건이 오면 `INSERT IGNORE` 가 한 건만 넣고 늦은 쪽은 `applied: false` 로 당일 이력에 다시 넣지 않는다. 찜은 같은 캠페인에 한 건뿐이라 둘이 함께 넣어도 하나만 남는다. WISH 와 PASS 가 함께 와 기록 넣기에서 진 WISH 는 자기가 새로 넣은 찜을 지운다. 그대로 두면 패스한 카드가 찜에 남는다(#783). 찜을 넣은 뒤 같은 사용자의 찜 삭제가 먼저 커밋되면 찜 id 없이 이어 간다 |
| 같은 캠페인을 가게 상세에서 다시 찜함 | (사용자, 캠페인) 이 멱등 키다(`uk_wishlist_member_campaign`). 동시에 두 건이 오면 `INSERT IGNORE` 가 한 건만 넣어 한쪽은 `201`, 다른 쪽은 `200` 이다. 두 요청 모두 당일 이력에 넣지만 집합이라 하나다. 둘 다 같은 행을 다시 읽어 처음 찜한 시각을 돌려준다. 넣은 뒤 같은 사용자의 찜 삭제가 먼저 커밋돼 읽을 행이 없으면 넣은 값과 지금 시각으로 답한다. 찜하고 지운 순서대로 끝난 것이라 `500` 으로 답하지 않는다(#783) |
| 같은 회원의 필터 저장이 동시에 옴 | 먼저 도는 `INSERT ... ON DUPLICATE KEY UPDATE` 가 그 회원의 `feed_filter` 행을 잠가, 뒤의 요청은 앞의 커밋까지 기다린 뒤 업종을 지우고 넣는다. 처음 저장이 둘 와도 `uk_feed_filter_member` 충돌 없이 한쪽이 넣고 다른 쪽이 바꾼다. 늦게 커밋한 쪽의 필터가 남는다 |
| 같은 필터 저장이 다시 옴 | 통째로 바꾸므로 멱등 키 없이 결과가 같다 |
| 같은 소진 통보가 다시 옴 | `sold_out_at IS NULL` 인 행만 바꿔 처음 소진 시각이 남는다. 동시에 두 통보가 오면 행 잠금으로 한쪽만 바꾸고 다른 쪽은 0행이다. 쿠폰이 재고 소진 거절 때마다 다시 부르는 복구가 이것에 기댄다 |
| 같은 피드 요청이 다시 옴 | 멱등 키가 없다. 다시 오면 요청 횟수와 내려준 횟수에 한 번 더 들어가고 새 serveId 로 새 카드가 나간다. `serve_log` 와 `feed_visit_daily` 는 `INSERT IGNORE` 라 같은 키가 두 번 써져도 한 행이다 |
| 여러 회원이 같은 자원에 씀 | 노출 상한은 읽기만 하고 판정 시점의 수로 거른다. 여러 피드가 동시에 같은 캠페인을 내려 상한을 조금 넘길 수 있다. 넘긴 노출은 정산이 과금하지 않는다 |
| 이벤트가 늦거나 순서가 바뀜 | 해당 없음 |

- 영업일은 `FeedService` 와 `ImpressionService` 가 `Clock`(Asia/Seoul)으로 판단한다. 서빙 시간대는 없다(#500). 노출의 영업일은 받은 시각의 날짜다.
- 요청 제한의 지금 시각과 하루 해시의 남은 시간은 앱의 `Clock` 으로 정한다. 서버끼리 시계가 어긋나면 그만큼 밀린다.

## 8. 외부 API

해당 없음.

## 9. 실패 처리

| 흐름 | 불리하게 남는 경우 | 누구에게 | 막는 방법 |
|---|---|---|---|
| 예산을 아직 읽지 못한 피드 | 00:00 적재 때 정산이 멈췄으면 후보의 예약액이 빈다. 그 피드는 진행률 1.2 초과와 노출 상한 제외가 빠져 예산을 넘긴 캠페인도 나간다. 낮에 멈추면 마지막으로 읽은 값을 그대로 쓴다 | 공정성(다른 점주) | 차감은 정산이 따로 막아 점주가 더 내지 않는다. 1시간 갱신이 다시 채운다. `adserving_budget_unavailable_total` 로 센다(#837) |
| 노출 수 카운터가 멈춘 동안의 피드 | 0 으로 보고 상한을 넘겨 내보낸다 | 플랫폼 | 넘긴 노출은 과금되지 않는다. `adserving_cache_bypass_total` 로 센다 |
| serve 기록을 쓰지 못한 피드 | 그 카드의 노출이 무효라 과금되지 않는다 | 플랫폼 | `adserving_cache_bypass_total`(`use=serve_record`) 로 센다 |
| serve 기록을 읽지 못한 노출 | 유효 노출이 `EXPIRED_OR_UNKNOWN` 으로 저장돼 과금되지 않는다. 다시 보내도 저장된 행은 처음 판정으로 남는다 | 플랫폼 | `adserving_cache_bypass_total`(`use=serve_record`) 로 센다 |
| 차감이 실패한 노출 | 노출은 남고 릴레이가 다시 넘긴다. 상한(10회)만큼 실패하면 포기한 노출로 가르고 넘기지 않는다 | 플랫폼 | 정산이 serveId 로 한 번만 과금해 점주에게 불리하게 남는 것은 없다. 포기한 건수는 `outbox_relay_abandoned{relay="adserving.impression"}` 로 보고, 원인을 고친 뒤 `dispatch_abandoned_at` 을 비우면 다시 넘긴다 |
| 카운터를 올리지 못한 노출 | 상한이 늦게 걸려 미과금 노출이 더 나간다 | 플랫폼 | `adserving_cache_bypass_total`(`use=impression_count`) 로 센다 |
| 스와이프 기록이 끝내 실패한 찜 | 찜은 남고 스와이프 기록이 없다. 30일 업종 선호도에 그 찜이 빠진다 | 사용자 | 돈이 걸리지 않는다. 클라이언트가 다시 보내면 맞춰진다 |
| 소진 반영이 빠진 당일 광고 후보 | 소진된 캠페인이 계속 나가고, 소진 뒤 노출이 `NOT_BILLED_SOLD_OUT` 으로 걸러지지 않아 과금된다 | 점주 | 쿠폰이 `INVENTORY_EXHAUSTED` 로 발급을 거절할 때마다 `markSoldOut` 을 다시 부른다(#163 에서 정했다). 소진 뒤 발급 요청이 없으면 복구되지 않는다. 쿠폰 쪽 연동은 후속 작업이다 |
| 보관 기간 삭제 실패 | 앞서 지운 행은 지워진 채 남고 뒤 테이블은 그대로다. 보관 기간을 하루 넘겨 남는다 | 없음(위치정보가 하루 더 남는다) | 작업을 FAILED 로 닫고 알린다. 멈춘 실행은 다른 서버가 이어받아 다시 돈다. 다음 날 02:00 이 남은 행까지 지운다(#610) |
| 대상 인원을 넘기다 실패 | 앞서 넘긴 가게만 오늘 값이고 나머지는 전날 값이다. 칸의 영업일로 구별된다 | 점주(추천값이 하루 늦다) | 단계를 실패로 남겨 묶음 규칙대로 다시 돈다. 덮어쓰기라 다시 돌면 모두 오늘 값이다. 그사이 캠페인은 전날 값으로 추천한다(FR-042, #592) |
| 가게나 메뉴명을 찾지 못한 캠페인 | 그 캠페인만 적재하지 않는다. 그날 피드에 나오지 않는다 | 점주 | `adserving_candidate_load_skipped_total`(`reason=store_missing`, `menu_missing`, `menu_invalid`) 로 센다. 가게 계약이 메뉴 이미지의 데이터 오류로 돌려준 메뉴는 `menu_invalid` 다(#779). 메뉴 할인에 메뉴명 없이 넣으면 CHECK 에 걸려 적재 전체가 실패해서 뺀다. 메뉴가 캠페인의 가게 것이 아니어도 `menu_missing` 으로 뺀다. 가게 계약이 이 확인을 광고 서빙에 맡겼다(#783) |
| 상태 통보가 온 날 후보가 없음 | 반영할 행이 없다. 예외 없이 반환한다 | 없음 | `adserving_status_candidate_missing_total` 로 센다. 적재 전이거나 적재에서 빠진 캠페인이다 |
| 서버 시계가 어긋난 두 상태 전이 | 같은 캠페인의 두 전이가 서버 시계 차이 안에 오면 뒤의 전이의 `changedAt` 이 더 이를 수 있어 버려진다. 당일 광고 후보가 캠페인과 다른 상태로 그날 남는다 | 점주(멈춤이 남으면 그날 서빙을 잃는다) 또는 플랫폼(재개가 남으면 멈춘 캠페인이 나간다) | 받아들인다. 순서를 `changedAt` 으로 가르는 것은 campaign 계약(`CampaignStatusChangedEvent`)의 규칙이고 정산과 쿠폰도 같다. 두 전이가 서버 시계 차이(NTP 로 보통 수 ms) 안에 와야 생긴다. 고치려면 campaign 이 늘기만 하는 순서 값을 이벤트에 담아야 한다(#775 에서 정했다) |
| 소진 통보가 온 날 후보가 없음 | 반영할 행이 없다. 예외 없이 반환한다 | 없음 | `adserving_sold_out_candidate_missing_total` 로 센다. 적재 전이거나 적재에서 빠진 캠페인이다 |
| 당일 이력에 넣지 못한 가게 상세 찜 | 찜은 남고 그날 그 캠페인이 피드에 다시 보일 수 있다 | 사용자 | 돈이 걸리지 않는다. `adserving_cache_bypass_total`(`use=exclusion`) 로 센다. 다시 찜하면 넣는다 |
| 당일 이력에 넣지 못한 찜 삭제 | 찜은 지워졌고 그날 그 캠페인이 피드에 다시 보일 수 있다 | 사용자 | 돈이 걸리지 않는다. 같은 지표로 센다. 다시 지우면 찜이 없어도 넣는다 |

대상이 멈췄을 때의 처리는 [`adserving_장애_처리_설계.md`](./adserving_장애_처리_설계.md) 에 있다.

## 10. 배치

| 작업 | 순서 | 하는 일 | 다시 불리면 | 마감 |
|---|---|---|---|---|
| `ADSERVING_CANDIDATE_LOAD` | 00:00 묶음 75 | 그날 서빙 대상 캠페인(`findServableOn`)과 가게를 읽어 당일 광고 후보를 넣는다. ACTIVE 는 `SERVABLE`, 예약이 있는 PAUSED 는 `PAUSED` 다. 7일 지난 영업일의 행을 지운다. 커밋 뒤 캠페인을 다시 읽어 적재 중의 상태 전이를 반영한다(#582). 끝으로 그날 예약액과 단가를 정산에서 읽어 둔다. 읽지 못해도 단계는 성공이다(#837) | 행이 늘지 않고 소진 시각을 덮지 않으며 상태는 늦을 때만 바꾼다 | 00:00 묶음의 마감을 따른다(`런치캐치_배치_운영.md`) |
| 후보 예산 갱신 | 1시간마다, 묶음 밖. `batch_execution_log` 로 점유하지 않는다 | 당일 광고 후보 전부의 예약액과 단가를 정산에서 읽어 덮는다. 충전 재예약은 이벤트로 이미 반영되고 이 작업은 이벤트 없이 바뀐 값을 메운다(#837, #1540) | 같은 값을 덮어 결과가 같다. 배치 서버 두 대가 함께 돌아도 된다 | 10분 안 |
| 노출 릴레이 | 1초마다(`fixedDelay`), 묶음 밖. Valkey 점유로 배치 서버 한 대만 넘긴다 | 커밋된 유효 노출을 정산에 넘기고 넘긴 시각을 적는다. 정상 실행 로그는 DEBUG 다(`@QuietSchedulerLog`) | 정산이 serveId 로 멱등이라 같은 노출을 다시 넘겨도 처음 판정을 돌려준다 | 없음. 실행 한 번이 아니라 발행 지연 p99 와 가장 오래 기다린 미발행 건의 대기 시간으로 본다(11장) |
| `ADSERVING_ENDED_WISHLIST_CLEANUP` | 00:00 묶음 80 | 영업일 D 에 D-3 00:00 전에 끝난 캠페인의 찜을 지운다. 끝난 날을 빼고 3일 동안 보이게 하려는 것이다(#548) | 지울 행이 없어 결과가 같다 | 00:00 묶음의 마감을 따른다 |
| `ADSERVING_LOG_RETENTION` | 매일 02:00, 묶음 밖(`StandaloneJob`) | 영업일 D 에 `feed_visit_daily` 는 D-7 앞(8일, LR-001), `swipe_log` 와 `serve_log` 와 `impression_log` 는 D 의 13개월 전 같은 날 앞의 영업일을 1,000행씩 지운다(#610, #34) | 지울 행이 없어 결과가 같다 | 마감 없음. 늦거나 하루 걸러도 다음 날 몰아서 지운다 |
| `ADSERVING_STORE_AUDIENCE` | 00:00 묶음 90 | 그날 서빙 대상 캠페인(`findServableOn`)의 가게마다 최근 7일(D-7 ~ D-1) 접속 회원을 점주 반경 500/1000/2000/3000 m x 성별(`MALE`, `FEMALE`, `ALL`) x 연령대 칸으로 세어 캠페인에 넘긴다(FR-099 (10), FR-042, #592) | 덮어쓰기라 결과가 같다 | 00:00 묶음의 마감을 따른다 |

- 마감은 시작 시각에서 잰 시간으로 `application.yml` 의 기준 설정(`lunchcatch.observability.targets.job`)에 적고 작업 타이머의 걸린 시간과 견준다. 후보 예산 갱신의 10분은 cron 기본값(`job-default`)과 같아 이름별로 적지 않는다(#1173 에서 정했다). 주기를 1시간으로 늘린 뒤에도 10분 안에 끝나야 노출 릴레이와 DB 를 오래 다투지 않아 그대로 둔다(#1540).
- 정리는 다른 단계의 결과를 읽지도 바꾸지도 않아 정산 단계(40~60) 뒤에 둔다. 앞 단계가 실패하면 정리가 하루 미뤄질 뿐이다(#553).
- 적재는 정산의 예약(50)과 잔액 부족 판정(60) 뒤, 끝난 찜 정리(80) 앞이다. FR-099 의 (8) 적재가 (11) 찜 정리보다 앞인 순서다(#582).
- 이어받기가 같은 단계를 겹쳐 돌릴 수 있다(`런치캐치_배치_운영.md` 2장). 적재는 멱등 upsert 라 다시 돌아도 같다. 두 서버가 같은 순간 같은 행을 upsert 하면 교착이 날 수 있고, 묶음 규칙이 일시적 오류로 보고 다시 돌린다.
- 실행 세대 확인(`BatchAttemptGuard`)은 쓰지 않는다. `DailyJob.run` 이 세대를 받지 않는다. 대신 적재가 원천을 읽은 시각(`snapshot_read_at`, V4)을 행에 남기고 그보다 늦게 읽은 적재만 스냅샷 값을 바꾼다. 늦게 깨어난 서버가 먼저 읽은 값으로 새 값을 되돌리지 않는다(#582 에서 정했다).
- 지난 후보는 7일 보관한다. 지금 그날 행만 읽는다(#582 에서 정했다).
- 대상 인원 집계는 맨 뒤 90 이다. 다른 단계의 결과를 읽지도 바꾸지도 않는다. 집계할 가게는 그날 서빙 대상 캠페인의 가게로 좁혔다. 첫 캠페인을 등록하는 가게는 집계에 없어 부트스트랩 하루 예산을 받는다(#592 에서 정했다).
- 대상 인원은 점심 시간대를 구분하지 않고 최근 7일 접속 회원을 센다. 서빙 시간대를 없앴고(#498) `feed_visit_daily` 는 시각 구분 없이 그날 첫 위치를 남긴다(#592 에서 정했다).
- 7일치 접속 위치를 한 번 읽어 메모리에서 센다. 가게마다 조회하지 않는다(#592 에서 정했다). 읽기는 스트리밍이라 결과 전체를 한꺼번에 받지 않는다. 힙에 드는 것은 격자의 (회원, 위치) 행마다 약 50B 와 회원마다 프로필 약 150B 다. 서빙과 같은 JVM 이라 이 합이 힙의 절반을 넘지 않게 본다(#774 에서 어림했다).
- 보관 기간 삭제는 00:00 묶음에 넣지 않는다. 큰 로그 테이블을 지우는 동안 예산 예약과 후보 적재가 늦어지지 않게 한다. 02:00 은 페이싱 기본 가중치가 가장 낮은 시간대이고 다른 새벽 작업(01:00 분석 집계, 03:00 카카오 연결 해제 재시도, 04:00 분석 로그 삭제)과 겹치지 않는다(#610 에서 정했다).
- 보관 기간의 경계는 그날을 넣어 센다. 접속 위치 D-7 ~ D 는 대상 인원 집계가 읽는 D-7 ~ D-1 을 덮어, 02:00 뒤에 집계를 다시 돌려도 값이 같다. 13개월은 분석의 재집계 보존 범위와 같은 달 단위다(#610 에서 정했다). `swipe_log` 도 분석이 찜과 패스를 다시 세는 원천이라 같은 13개월이다. 업종 선호도는 그 가운데 최근 30일만 읽는다(#34 에서 정했다).
- 스케줄러가 꺼진 로컬은 시드(`R__50_daily.sql`)의 당일 광고 후보로 피드를 본다. 적재가 도는 서버에서는 적재가 같은 키를 덮어쓴다. 두 값이 같은지 `SeedIntegrationTest` 가 본다(#582 에서 정했다).

## 11. 성능

**밀린 양의 기준.** 응답 뒤에 일을 넘기는 곳은 가장 오래 기다린 것의 대기 시간으로 본다. 릴레이는 발행 지연 p99 가 품질 목표이고, 같은 값으로 가장 오래 기다린 건의 대기도 거른다. 앱이 공통 지표(`BacklogMetrics`)로 내보내고, 기준은 `application.yml` 의 기준 설정(`relay-default`, `worker-default` 와 이름별 `relay`, `worker`)이 갖는다(#1173 에서 정했다).

| 곳 | 공통 지표의 이름 | 기준 | 이유 |
|---|---|---|---|
| 노출 릴레이 | `relay="adserving.impression"` | 발행 지연 p99 5초. 같은 값으로 가장 오래 기다린 미발행 건의 대기도 거른다 | 품질 문서 데이터 무결성의 아웃박스 발행 지연이다. 시도 상한(10회)에 닿아 더는 넘기지 않는 행(`dispatch_abandoned_at` 이 찬 행)은 넣지 않고 `outbox.relay.abandoned` 가 따로 센다. 못 넘긴 노출은 과금이 빠진 것이라 그 지표로 드러나야 한다 |
| 노출 저장 워커 | `worker="adserving.impression-write"` | 가장 오래 기다린 노출의 대기 5초 | 버퍼 용량이 부하 시험 상한(초당 480건)의 약 21초 분량이라 5초면 4분의 1에 이른 것이다. 판정은 대기 시간으로 한다. 용량은 공통 지표 `async_worker_queue_capacity` 로 함께 내, 대기열 길이 ÷ 용량으로 찬 정도를 본다(#1212) |
| 서빙 기록 워커 | `worker="adserving.serve-log-write"` | 가장 오래 기다린 피드의 대기 5초 | 위와 같다 |

| 적을 것 | 피드 조회 |
|---|---|
| 요청 하나의 비용 | DB 읽기 0~3(필터, 필터 업종, 30일 찜은 Valkey 캐시가 없을 때만), 다른 도메인 호출 0~1(회원은 서버 메모리에 30초), Valkey 왕복 4(요청 제한, 배정 전 읽기 다섯을 묶은 파이프라인 1, 내려준 기록, serve 기록 파이프라인). 파이프라인 둘은 연결 풀의 연결을 빌려 쓴다(#1107). 당일 광고 후보는 서버 메모리에서 읽는다(#1042). 응답 뒤 DB 쓰기는 요청이 아니라 묶음 단위다 |
| 처리량 계산 | 목표 처리량(Average-load 10, Stress 25, 상한 50, [시스템 설계](../시스템_설계.md) 5.1) x DB 읽기 최대 3 = 상한에서 초당 150 읽기, 회원 조회를 더하면 200. 캐시가 맞으면 0 이다. 응답 뒤 쓰기(`serve_log`, `feed_visit_daily`)는 서버마다 피드 50건씩 묶어 쓴다 |
| 확인 방법 | 아직 없다. k6 시나리오(광고 서빙 피크, 10:51 무렵)로 대기열 크기와 묶음 수도 함께 잰다 |

| 적을 것 | 노출 수집 |
|---|---|
| 요청 하나의 비용 | DB 읽기 0, Valkey 호출 1(serve 기록 읽기). 후보 소진은 서버 메모리에서 읽고(#1042) 저장된 노출은 확인하지 않는다(#1044). 쓰기는 응답 뒤의 묶음 단위다. 묶음 하나는 INSERT 1문장, 가리기 SELECT 1문장, 커밋 1, 새로 들어간 유효 노출마다 Valkey 호출 1(카운터)이다. 정산의 판정과 원장 쓰기는 릴레이로 옮겼다 |
| 처리량 계산 | 목표 처리량(Stress 240, 상한 480, [시스템 설계](../시스템_설계.md) 5.1)의 쓰기가 서버마다 200ms 에 한 묶음씩 커밋된다. 서버 3대면 초당 약 15 트랜잭션이다. 릴레이가 넘긴 노출마다 정산의 판정 쓰기 1건과 넘긴 표시 UPDATE 1건이 따로 든다. 표시는 묶음마다 한 문장이다. 지금 구성으로 되는지는 재지 않았다 |
| 확인 방법 | 아직 없다. 피드와 같은 k6 시나리오에 노출 요청을 섞는다 |

| 적을 것 | 스와이프 |
|---|---|
| 요청 하나의 비용 | DB 읽기 2(중복 확인, 당일 광고 후보), 다른 도메인 호출 0~1(WISH 면 `endIfCampaignEnded` 가 `CampaignQueryService.findAllById` 1번), DB 쓰기 1~2(찜은 WISH 일 때만, 스와이프), 쓰기마다 커밋 1, Valkey 호출 1~2(당일 이력, WISH 면 `evictWishes` 로 30일 찜 캐시 지우기) |
| 처리량 계산 | 목표 처리량(Stress 240, 상한 480, [시스템 설계](../시스템_설계.md) 5.1. 카드마다 1건이라 노출과 같다) x DB 쓰기 최대 2 = 상한에서 초당 최대 960 쓰기. 노출 수집과 같은 시간대에 몰린다. 지금 구성으로 되는지는 재지 않았다 |
| 확인 방법 | 아직 없다. 피드와 노출의 k6 시나리오에 스와이프를 섞는다 |

필터 조회와 저장은 설정 화면이 부르는 API 라 목표 TPS 와 응답 시간을 두지 않았다(`feed-api-design.md` 성능 목표). 조회는 DB 읽기 2(회원 UNIQUE) 뿐이다. 저장은 DB 쓰기 2 + 고른 업종 수(최대 9)와 읽기 2 다.

| 적을 것 | 찜 목록 조회 |
|---|---|
| 요청 하나의 비용 | DB 읽기 2(회원의 찜, 당일 광고 후보). 찜이 없으면 1 이다. 다른 도메인 호출과 Valkey 호출은 없다 |
| 처리량 계산 | 목표 처리량(Average-load 5, Stress 10, 상한 20, [시스템 설계](../시스템_설계.md) 5.1) x DB 읽기 2 = 상한에서 초당 40 읽기. 둘 다 인덱스를 탄다. 행 수는 그 회원이 찜한 진행 중 캠페인 수다 |
| 확인 방법 | 아직 없다. 부하 시험으로 p99 300ms 를 잰다 |

가게 상세 찜은 `feed-api-design.md` 성능 목표에 TPS 와 응답 시간을 두지 않았고 에러율 0.1% 미만만 둔다. 요청 하나에 DB 읽기 2(당일 광고 후보, 찜 다시 읽기), DB 쓰기 1(찜), Valkey 호출 1(당일 이력), 다른 도메인 호출 1(캠페인 상태, `campaignQueryService.findAllById`)이다. 캠페인이 끝났으면 DB 쓰기 1(종료 표시, `markCampaignEnded`)이 더 든다. 찜 삭제도 같은 목표이고 요청 하나에 DB 쓰기 1(유니크 키로 행 지우기)과 Valkey 호출 1 이다.

| 적을 것 | 집계 조회 |
|---|---|
| 요청 하나의 비용 | 하루 한 번 분석 배치가 부른다. `campaignStats`는 DB 읽기 5회(캠페인별 노출, 시간대별 노출, 슬롯별 노출, 캠페인별 찜, 캠페인별 패스)다. `memberWishCounts`와 `swipedMemberIds`는 각각 그날 스와이프를 읽는 쿼리 1회다. `memberInvalidCounts`는 1회(그날 무효 노출), `memberConcentrations`는 1회(그날 유효 노출을 회원별로 묶고 순위를 매긴다)다 |
| 처리량 계산 | 목표 TPS 는 없다. 그날 노출 행 수에 비례한다. `idx_imp_date_reason` 은 날짜로 범위를 줄이지만 시간대, 슬롯, 회원을 읽으려 행마다 클러스터 인덱스를 다시 읽는다. 하루 노출이 커지면 그 읽기가 비용의 대부분이다 |
| 확인 방법 | 아직 없다. 실제 하루치 규모의 `impression_log`와 `swipe_log`로 집계 메서드의 실행 시간을 잰다. 느리면 날짜가 선두인 커버링 인덱스를 검토한다 |

### 조정 값

부하 시험으로 바꿔 볼 버퍼, 릴레이, 캐시의 값은 코드가 아니라 `application.yml` 의 `adserving.*` 설정이 갖는다(#1170). 다시 빌드하지 않고 환경변수로 바꿔 회차를 돈다. 이 문서에 적은 그 값들의 숫자는 기본값이고, 값을 고른 이유는 `application.yml` 의 같은 자리가 갖는다.

| 묶음 | 설정 키 | 설정 레코드 | 쓰는 곳 |
|---|---|---|---|
| 노출 저장 버퍼 | `adserving.impression.write-buffer.*` | `ImpressionWriteBufferProperties` | `ImpressionWriteBuffer` |
| 노출 릴레이 | `adserving.impression.dispatch.*` | `ImpressionDispatchProperties` | `ImpressionDispatchJob`(주기), `ImpressionDispatchService` |
| 서빙 기록 버퍼 | `adserving.serve-log.buffer.*` | `ServeLogBufferProperties` | `ServeLogBuffer` |
| 캐시 | `adserving.cache.*` | `AdservingCacheProperties` | `CandidateCache`, `MemberInfoCache` |

명세와 업무 규칙의 값(피드 10장, 요청 제한, 하루 노출 2회, 신규 우선 0.8, 진행률 상한 1.2, 보관 기간)과 Valkey 키의 보관 시간은 계약이라 코드에 둔다. 값끼리 맞물리는 것(묶음 <= 용량, 첫 백오프 <= 최대 백오프)을 어기면 앱이 뜨지 않는다.

## 12. 테스트와 미정 사항

6장 상태 변경의 통보 두 가지와 7장 동시성 표의 행, 6장 주요 흐름의 실패 지점에서 시나리오를 뽑았다.

| 시나리오 | Given | When | Then | 테스트 |
|---|---|---|---|---|
| 같은 회원의 요청이 몰림 | 최근 60초에 6번 받았다 | 일곱째 요청이 온다 | `429` 와 남은 초를 올림한 `Retry-After` 를 받고, 거부된 요청은 세지 않는다 | `FeedIntegrationTest.최근_60초_안의_일곱째_요청은_429_와_남은_초를_받는다` |
| 같은 카드가 다시 나옴 | 같은 캠페인을 이번 세션에 한 번, 오늘 두 번 내려줬다 | 같은 세션과 새 세션에서 피드를 요청한다 | 두 경우 모두 그 캠페인이 나오지 않는다 | `FeedIntegrationTest.같은_캠페인은_한_세션에_한_번_하루에_두_번까지만_내려준다` |
| 같은 날 다시 접속함 | 오늘 한 번 피드를 받았다 | 다른 위치에서 다시 받는다 | `feed_visit_daily` 에는 첫 위치만 남는다 | `FeedIntegrationTest.그날_두_번째_요청의_위치는_남기지_않는다` |
| 여러 피드가 한 캠페인을 내려줌 | 그날 유효 노출 수가 노출 상한에 닿았다 | 피드를 요청한다 | 그 캠페인이 나오지 않는다 | `FeedIntegrationTest.그날_유효_노출_수가_노출_상한에_닿은_캠페인은_내려주지_않는다` |
| 예산을 못 읽음 | 00:00 적재 때 `BudgetQueryService` 가 예외를 던진다 | 적재가 돈다 | 후보는 들어가고 예약액은 비어 있다 | `CandidateLoadIntegrationTest.정산을_읽지_못해도_적재는_끝나고_예산은_비어_있다` |
| 예산이 빈 후보 | 후보의 예약액이 비어 있다 | 피드를 요청한다 | 예산 규칙 없이 `200 SERVING` 이고 정산을 부르지 않는다 | `FeedIntegrationTest.예약액을_아직_읽지_못한_후보가_있으면_예산_규칙_없이_서빙을_이어가고_정산을_부르지_않는다` |
| serve 기록을 못 씀(9) | Valkey 쓰기가 실패한다 | 피드를 요청한다 | 응답은 나가고 `use=serve_record` 로 센다 | `FeedValkeyFallbackTest.serve_기록을_쓰지_못해도_예외를_올리지_않고_센다` |
| 대기열이 참(10) | 대기열에 5,000건이 있다 | 피드를 하나 더 넣는다 | 버리고 그 카드 수만큼 센다 | `ServeLogBufferTest.대기열이_차면_버리고_그_피드의_카드_수만큼_센다` |
| 묶음 쓰기가 실패함(11) | DB 쓰기가 한 번 실패한다 | 묶음 둘을 쓴다 | 첫 묶음을 버리고 세며 둘째는 쓴다 | `ServeLogBufferTest.쓰기가_실패하면_그_묶음을_버리고_세며_다음_묶음은_쓴다` |
| 서버가 내려감 | 대기열에 2건이 남았다 | 대기열을 멈춘다 | 남은 것을 모두 쓴다 | `ServeLogBufferTest.멈출_때_남은_것을_모두_쓴다` |
| 쓰는 중에 서버가 내려감 | 작업 스레드가 묶음을 쓰는 중이다 | 대기열을 멈춘다 | 쓰던 묶음을 끊지 않고 마친다 | `ServeLogBufferTest.멈출_때_쓰는_중인_묶음을_끊지_않는다` |
| 같은 노출이 다시 옴 | 유효 노출 1건이 저장됐다 | 같은 사용자가 같은 serveId 를 다시 보낸다 | 다시 판정해 돌려주고 행, 넘기기, 카운터가 한 번뿐이다 | `ImpressionIntegrationTest.저장된_뒤_같은_사용자가_같은_카드를_다시_보내면_다시_판정하고_한_번만_넘기고_센다` |
| 저장되기 전에 다시 옴 | 처음 노출이 아직 큐에 있다 | 같은 노출을 다시 보낸다 | 다시 판정해 `202` 이고 행과 카운터가 한 번뿐이다 | `ImpressionIntegrationTest.저장되기_전에_다시_보내면_다시_판정하고_한_번만_저장하고_센다` |
| 무효 노출의 지표 | 기록이 없는 카드를 보내 저장했다 | 같은 카드를 다시 보낸다 | 사유별 지표가 한 번만 오른다 | `ImpressionIntegrationTest.무효_노출은_저장된_것만_사유별_지표로_한_번_센다` |
| 다른 묶음이 먼저 저장함 | 다른 서버의 묶음이 같은 노출을 먼저 저장했다 | 이 묶음을 쓴다 | 행은 하나이고 카운터를 다시 올리지 않는다 | `ImpressionIntegrationTest.다른_묶음이_먼저_저장한_노출은_세지_않는다` |
| 같은 묶음에 같은 노출이 둘 | 한 묶음에 같은 키가 둘 있다 | 묶음을 쓴다 | 카운터가 한 번이다 | `ImpressionWriteBufferTest.같은_묶음에_같은_노출이_둘이면_한_번만_센다` |
| 큐가 참(4) | 큐에 10,000건이 있다 | 노출을 하나 더 넣는다 | 100ms 기다린 뒤 버리고 센다 | `ImpressionWriteBufferTest.큐가_차면_100ms_기다린_뒤_버리고_센다` |
| 묶음 쓰기가 실패함(5) | DB 쓰기가 한 번 실패한다 | 작업자가 묶음을 쓴다 | 같은 묶음을 다시 써 저장하고 카운터를 올린다 | `ImpressionWriteBufferTest.실패한_묶음을_같은_묶음으로_다시_쓴다` |
| 늘 실패하는 묶음(5) | 한 묶음이 늘 실패한다 | 작업자가 묶음을 쓴다 | 10번 다시 쓴 뒤 버리고 세며 다음 묶음은 쓴다 | `ImpressionWriteBufferTest.상한까지_실패한_묶음은_버리고_세고_다음_묶음을_쓴다` |
| 작업자에 예상 밖 예외 | 커밋 뒤 카운터가 예상 밖 예외를 던진다 | 다음 묶음이 온다 | 작업자가 살아 다음 묶음을 쓴다 | `ImpressionWriteBufferTest.커밋_뒤_예상_밖_예외가_나도_작업자가_살아_다음_묶음을_쓴다` |
| 노출 큐를 멈춤 | 큐에 1,200건이 남았다 | 큐를 멈춘다 | 남은 것을 모두 쓴다 | `ImpressionWriteBufferTest.내려갈_때_남은_것을_모두_쓴다` |
| 묶음 저장이 롤백됨(6) | 행을 넣은 뒤 묶음 트랜잭션 안에서 실패한다 | 큐를 비운다 | 노출도 카운터도 남지 않는다 | `ImpressionIntegrationTest.묶음_저장이_롤백되면_행도_카운터도_남지_않는다` |
| 릴레이가 넘김 | 유효 노출이 커밋됐다 | 릴레이를 두 번 돌린다 | 트랜잭션 밖에서 한 번만 넘기고 넘긴 시각을 적는다 | `ImpressionIntegrationTest.릴레이가_커밋된_유효_노출을_트랜잭션_밖에서_정산에_넘기고_넘긴_시각을_적는다` |
| 무효 노출은 넘기지 않음 | 기록이 없는 카드를 보냈다 | 릴레이를 돌린다 | 저장할 때 넘긴 것으로 적고 정산을 부르지 않는다 | `ImpressionIntegrationTest.무효_노출은_저장할_때_넘긴_것으로_적고_정산에_넘기지_않는다` |
| 정산이 실패로 돌려줌 | 유효 노출이 커밋됐다 | 정산이 실패로 돌려준다 | 넘긴 시각을 적지 않고 시도 횟수만 올린다 | `ImpressionIntegrationTest.정산이_실패로_돌려준_노출은_넘긴_것으로_적지_않고_시도_횟수만_올린다` |
| 정산이 예외를 던짐(릴레이 3) | 넘길 노출이 있다 | 정산이 예외를 던진다 | 아무것도 적지 않고 다음 주기에 다시 넘긴다 | `ImpressionDispatchServiceTest.정산이_예외를_던지면_아무것도_적지_않고_다음_주기에_같은_묶음을_다시_넘긴다` |
| 다른 서버가 도는 중(릴레이 1) | 점유가 있다 | 릴레이를 돌린다 | 읽지도 넘기지도 않는다 | `ImpressionDispatchServiceTest.다른_서버가_점유_중이면_넘기지_않는다` |
| 묶음 저장이 실패함(5) | 묶음 쓰기가 실패한다 | 큐를 비운다 | 카운터를 올리지 않고 쓰지 못한 행으로 센다 | `ImpressionWriteBufferTest.저장이_실패하면_카운터를_올리지_않고_서버가_내려가며_쓰지_못한_행으로_센다` |
| 상한에 닿음 | 카운터가 상한보다 1 작다 | 유효 노출 1건 뒤 피드를 요청한다 | 그 캠페인이 피드에서 빠진다 | `ImpressionIntegrationTest.노출이_쌓여_노출_상한에_닿은_캠페인은_피드에서_빠진다` |
| 같은 카드를 다시 넘김 | 그 카드를 패스했다 | 같은 카드를 찜으로 보낸다 | `applied: false` 이고 스와이프도 찜도 늘지 않는다 | `SwipeIntegrationTest.같은_카드를_다시_넘기면_applied_false_이고_기록이_늘지_않는다` |
| 같은 카드에 WISH 와 PASS 가 함께 옴 | PASS 가 기록을 먼저 넣었다 | WISH 가 찜을 새로 넣고 기록 넣기에서 진다 | 그 찜을 지우고 `applied: false` 다 | `SwipeServiceTest.기록_넣기에서_진_찜은_이_요청이_새로_넣은_찜을_지운다` |
| 같은 카드를 동시에 넘김 | 다른 요청이 먼저 스와이프를 넣었다 | `INSERT IGNORE` 가 0행이다 | `applied: false` 이고 당일 이력에 다시 넣지 않는다 | `SwipeServiceTest.동시에_와서_먼저_넣은_쪽이_있으면_applied_false_이고_당일_이력은_다시_넣지_않는다` |
| 넘긴 캠페인 | 그 캠페인을 패스했다 | 그날 피드를 요청한다 | 그 캠페인이 나오지 않는다 | `SwipeIntegrationTest.찜이나_패스한_캠페인은_그날_피드에_다시_나오지_않는다` |
| 같은 필터를 다시 저장함 | 필터를 저장했다 | 같은 요청을 다시 보낸다 | 정렬과 업종이 처음 저장과 같다 | `FeedFilterIntegrationTest.같은_요청을_두_번_보내도_결과가_같다` |
| 필터를 바꿈 | 업종 둘과 할인율순을 저장했다 | 업종 하나와 거리순으로 저장한다 | 앞의 업종이 남지 않는다 | `FeedFilterIntegrationTest.이미_저장한_필터를_통째로_바꾼다` |
| 저장한 필터로 피드를 받음 | 당일 광고 후보가 한식뿐이다 | 일식만 저장하고 피드를 요청한다 | 카드가 없다 | `FeedIntegrationTest.저장한_업종_필터가_다음_피드_요청에_반영된다` |
| 찜을 먼저 쓰는 순서 | 찜하는 스와이프다 | 스와이프를 보낸다 | 찜, 스와이프, 당일 이력 순으로 쓴다 | `SwipeServiceTest.찜하면_찜을_먼저_넣고_스와이프를_남기고_그날_당일_이력에_넣는다` |
| 남의 찜 | 다른 회원이 같은 캠페인을 찜했다 | 찜 목록을 조회한다 | 내 찜만 찜한 시각 내림차순으로 나온다 | `WishlistIntegrationTest.내_찜만_찜한_시각_내림차순으로_당일_광고_후보의_표시_값과_함께_돌려준다` |
| 당일 광고 후보에 없는 찜 | 어제만 당일 광고 후보였던 캠페인을 찜했다 | 찜 목록을 조회한다 | `storeName`, `storeImageUrl`, `discount` 가 `null` 이고 식별자와 찜한 시각은 있다 | `WishlistIntegrationTest.당일_광고_후보에_없는_캠페인은_표시_값이_null_이다` |
| 찜하지 않은 캠페인을 물음 | 그 캠페인을 찜하지 않았다 | `campaignId` 로 조회한다 | `200` 과 빈 배열이다(#416) | `WishlistServiceTest.campaignId_를_줬는데_그_찜이_없으면_빈_배열이다` |
| 자정 직후의 그날 | 한국 시각 00:30 이다 | 찜 목록을 조회한다 | 당일 광고 후보를 한국 날짜로 읽는다 | `WishlistServiceTest.그날은_한국_시각의_날짜다` |
| 가게 상세에서 처음 찜함 | 당일 광고 후보인 캠페인이다 | 찜한다 | `201` 이고 출처 카드 없이 남으며 당일 이력에 들어간다 | `WishlistIntegrationTest.가게_상세에서_처음_찜하면_201_이고_출처_카드_없이_남고_그날_당일_이력에_들어간다` |
| 가게 상세에서 다시 찜함 | 어제 찜했다 | 같은 캠페인을 찜한다 | `200` 이고 행이 늘지 않으며 처음 찜한 시각을 돌려준다 | `WishlistIntegrationTest.이미_찜한_캠페인이면_200_이고_행이_늘지_않으며_처음_찜한_시각을_돌려준다` |
| 당일 광고 후보에 없는 캠페인을 찜함 | 어제 찜했고 오늘은 당일 광고 후보에 없다 | 찜한다 | `404 ADSERVING-004` 이고 당일 이력에 넣지 않는다(#420) | `WishlistIntegrationTest.당일_광고_후보에_없으면_404_ADSERVING_004_이고_찜이_늘지_않는다` |
| 가게 상세 찜이 실패함(2) | 찜 넣기가 실패한다 | 찜한다 | 당일 이력에 넣지 않는다 | `WishlistServiceTest.찜을_넣지_못하면_당일_이력에_넣지_않는다` |
| 찜을 지움 | 나와 다른 회원이 같은 캠페인을 찜했다 | 내 찜을 지운다 | `204` 이고 내 그 찜만 지워지며 당일 이력에 들어간다 | `WishlistIntegrationTest.찜을_지우면_204_이고_내_그_찜만_사라지며_그날_당일_이력에_들어간다` |
| 찜하지 않은 캠페인을 지움 | 그 캠페인을 찜하지 않았다 | 지운다 | `204` 이고 당일 이력에 들어간다(#547) | `WishlistIntegrationTest.찜하지_않은_캠페인을_지워도_204_이고_그날_당일_이력에_들어간다` |
| 찜 삭제가 실패함 | 행 지우기가 실패한다 | 지운다 | 당일 이력에 넣지 않는다 | `WishlistServiceTest.찜을_지우지_못하면_당일_이력에_넣지_않는다` |
| 캠페인이 끝남 | 두 회원이 그 캠페인을, 한 회원이 다른 캠페인을 찜했다 | 종료 이벤트가 온다 | 그 캠페인의 찜만 종료로 표시되고 쿠폰의 찜 조회에서 빠지며 목록에는 `campaignEnded: true` 로 남는다 | `WishlistCampaignEndedIntegrationTest.캠페인이_끝나면_그_캠페인의_찜만_종료로_표시되고_쿠폰의_찜_조회에서_빠진다` |
| 종료 뒤 가게 상세 찜 | 캠페인이 끝났고 당일 광고 후보 행은 PAUSED 로 남았다 | 가게 상세에서 찜한다 | 찜이 종료로 표시되어 `campaignEnded: true` 로 답하고 쿠폰의 찜 조회에서 빠진다 | `WishlistCampaignEndedIntegrationTest.끝난_캠페인을_가게_상세에서_찜하면_종료로_표시되고_쿠폰의_찜_조회에서_빠진다` |
| 종료 뒤 피드 찜 | 캠페인이 끝났고 당일 광고 후보 행은 PAUSED 로 남았다 | 피드에서 찜으로 넘긴다 | 찜이 종료로 표시되어 쿠폰의 찜 조회에서 빠진다 | `WishlistCampaignEndedIntegrationTest.끝난_캠페인을_피드에서_찜해도_종료로_표시된다` |
| 같은 종료 이벤트가 다시 옴 | 이미 종료로 표시됐다 | 더 늦은 시각으로 다시 온다 | 처음 종료 시각이 남는다 | `WishlistCampaignEndedIntegrationTest.같은_종료_이벤트가_다시_와도_처음_종료_시각이_남는다` |
| 캠페인 종료가 되돌아감 | 종료 트랜잭션이 실패한다 | 종료 이벤트를 받은 뒤 되돌아간다 | 종료 표시도 남지 않는다 | `WishlistCampaignEndedIntegrationTest.캠페인_종료가_되돌아가면_종료_표시도_되돌아간다` |
| 당일 광고 후보 적재 | ACTIVE 와 예약이 있는 PAUSED 캠페인이 있다 | 적재 단계가 돈다 | 캠페인과 가게 값으로 `SERVABLE`, `PAUSED` 가 들어가고 피드 조건에 ACTIVE 만 걸린다 | `CandidateLoadIntegrationTest.서빙_대상을_캠페인과_가게_값으로_적재하고_피드가_그_후보를_찾는다` |
| 늦게 커밋된 이전 적재 | 나중에 읽은 적재가 새 상호를 넣었다 | 먼저 읽은 적재가 예전 상호로 늦게 돈다 | 새 상호가 남는다 | `CandidateLoadIntegrationTest.먼저_읽은_적재가_늦게_커밋해도_나중에_읽은_스냅샷_값이_남는다` |
| 적재가 다시 돔 | 적재 뒤 소진과 더 늦은 멈춤이 들어왔다 | 같은 영업일로 다시 돈다 | 행이 늘지 않고 소진 시각과 멈춤이 남는다 | `CandidateLoadIntegrationTest.다시_돌아도_행이_늘지_않고_소진_시각과_더_늦은_상태_통보가_남는다` |
| 적재 중의 상태 전이 | 적재가 읽은 뒤 캠페인이 멈췄다 | 적재 단계가 돈다 | 재조회로 `PAUSED` 가 된다 | `CandidateLoadIntegrationTest.적재_중에_상태가_바뀐_캠페인은_재조회로_반영한다` |
| 재조회 전에 멈춘 뒤 다시 돈 적재 | 앞 실행이 `SERVABLE` 로 넣고 재조회 전에 멈췄고, 그사이 캠페인이 끝났다 | 적재 단계가 다시 돈다 | 대상에서 빠진 그 행도 재조회로 `PAUSED` 가 된다 | `CandidateLoadIntegrationTest.다시_돈_적재는_앞_실행이_넣고_대상에서_빠진_캠페인도_재조회로_고친다` |
| 가게나 메뉴가 없음 | 가게가 없는 캠페인과 메뉴명을 찾지 못한 메뉴 할인 캠페인이 있다 | 적재 단계가 돈다 | 둘을 빼고 나머지를 적재한다 | `CandidateLoadIntegrationTest.가게나_메뉴를_찾지_못한_캠페인은_빼고_나머지를_적재한다` |
| 보관 기간 삭제 | 테이블마다 경계 하루 앞과 경계 날의 행, 1,001행의 지난 서빙 로그가 있다 | 삭제 작업이 돈다 | 경계 앞만 지워지고 1,000행을 넘는 서빙 로그도 나눠 다 지워진다 | `LogRetentionIntegrationTest.테이블마다_보관_기간이_지난_영업일만_지우고_지운_수를_돌려준다` |
| 대상 인원 집계 | 최근 7일 안과 밖, 오늘의 접속, 남성, 여성, OTHER 회원이 있다 | 집계 단계가 돈다 | 7일 안 접속만 회원마다 한 번 세고 OTHER 는 ALL 칸에만 든다 | `StoreAudienceIntegrationTest.최근_7일_접속만_회원마다_한_번_세고_OTHER_는_ALL_칸에만_넘긴다` |
| 대상 인원을 가게 단위로 넘김 | 서빙 대상 가게가 30곳이다(1,440칸) | 집계 단계가 돈다 | 가게마다 칸이 한 호출에 모두 들어간다 | `StoreAudienceServiceTest.가게_하나의_칸은_한_호출에_모두_넘긴다` |
| 반경 가장자리의 격자선 | 3km 원의 가장자리가 격자선 바로 너머에 걸린다 | 집계 단계가 돈다 | 격자선 너머 약 2,998m 의 회원도 3,000m 칸에 든다 | `StoreAudienceCounterTest.반경_가장자리가_격자선을_넘으면_그_너머의_회원도_센다` |
| 지난 후보 정리 | 8일 전, 7일 전 후보가 있다 | 오늘 적재가 돈다 | 8일 전 후보만 지워진다 | `CandidateLoadIntegrationTest.보관_기간_7일이_지난_영업일의_후보만_지운다` |
| 끝난 찜 정리 | 10/1 23:59, 10/2 00:00 에 끝난 찜과 진행 중인 찜이 있다 | 10/5 정리 단계가 돈다 | 10/1 에 끝난 찜만 지워진다 | `WishlistCampaignEndedIntegrationTest.정리_단계는_끝난_날을_빼고_3일이_지난_찜만_지운다` |
| 쿠폰이 찜을 물음 | 한 회원이 두 캠페인을, 다른 회원이 한 캠페인을 찜했다 | 단건과 목록을 조회한다 | 둘이 같은 찜을 유효하다고 본다 | `WishlistQueryIntegrationTest.단건_조회와_목록_조회가_같은_찜을_유효하다고_본다` |
| 쿠폰이 묶음으로 찜을 물음 | 유효한 찜, 끝난 캠페인의 찜, 다른 캠페인의 찜, 지운 찜, 찜 없는 회원이 있다 | 캠페인별 회원 일괄 조회를 부른다 | 유효하게 찜한 회원만 나오고 회원마다 단건 조회와 같다(#578) | `WishlistQueryIntegrationTest.캠페인을_유효하게_찜한_입력_회원만_돌려주고_회원마다_단건_조회와_같다` |
| 찜을 지운 뒤 쿠폰이 물음 | 찜 행을 지웠다 | 단건과 목록을 조회한다 | 둘 모두에서 빠진다 | `WishlistQueryIntegrationTest.찜을_지우면_두_조회_모두에서_빠진다` |
| 캠페인이 멈추고 재개됨 | 같은 캠페인의 오늘 행과 내일 행, 다른 캠페인의 오늘 행이 있다 | 오늘로 멈춤과 재개를 통보한다 | 오늘 그 캠페인 행만 피드에서 빠졌다가 다시 나온다 | `CandidateStatusChangedIntegrationTest.멈추면_그날_그_캠페인_후보만_피드에서_빠지고_재개하면_다시_나온다` |
| 상태 통보의 순서가 바뀜 | 멈춤이 반영됐다 | 더 이른 재개와 같은 시각의 재개가 온다 | 멈춘 상태가 남는다 | `CandidateStatusChangedIntegrationTest.더_이른_전이가_늦게_와도_상태가_되돌아가지_않는다` |
| 소진된 후보의 재개 | 소진된 뒤 멈췄다 | 재개를 통보한다 | 상태는 `SERVABLE` 이지만 피드에 나오지 않는다 | `CandidateStatusChangedIntegrationTest.소진된_후보는_재개돼도_피드에_나오지_않는다` |
| 캠페인의 상태 전이가 되돌아감 | 전이 트랜잭션이 실패한다 | 멈춤 통보를 받은 뒤 되돌아간다 | 후보의 상태도 남지 않는다 | `CandidateStatusChangedIntegrationTest.캠페인의_상태_전이가_되돌아가면_후보의_상태도_되돌아간다` |
| 상태 통보가 온 날 후보가 없음 | 후보가 없다 | 멈춤을 통보한다 | 예외 없이 넘어가고 센다 | `CandidateStatusChangedIntegrationTest.당일_광고_후보가_없어도_예외_없이_넘어간다`, `CandidateStatusServiceTest.그_영업일의_후보가_없으면_예외_없이_넘어가고_센다` |
| 소진 통보 | 같은 캠페인의 오늘 행과 내일 행, 다른 캠페인의 오늘 행이 있다 | 오늘로 소진을 통보한다 | 오늘 그 캠페인 행에만 받은 시각이 들어간다 | `CandidateSoldOutIntegrationTest.받은_영업일의_그_캠페인_후보에만_받은_소진_시각을_쓴다` |
| 같은 소진 통보가 다시 옴 | 이미 소진됐다 | 더 늦은 시각으로 다시 통보한다 | 처음 소진 시각이 남는다 | `CandidateSoldOutIntegrationTest.다시_불러도_처음_소진_시각이_남는다` |
| 소진이 다른 서버에 감 | 서버 메모리에 당일 광고 후보가 있고 시계가 멈춰 있다 | 소진을 통보한다 | Valkey 알림으로 메모리의 그 후보가 소진이 된다 | `CandidateSoldOutIntegrationTest.소진을_쓰면_Valkey_알림으로_서버_메모리의_후보도_소진이_된다` |
| 알림을 놓침 | 메모리에 당일 광고 후보가 있다 | 5초가 지나 다시 읽는다 | 통째로 다시 읽어 소진이 보인다 | `CandidateCacheTest.오초가_지나면_통째로_다시_읽는다` |
| 회원 캐시 | 온보딩을 마친 회원을 읽었다 | 29초와 30초 뒤 다시 읽는다 | 29초 뒤는 회원 도메인을 부르지 않고 30초 뒤는 부른다. 온보딩 미완료는 캐시하지 않는다 | `MemberInfoCacheTest.온보딩_미완료와_없는_회원은_캐시하지_않는다` |
| 필터 캐시가 있음 | Valkey 에 필터가 있다 | 피드를 요청한다 | DB 를 읽지 않고 그 필터로 거른다 | `FeedServiceTest.필터_캐시가_있으면_DB_를_읽지_않고_그_필터로_거른다` |
| 필터를 저장함 | 필터를 저장한다 | 커밋된다 | 커밋 뒤 필터 캐시를 지운다 | `FeedFilterServiceTest.저장하면_커밋된_뒤에_필터_캐시를_지운다` |
| 찜 스와이프 | 찜으로 넘긴다 | 기록이 커밋된다 | 그날 30일 찜 캐시를 지운다 | `SwipeServiceTest.찜하면_찜을_먼저_넣고_스와이프를_남기고_그날_당일_이력에_넣는다` |
| 피드 상태를 못 읽음(9) | Valkey 파이프라인이 실패한다 | 피드를 요청한다 | 다섯 모두 우회하고 쓰임새마다 센다 | `FeedValkeyFallbackTest.피드_상태를_읽지_못하면_다섯_모두_우회하고_쓰임새마다_센다` |
| 다시 읽기가 실패함 | 메모리에 당일 광고 후보가 있다 | DB 가 시간 초과한다 | 이전 후보를 쓰고 센다 | `CandidateCacheTest.다시_읽기가_실패하면_이전_후보를_쓰고_센다` |
| 알림을 보내지 못함 | Valkey 가 멈췄다 | 후보를 바꾼다 | 예외 없이 센다 | `CandidateChangeNotifierTest.Valkey_가_멈추면_알리지_못한_것을_세고_예외를_올리지_않는다` |
| 당일 광고 후보가 없음 | 다른 영업일의 후보만 있다 | 소진을 통보한다 | 예외 없이 아무것도 바꾸지 않고 센다 | `CandidateSoldOutIntegrationTest.그_영업일의_후보가_없으면_예외_없이_아무것도_바꾸지_않는다`, `CandidateStateUpdaterImplTest.그_영업일의_후보가_없으면_예외_없이_넘어가고_센다` |
| 분석이 하루 노출을 셈 | 유효, 소진 뒤, 무효 두 사유의 노출이 여러 시간대와 슬롯에 있다 | `campaignStats` 를 부른다 | 시간대 합과 슬롯 합이 유효 노출과 같고 다른 날은 세지 않는다 | `AdservingStatsQueryIntegrationTest.판정_사유_시간대_슬롯을_캠페인별로_세고_시간대_합과_슬롯_합이_유효_노출과_같다` |
| 하루 종일 받은 노출 | 00:05, 09:30, 13:20, 23:59 에 받은 유효 노출이 있다 | `campaignStats` 를 부른다 | 각 시의 칸에 하나씩 센다 | `AdservingStatsQueryIntegrationTest.받은_시각의_시를_0시부터_23시까지_그대로_센다` |
| 자정을 넘겨 받은 노출 | 23:50 에 내려준 카드를 00:10 에 받는다 | 노출을 보낸다 | 받은 날로 저장하고 넘기며 그날 카운터를 올린다 | `ImpressionIntegrationTest.자정을_넘겨_받은_노출은_받은_날로_저장하고_넘기며_그날_카운터를_올린다` |
| 찜이나 패스만 있는 캠페인 | 그날 노출 없이 찜과 패스만 있다 | `campaignStats` 를 부른다 | 노출 0 과 찜 수, 패스 수로 나온다 | `AdservingStatsQueryIntegrationTest.그날_피드_카드의_찜과_패스를_따로_세고_다른_날은_세지_않는다` |
| 회원별 찜 수 | 찜한 회원, 패스만 한 회원, 다른 날 찜한 회원이 있다 | `memberWishCounts` 를 부른다 | 그날 찜한 회원만 회원 ID 순으로 나온다 | `AdservingStatsQueryIntegrationTest.그날_회원별_찜만_세어_회원_ID_순으로_돌려주고_패스만_한_회원과_다른_날은_넣지_않는다` |
| 스와이프한 회원 | 같은 회원의 찜과 패스, 다른 날에만 스와이프한 회원이 있다 | `swipedMemberIds` 를 부른다 | 그날 스와이프한 회원이 한 번씩 나온다 | `AdservingStatsQueryIntegrationTest.그날_찜하거나_넘긴_회원을_한_번씩만_돌려주고_다른_날에만_스와이프한_회원은_넣지_않는다` |
| 부정 이용 회원 | 한 회원이 무효 노출을 여러 사유로 보냈다 | `memberInvalidCounts` 를 부른다 | (캠페인, 회원)마다 사유별 건수다 | `AdservingStatsQueryIntegrationTest.무효_노출을_캠페인과_회원별로_사유마다_세고_유효_노출과_다른_날은_넣지_않는다` |
| 노출이 소수 회원에 몰림 | 회원 넷의 유효 노출이 4, 3, 3, 1 건이다 | 상위 2명으로 `memberConcentrations` 를 부른다 | 회원 수 4, 상위 합 7 이다 | `AdservingStatsQueryIntegrationTest.유효_노출이_많은_상위_회원의_합과_회원_수를_세고_무효_노출은_넣지_않는다` |

| 미정 항목 | 어디까지 정해졌나 | 막는 것 |
|---|---|---|
| 탐색 반경을 넓히는 기준 | 10장 미만으로 임시로 정했다 | 없다. 기준이 정해지면 `FeedAssembler` 한 곳을 바꾼다 |
| 서빙 로그 대기열의 크기와 묶음 수 | 5,000건과 50건으로 임시로 정했다 | 없다. 부하 시험 뒤 `adserving.serve-log.buffer` 의 두 값을 바꾼다(11장 조정 값) |
| 노출 저장 큐의 크기, 묶음 수, 대기 상한 | 10,000건, 500건, 200ms 로 정했다(#1038) | 없다. 부하 시험 뒤 `adserving.impression.write-buffer` 의 값을 바꾼다(11장 조정 값) |
| 세션을 늘리는 활동 | 피드 요청으로만 임시로 정했다 | 스와이프와 노출 요청도 세션을 늘릴지 정해야 한다. 두 API 모두 아직 늘리지 않는다 |
| 가게 상세 찜의 퍼널 기록 | 스와이프 찜만 분석에 간다. 분석이 `swipe_log` 를 `AdservingStatsQueryService` 로 읽는다 | 가게 상세에서 찜한 것은 퍼널의 `wish` 에 잡히지 않는다. 분석이 원하면 집계 조회에 더한다 |
| 고를 수 있는 업종 코드 | store 의 CHECK 와 같은 목록을 광고 서빙 요청 타입에 따로 둔다(#411 에서 임시로 정했다) | 업종이 늘면 두 곳을 고쳐야 한다. store 가 업종 목록을 `contract` 로 공개하면 그것으로 검사한다 |
| 필터가 없는 회원의 기본값 | `FeedFilterService` 와 `FeedService` 가 따로 정한다(#411 에서 임시로 정했다) | 없다. 기본값이 바뀌면 두 곳을 고친다 |
