#!/usr/bin/env bash
#
# lc-infra 의 member-env.sh 로 띄운 부하 시험 환경에서 광고 서빙 시험을 돌린다(#997).
# 인스턴스에 SSM Run Command 로 스크립트를 보내고 끝날 때까지 기다려 출력을 보인다.
#
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh seed [회원 수]          시험 데이터를 RDS 에 넣는다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh prepare                 그날 00:00 묶음을 다시 돌린다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh run <이름> <회원 시작 번호> [초당 피드] [유지 시간] [--scenario feed] [--profile cpu|wall|both]
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh metrics <시작 ms> <끝 ms>  그 구간의 서버 지표
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh rows                    시험 데이터의 행 수
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh drain <이름> [건수]       대기 노출을 넣고 릴레이가 다 비우는 시간과 그 구간의 지표를 잰다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh clean                   drain 회차 사이에 노출, 판정, 원장 DEDUCT 를 비운다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh switch <sha> [--tracing <이름>] [--no-pool] [--env|--app-env|--batch-env KEY=VALUE]...  앱과 배치를 그 커밋 이미지로 다시 띄운다. GHCR 에 있어야 한다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh reset [회원 수]         Valkey 를 비우고 시험 데이터를 다시 넣는다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh snapshot [회원 수]      시드를 넣은 DB 를 스냅샷으로 남긴다. 이름은 snapshot-name 이 낸다(lc-infra #25)
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh snapshot-name [회원 수] 그 꼴의 스냅샷 이름을 낸다. MEMBER_DB_SNAPSHOT 에 주고 member-env.sh up 하면 DB 를 그 스냅샷에서 만든다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh seed-plan [회원 수]     환경을 띄우기 전에 스냅샷마다 첫 reset 이 되돌리는지 멈추는지 낸다. MEMBER_DB_SNAPSHOT 을 주면 그 하나만 본다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh profile <이름> [초] [cpu|wall|both]  API 서버에 프로파일링을 붙인다
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh version <버전> --sha <sha> [--from measure|diag] [--scenario feed] [--no-pool] [--env|--app-env|--batch-env KEY=VALUE]... [--rate 초당 피드] [--hold 유지 시간] [--servers 대수] [--runs 측정 회차 수]
#                      버전 하나를 switch, 측정 1회(--runs 로 3회까지 늘린다, 회차마다 API 서버 2대에서 시작, --servers 를 주면 그 대수로 묶음)까지 돌고 멈춘다. 회차마다 reset, prepare 를 먼저 부른다. --from diag 는 진단 회차를 돈다(#1306, #1361)
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh capacity <이름> --sha <sha> --servers <대수> --steps <초당 피드,...> [--hold 유지 시간] [--scenario feed]
#                      API 서버를 그 대수로 묶고 계단마다 reset 뒤 run 을 돈다. 처음 깨진 계단에서 멈추고 운영 값으로 되돌린다(#1417)
#   AWS_PROFILE=<프로필> loadtest/adserving/run.sh plan <계획 파일> [--diag|--skip-diag]  측정 계획의 다음 걸음 하나를 간다(#1307). 계획은 loadtest/adserving/plans/ 에 있다
#
# run 의 끝에 --profile cpu|wall|both 를 주면 회차 내내 프로파일링을 붙인다. both 는 cpu 와 wall 을 한 기록(JFR)으로 함께 뜬다. 회차가 끝나면 경고 로그 건수를 결과 문서에 적고 커밋한다.
# run 의 --scenario feed 는 노출을 보내지 않고 피드만 보낸다(feed.js). 주지 않으면 피드와 노출을 보낸다(feed_impression.js).
# 피드만 보낸 회차는 경고 로그 건수를 피드 서빙 결과 문서에 적는다.
# switch 에 --tracing <이름> 을 주면 OpenTelemetry 에이전트를 붙여 띄우고, 주지 않으면 뗀다. 이름은 트레이싱의 run 라벨이 된다.
# switch 에 --no-pool 을 주면 Valkey 연결 풀을 끄고 띄운다. 주지 않으면 켠다.
# switch 에 --env KEY=VALUE 를 주면 그 환경변수를 넣어 띄운다. 여러 번 줄 수 있다. 다시 빌드하지 않고 조정 값(예: ADSERVING_IMPRESSION_WRITEBUFFER_BATCHSIZE=1000)을 바꿔 잰다(#1170).
# --env 는 앱과 배치에 같게, --app-env 와 --batch-env 는 그 역할에만 넣는다(#1244).
# 첫 인자를 --local 로 주면 lc-infra 의 로컬 구성을 대상으로 seed, reset, prepare, run, metrics, profile 을 같은 인자로 돌린다.
# 로컬의 switch 는 커밋 없이 [--tracing <이름>] [--no-pool] [--env|--app-env|--batch-env KEY=VALUE]... 만 받아 로컬 앱과 배치를 다시 띄운다. 배치는 lc-infra 의 compose.lt-like.yaml 로 따로 뜬다.
# drain 은 노출 API 를 부르지 않는다. 회차마다 같은 수의 대기 노출만 비우므로 밀림이 다음 회차로 넘어가지 않는다(#1198).
# drain 은 노출이 남아 있으면 멈춘다. 회차 사이에 clean 을 부른다(#1283).
# 시나리오와 시드 생성기는 떠 있는 앱과 같은 커밋(SSM current-sha)에서 받는다. 값이 없으면 develop 이다.
# LOADTEST_REF 로 브랜치나 커밋을 따로 고를 수 있다.
# 시드는 시스템 설계의 규모다. 가게 수 SEED_STORES(기본 10000), 지난 기록의 일수 SEED_HISTORY_DAYS(기본 10)와 하루 행 수 SEED_HISTORY_ROWS(기본 600000)로 바꾼다(#37).
# SEED_AREA_KM(기본 6.3)은 회원과 가게, k6 의 요청 위치를 흩는 정사각형의 한 변(km)이다. 0 이면 중심 가까이 둔다.
# SEED_FILTER_PERCENT(기본 30)는 피드 필터를 저장한 회원의 비율이다. 0 이면 필터 표를 비워 둬 필터 없이 잰 이전 회차와 같은 조건이 된다(#129).
# SEED_NO_DISPATCH=1 은 노출 로그의 dispatched_at 과 dispatch_attempts 를 빼고 넣는다. 그 열이 없는 노출 수집 v1(서빙 마이그레이션 V7)에 지난 기록을 넣을 때 쓴다.
# SEED_SNAPSHOT_TAG 는 스냅샷 이름 뒤에 붙는 표시다. 시드의 꼴이 같아도 서빙 마이그레이션 수준이 다른 스냅샷을 가른다. 예: SEED_SNAPSHOT_TAG=v8
# 로컬에서 빠르게 돌릴 때는 SEED_STORES=1000 SEED_AREA_KM=0 SEED_HISTORY_DAYS=0 으로 기록이 없는 작은 시드를 쓴다.
# seed, reset 과 그것을 부르는 version, plan 이 같은 값을 쓴다. 지난 기록을 넣으면 seed 의 원격 명령 상한이 SEED_TIMEOUT(기본 3600초)이다.
# AWS 에서 지난 기록을 넣는 seed 는 Multi-AZ 와 백업 보존 기간을 낮춰 넣고 끝나면 원래 값으로 되돌린 뒤에 끝난다. SEED_LOWER_DB=0 을 주면 RDS 를 건드리지 않고 Multi-AZ 를 켠 채 넣는다.
# 어느 쪽이든 시험은 운영과 같은 구성에서 잰다.
set -euo pipefail

LOCAL=""
[ "${1:-}" = --local ] && { LOCAL=1; shift; }
DOMAIN_EVENT_PREFIX=ADSERVING_
# 회차가 끝나면 lc-infra 의 캡처가 대시보드의 도메인 폴더에서 광고 서빙만 찍는다(#1305)
DOMAIN_SNAPSHOT=adserving
#
# 기준 초과 표의 API 와 백그라운드 작업(워커, 릴레이)을 Call Tree 의 진입점 함수로 잇는다(#1365). 진단 회차의 캡처가 넘은 것을 펼친다.
# cron 작업은 이름이 클래스.메서드() 라 적지 않는다. 메서드 이름이 바뀌면 여기를 고친다. 맞지 않으면 캡처가 어느 진입점에도 없다고 출력한다
#
CALLTREE_ENTRIES='GET /v1/feed=FeedController.getFeed
POST /v1/impressions=ImpressionController.record
adserving.impression=ImpressionDispatchJob.dispatchPending
adserving.impression-write=ImpressionWriteBuffer.runWorker
adserving.serve-log-write=ServeLogBuffer.runWorker'

# 기준 초과 표의 API 대표 값은 k6 가 본 성공한 요청의 p99 다(#1463). 로컬은 ALB 가 없어 이 값으로 판정한다. k6 의 api 꼬리표를 그 API 이름으로 잇는다
K6_API_ROUTES='feed=GET /v1/feed,impression=POST /v1/impressions'
# 광고 서빙의 데우기 초다(#1457). 단계와 램프업은 공통(loadtest/lib/phases.js, common.sh)이 갖고 데우기 길이는 도메인이 정한다(#1468).
# 4분은 v1 을 3대로 묶어 --warmup 6m 으로 돌린 회차에서 요청당 앱 CPU 와 JIT 컴파일 시간이 평평해진 때다(2026-12-02). run 의 --warmup 으로 바꾼다
WARMUP_SECONDS=240
# run 이 시작 번호부터 쓰는 회원 수다. 한 회원은 60초에 6번까지 피드를 받아 초당 피드 x 10 보다 커야 한다(feed_common.js)
RUN_MEMBERS=12000
SEED_STORES="${SEED_STORES:-10000}"
SEED_HISTORY_DAYS="${SEED_HISTORY_DAYS:-10}"
SEED_HISTORY_ROWS="${SEED_HISTORY_ROWS:-600000}"
SEED_AREA_KM="${SEED_AREA_KM:-6.3}"
SEED_FILTER_PERCENT="${SEED_FILTER_PERCENT:-30}"
# SEED_NO_DISPATCH=1 은 노출 로그의 dispatched_at 과 dispatch_attempts 를 빼고 넣는다. 그 열이 없는 노출 수집 v1(서빙 마이그레이션 V7)에 지난 기록을 넣을 때 쓴다
SEED_NO_DISPATCH="${SEED_NO_DISPATCH:-0}"
SEED_LOWER_DB="${SEED_LOWER_DB:-1}"
GEN_NO_DISPATCH=""; [ "$SEED_NO_DISPATCH" = 1 ] && GEN_NO_DISPATCH="--no-dispatch"
# 0, 0.0, 00 은 모두 근거리 모드다. 한 번 정규화해 시드와 요청 범위, k6 호환성 검사가 같은 모드를 쓴다
[[ "$SEED_AREA_KM" =~ ^([0-9]+([.][0-9]*)?|[.][0-9]+)$ ]] || { echo "SEED_AREA_KM 은 숫자(km)로 준다" >&2; exit 1; }
if [ "$(awk -v a="$SEED_AREA_KM" 'BEGIN { print (a + 0 == 0) }')" = 1 ]; then SEED_AREA_KM=0; fi
[ "$(awk -v a="$SEED_AREA_KM" 'BEGIN { print (a + 0 < 1000) }')" = 1 ] || { echo "SEED_AREA_KM 은 1000 미만으로 준다" >&2; exit 1; }
# 생성기가 받는 범위다. 어긋나면 DB 와 캐시를 비운 뒤가 아니라 시작할 때 막는다
[[ "$SEED_STORES" =~ ^[0-9]+$ ]] && [ "$SEED_STORES" -ge 1 ] && [ "$SEED_STORES" -le 999999 ] || { echo "SEED_STORES 는 1 이상 999,999 이하의 정수로 준다" >&2; exit 1; }
[[ "$SEED_HISTORY_DAYS" =~ ^[0-9]+$ ]] || { echo "SEED_HISTORY_DAYS 는 0 이상의 정수로 준다" >&2; exit 1; }
[[ "$SEED_FILTER_PERCENT" =~ ^[0-9]+$ ]] && [ "$SEED_FILTER_PERCENT" -le 100 ] || { echo "SEED_FILTER_PERCENT 는 0 이상 100 이하의 정수로 준다" >&2; exit 1; }
# 하루 행 수는 일수가 0이어도 생성기에 넘기므로 정수여야 한다. 범위는 일수가 있을 때만 본다
[[ "$SEED_HISTORY_ROWS" =~ ^[0-9]+$ ]] || { echo "SEED_HISTORY_ROWS 는 정수로 준다" >&2; exit 1; }
if [ "$SEED_HISTORY_DAYS" -gt 0 ]; then
  [ "$SEED_HISTORY_ROWS" -ge 1 ] && [ "$SEED_HISTORY_ROWS" -le 10000000 ] || { echo "SEED_HISTORY_ROWS 는 1 이상 10,000,000 이하의 정수로 준다" >&2; exit 1; }
fi
SEED_TIMEOUT="${SEED_TIMEOUT:-3600}"
# version 이 쓰는 값이다(#1306). 그날 00:00 묶음을 다시 돌린다
PREPARE_STEP=1
# 따로 준 결과 문서는 시나리오가 바꾸지 않는다
RESULT_DOC_GIVEN="${RESULT_DOC:-}"
RESULT_DOC="${RESULT_DOC:-docs/design/adserving/loadtest/노출_수집_부하_시험_결과.md}"
# capacity 의 결과 문서다(#1417). 노출 수집 결과와 섞지 않는다
CAPACITY_DOC="docs/design/adserving/loadtest/서버_처리량_시험_결과.md"
FEED_SERVING_RESULT_DOC="docs/design/adserving/loadtest/피드_서빙_부하_시험_결과.md"
# 공통 지표 뒤에 묻는 광고 서빙의 지표다. 꼴은 loadtest/lib/common.sh 가 정한다
DOMAIN_METRICS='
served_cards_inc sum(increase(adserving_served_cards_total[$W]))
serve_log_failed_inc sum(increase(adserving_serve_log_failed_total[$W]))
serve_log_dropped_inc sum(increase(adserving_serve_log_dropped_total[$W]))
# 노출 수집 v2 부터의 릴레이와 v3 부터의 저장 큐다. 그 전 버전에는 지표가 없어 비어 나온다
impression_dispatch_backlog_max max_over_time(sum(adserving_impression_dispatch_backlog)[$W:5s])
impression_queue_max max_over_time(sum(adserving_impression_queue_size)[$W:5s])
impression_dropped_inc sum(increase(adserving_impression_dropped_total[$W]))
impression_write_failed_inc sum(increase(adserving_impression_write_failed_total[$W]))
impression_write_lost_inc sum(increase(adserving_impression_write_lost_total[$W]))
# 릴레이가 정산 한 번에 걸린 시간의 평균과 초당 넘긴 건수다. 릴레이 처리량의 상한을 가른다
relay_deduct_avg_s sum(increase(adserving_impression_dispatch_deduct_seconds_sum[$W]))/sum(increase(adserving_impression_dispatch_deduct_seconds_count[$W]))
relay_deduct_rows_per_s sum(rate(adserving_impression_dispatch_deduct_batch_sum[$W]))
'
# 유지 구간의 유실이다(#1557). 식은 운영 경보(lc-infra AdservingImpressionLossHigh, AdservingServeLogLossHigh)와 같고 목표는 feed-api-design.md 의 "유실 목표" 다. 꼴은 loadtest/lib/common.sh 가 정한다
DOMAIN_LOSS='
노출 ;; 0.01 ;; sum(increase(http_server_requests_seconds_count{uri="/v1/impressions", status="202"}[$W])) ;; (sum(increase(adserving_impression_dropped_total[$W])) or vector(0)) + (sum(increase(adserving_impression_write_lost_total[$W])) or vector(0))
서빙 로그 ;; 0.01 ;; sum(increase(adserving_served_cards_total[$W])) ;; (sum(increase(adserving_serve_log_dropped_total[$W])) or vector(0)) + (sum(increase(adserving_serve_log_failed_total[$W])) or vector(0))
'
# 결과 문서의 상세 표에 적는 광고 서빙 지표의 뜻이다. 꼴은 loadtest/lib/common.sh 의 COMMON_METRIC_NOTES 와 같다
DOMAIN_METRIC_NOTES='
served_cards_inc 피드로 내보낸 카드 수
serve_log_failed_inc 서빙 로그를 쓰다 실패해 버린 행 수
serve_log_dropped_inc 서빙 로그 대기열이 차 버린 카드 수
impression_dispatch_backlog_max 정산에 넘기지 않은 노출 수의 최대
impression_queue_max 노출 저장 대기열 길이의 최대(API 서버 합)
impression_dropped_inc 노출 저장 대기열이 차 버린 노출 수
impression_write_failed_inc 노출 묶음 쓰기가 실패한 횟수(다시 쓴다)
impression_write_lost_inc 다시 써도 실패해 버린 노출 수
relay_deduct_avg_s 릴레이가 정산 차감 한 번에 걸린 평균 시간(초)
relay_deduct_rows_per_s 릴레이가 초당 정산에 넘긴 노출 수
'
. "$(dirname "$0")/../lib/common.sh"

#
# 시드는 API 서버에서 돈다. DB 보안 그룹이 부하 생성기를 받지 않아서다(부하 시험 문서 3장).
# API 서버에는 저장소 사본이 없어 지금 작업 트리의 생성기를 명령에 실어 보낸다. 로컬과 같은 생성기로 시드를 만든다.
#
#
# switch 의 선택지를 읽어 label, nopool, extra, app_extra, batch_extra 를 정한다. 셋 모두 KEY=VALUE 를 줄마다 하나씩 담는다.
# --env 는 앱과 배치에 같게, --app-env 와 --batch-env 는 그 역할에만 넣는다(#1244). API 서버와 배치 서버의 DB 시간 제한처럼 값이 다를 때 쓴다.
#
switch_options() {
  label=""; nopool=""; extra=""; app_extra=""; batch_extra=""; fresh_db=""
  local opt pair key
  while [ $# -gt 0 ]; do
    opt="$1"
    case "$opt" in
      --tracing) label="${2:?--tracing 뒤에 이름을 준다}"; shift 2; continue ;;
      --no-pool) nopool=1; shift; continue ;;
      # 다시 띄우기 전에 데이터베이스를 다시 만든다(#1578). 측정의 첫 회차가 reset 에서 서버를 또 다시 띄우지 않게 version 이 준다
      --fresh-db) fresh_db=1; shift; continue ;;
      --env|--app-env|--batch-env) ;;
      *) die "모르는 선택지다: $opt" ;;
    esac
    pair="${2:-}"; key="${pair%%=*}"
    [[ "$pair" =~ ^[A-Z_][A-Z0-9_]*= ]] || die "$opt 뒤에 KEY=VALUE 를 준다. KEY 는 대문자 환경변수 이름이다: $pair"
    # 줄바꿈은 값 하나를 여러 환경변수로 쪼개고, 다른 제어 문자는 compose 가 덮어쓰기 파일을 읽지 못하게 한다
    [[ "$pair" != *[[:cntrl:]]* ]] || die "$opt 의 VALUE 에 줄바꿈이나 제어 문자를 넣지 않는다: $key"
    case "$key" in
      JDK_JAVA_OPTIONS|OTEL_*|SPRING_DATA_REDIS_LETTUCE_POOL_ENABLED)
        die "$opt 로 $key 를 주지 않는다. 그 키는 --tracing 과 --no-pool 이 쓴다" ;;
    esac
    # 한 역할에 같은 키가 둘이면 compose 가 덮어쓰기 파일을 읽지 못해, current-sha 를 바꾼 뒤 다시 띄우다 멈춘다
    case "$opt" in
      --env) [[ $'\n'"$extra$app_extra$batch_extra" != *$'\n'"$key="* ]] || die "$key 를 두 번 주었다" ;;
      --app-env) [[ $'\n'"$extra$app_extra" != *$'\n'"$key="* ]] || die "앱에 $key 를 두 번 주었다" ;;
      --batch-env) [[ $'\n'"$extra$batch_extra" != *$'\n'"$key="* ]] || die "배치에 $key 를 두 번 주었다" ;;
    esac
    case "$opt" in
      --env) extra="$extra$pair"$'\n' ;;
      --app-env) app_extra="$app_extra$pair"$'\n' ;;
      --batch-env) batch_extra="$batch_extra$pair"$'\n' ;;
    esac
    shift 2
  done
}

#
# 시험 DB 에 셸 명령을 보낸다. 명령은 mysql 로 그 DB 를 부른다. 로컬은 mysql 을 로컬 컨테이너로 잇고, 부하 시험 환경은 API 서버에서 돌린다.
#
db_run() {
  if [ -n "$LOCAL" ]; then
    ( mysql() { local_mysql "$@"; }; eval "$1" )
    return
  fi
  remote "$(instance app)" 1200 "set -euo pipefail
$DB_ENV
$1"
}

#
# 지난 기록을 넣은 시드를 시험일 행만 되돌려 다시 쓰는 장치다(rewind). 회차마다 데이터베이스를 다시 만들고 기록을 다시 넣는 데는 시드가 커서 오래 걸린다.
# 시드 직후 표마다 행 수를 lt_seed_counts 에 남긴다. 되돌릴 때 그때 비어 있던 표는 시험이 쓴 것뿐이라 모두 비우고(분석의 event_log, 쿠폰 재고처럼 시드 목록에 없는 표를 이것이 잡는다),
# 지난 기록 표 셋은 시드의 rewind 가 시험일 이후 행만 지운다. 끝나면 행 수가 남긴 값과 같은지 본다. 다르면 멈춘다.
# 일부러 달라지는 표(앱이 스스로 쌓는 표)는 REWIND_ALLOW 에 표 이름을 공백으로 준다. 큰 기록 표 셋과 Flyway 이력 표(flyway_), lt_ 로 시작하는 보조 표는 세지 않는다.
#
IFS= read -r -d '' COUNTS_SH <<'SH' || true
# 앱은 도메인마다 flyway_history_{도메인}, 기준 데이터는 flyway_history_base 를 쓴다(DomainFlywayMigrator). 이력 표 전체의 이름과 행 수로 지문을 만든다.
# 시드 뒤에 마이그레이션이 더해지면 행 수가 늘어 지문이 달라진다. 이력 표가 하나도 없으면 빈 지문이다
flyway_fp() {
  local t tabs lines=""
  tabs=$(mysql -N -e "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME LIKE 'flyway\\_%' ORDER BY TABLE_NAME") || return 1
  for t in $tabs; do
    lines="$lines$t:$(mysql -N -e "SELECT COUNT(*) FROM \`$t\`") " || return 1
  done
  mysql -N -e "SELECT MD5('$lines')"
}
count_tables() {
  mysql -N -e "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE'
    AND TABLE_NAME NOT IN ('serve_log', 'impression_log', 'swipe_log') AND TABLE_NAME NOT LIKE 'lt\\_%' AND TABLE_NAME NOT LIKE 'flyway\\_%'"
}
snapshot_counts() {
  local t tables fp
  tables=$(count_tables) || return 1
  # 임시 표에 다 채운 뒤 이름을 바꾼다. 중간에 끊기면 lt_seed_counts 가 없어 다음 reset 이 기준 상태로 쓰지 않는다
  mysql -e "DROP TABLE IF EXISTS lt_seed_counts; DROP TABLE IF EXISTS lt_seed_counts_tmp; CREATE TABLE lt_seed_counts_tmp (t VARCHAR(64) NOT NULL PRIMARY KEY, n BIGINT NOT NULL)" || return 1
  for t in $tables; do
    mysql -e "INSERT INTO lt_seed_counts_tmp VALUES ('$t', (SELECT COUNT(*) FROM \`$t\`))" || return 1
  done
  # 시드 뒤에 Flyway 가 마이그레이션을 더했는지 알려고 이력 표의 지문도 남긴다
  fp=$(flyway_fp) || return 1
  mysql -e "INSERT INTO lt_seed_counts_tmp VALUES ('~flyway:$fp', 1); RENAME TABLE lt_seed_counts_tmp TO lt_seed_counts" || return 1
  mysql -N -e "SELECT 'snapshot tables', COUNT(*) FROM lt_seed_counts"
}
truncate_empty() {
  local t n=0 empties
  empties=$(mysql -N -e "SELECT t FROM lt_seed_counts WHERE n = 0") || return 1
  for t in $empties; do
    mysql -e "SET FOREIGN_KEY_CHECKS = 0; TRUNCATE TABLE \`$t\`" || return 1
    n=$((n + 1))
  done
  echo "rewind truncated $n"
}
# 지난 기록을 넣은 시드가 끝까지 만들어져 있고 그 뒤 마이그레이션이 없었으면 꼴과 시드 날을 돌려준다. 아니면 아무것도 돌려주지 않는다
seeded_state() {
  local fp have
  have=$(mysql -N -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('lt_seed', 'lt_seed_counts')") || return 1
  [ "$have" = 2 ] || return 0
  fp=$(flyway_fp) || return 1
  mysql -N -e "SELECT CONCAT(s.shape, '|', s.seed_date) FROM lt_seed s WHERE s.state = 'READY' AND EXISTS (SELECT 1 FROM lt_seed_counts WHERE t = '~flyway:$fp')"
}
verify_counts() {
  local t was now bad=0 tables
  tables=$(count_tables) || return 1
  for t in $tables; do
    was=$(mysql -N -e "SELECT n FROM lt_seed_counts WHERE t = '$t'") || return 1
    # 시드 뒤에 새로 생긴 표는 남긴 값이 없다. 행이 없어야 한다
    now=$(mysql -N -e "SELECT COUNT(*) FROM \`$t\`") || return 1
    [ "$now" = "${was:-0}" ] && continue
    case " ${REWIND_ALLOW:-} " in *" $t "*) echo "rewind allowed $t $was -> $now"; continue ;; esac
    echo "rewind MISMATCH $t $was -> $now" >&2; bad=1
  done
  [ "$bad" = 0 ] || { echo "시험이 쓴 행이 남은 표가 있다. 위 표를 시드의 지우기에 더하거나, 앱이 스스로 쌓는 표면 REWIND_ALLOW 에 준다" >&2; return 1; }
  echo "rewind verified"
}
SH

# 시험이 쓴 행의 첫 날을 cut 에 둔다. 지난 기록을 넣은 시드(lt_seed)가 있으면 시드 날이다. 없으면 모든 행이 시험의 것이라 아주 이른 날을 둔다
CUT_SH='cut=1000-01-01
has_seed=$(mysql -N -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '"'"'lt_seed'"'"'")
if [ "$has_seed" = 1 ]; then
  cut=$(mysql -N -e "SELECT seed_date FROM lt_seed WHERE state = '"'"'READY'"'"'")
  [ -n "$cut" ] || { echo "지난 기록의 적재가 끝나지 않았다. seed 를 처음부터 다시 돌린다" >&2; exit 1; }
fi'

#
# 꼴에는 지난 기록 생성기(gen_history.py)의 해시도 넣는다. 다른 생성기가 만든 기록 위에 이 생성기가 만든 회원과 캠페인을 섞지 않는다.
# rewind 가 두는 것은 그 파일이 만든 행뿐이라 gen_data.py 의 해시는 넣지 않는다. 되돌리는 SQL 을 고쳐도 스냅샷을 그대로 쓴다(#182)
#
seed_shape() {
  local sum
  sum=$(python3 -I -c 'import hashlib, sys; print(hashlib.sha256(open(sys.argv[1], "rb").read()).hexdigest()[:12])' "$ROOT/loadtest/adserving/gen_history.py") || die "생성기의 해시를 읽지 못했다"
  echo "$members:$SEED_STORES:$SEED_AREA_KM:$SEED_HISTORY_DAYS:$SEED_HISTORY_ROWS:$SEED_FILTER_PERCENT:$sum${GEN_NO_DISPATCH:+:nd}"
}

#
# 시드를 넣는 동안 배치 서버를 멈춘다(#132). 시드 시간은 배치를 멈춘 채 재서 같은 조건으로 둔다. 배치의 노출 릴레이가 1초마다 impression_log 를 조회해
# 시드와 DB 를 나눠 쓰는 것도 막는다. 시드가 끝난 뒤 다시 띄워 준비를 기다린다. API 서버는 접속 정보를 읽는 데 쓰므로 둔다.
# 시드가 실패하면 배치는 멈춘 채 남는다. 시드가 READY 가 아니라 다음 reset 이 데이터베이스를 다시 만들고 서버를 모두 다시 띄운다.
#
stop_batches() {
  local id
  step "stop batch"
  if [ -n "$LOCAL" ]; then
    docker stop -t 60 "$LOCAL_PROJECT-batch-1" > /dev/null
    return
  fi
  for id in $(instances batch); do
    remote "$id" 600 "set -euo pipefail
systemctl stop $PROJECT"
  done
}

start_batches() {
  local id
  step "start batch"
  if [ -n "$LOCAL" ]; then
    docker start "$LOCAL_PROJECT-batch-1" > /dev/null
    local_ready batch
    return
  fi
  for id in $(instances batch); do
    remote "$id" 1800 "set -euo pipefail
systemctl restart $PROJECT
PROJECT=$PROJECT
READY_MAX_RESTARTS=$READY_MAX_RESTARTS
$READY_SH
curl -fs localhost:8081/actuator/health/readiness"
  done
}

#
# 시드를 넣은 DB 의 스냅샷 이름이다. 꼴(회원, 가게, 구역, 일수, 행 수, 필터, 생성기 해시)이 같으면 이름이 같다.
# member-env.sh up 의 MEMBER_DB_SNAPSHOT 에 이 이름을 주면 DB 를 그 스냅샷에서 만들어 시드를 처음부터 넣지 않는다(lc-infra #25).
#
seed_snapshot_name() {
  echo "$PROJECT-seed-$(printf '%s' "$(seed_shape)" | python3 -I -c 'import hashlib, sys; print(hashlib.sha256(sys.stdin.buffer.read()).hexdigest()[:12])')${SEED_SNAPSHOT_TAG:+-$SEED_SNAPSHOT_TAG}"
}

#
# 환경을 띄우기 전에 그 스냅샷으로 띄우면 첫 reset 이 무엇을 하는지 낸다(#182). 환경 없이 RDS 의 스냅샷과 그 태그(SeedShape, SeedDate)만 읽는다.
# MEMBER_DB_SNAPSHOT 을 주면 그 스냅샷 하나를, 주지 않으면 이 환경의 시드 스냅샷을 모두 본다. 되돌려 쓸 스냅샷이 없으면 1 로 끝난다.
# 마이그레이션이 같은지는 띄운 뒤에야 알 수 있어 보지 않는다(seed_reusable)
#
seed_plan() {
  local shape today names name arn tags kept_shape kept_date days verdict ok=1
  shape=$(seed_shape)
  today=$(TZ=Asia/Seoul date +%F)
  echo "지금 꼴 $shape, 오늘 $today"
  if [ -n "${MEMBER_DB_SNAPSHOT:-}" ]; then
    names="$MEMBER_DB_SNAPSHOT"
  else
    names=$(aws rds describe-db-snapshots --snapshot-type manual \
      --query "DBSnapshots[?starts_with(DBSnapshotIdentifier, '$PROJECT-seed-')].DBSnapshotIdentifier" --output text) || die "스냅샷 목록을 읽지 못했다"
  fi
  [ -n "$names" ] || { echo "이 환경의 시드 스냅샷이 없다. 띄우면 첫 reset 이 시드를 처음부터 넣는다"; return 1; }
  for name in $names; do
    arn=$(aws rds describe-db-snapshots --db-snapshot-identifier "$name" --query 'DBSnapshots[0].DBSnapshotArn' --output text 2> /dev/null) \
      || { echo "$name: 스냅샷이 없다"; continue; }
    tags=$(aws rds list-tags-for-resource --resource-name "$arn" --query "TagList[?Key=='SeedShape'||Key=='SeedDate'].[Key,Value]" --output text) || die "$name 의 태그를 읽지 못했다"
    kept_shape=$(awk '$1 == "SeedShape" { print $2 }' <<< "$tags")
    kept_date=$(awk '$1 == "SeedDate" { print $2 }' <<< "$tags")
    days=$(python3 -I -c 'import datetime, sys; print((datetime.date.fromisoformat(sys.argv[2]) - datetime.date.fromisoformat(sys.argv[1])).days)' "$kept_date" "$today" 2> /dev/null) || days=""
    if [ "$kept_shape" != "$shape" ]; then
      verdict="꼴이 다르다($kept_shape). 첫 reset 이 멈춘다"
    elif [ "$days" = 0 ]; then
      verdict="시드 날이 오늘이다. 첫 reset 이 되돌린다(rewind)"; ok=0
    elif [ -n "$days" ] && [ "$days" -ge 1 ] && [ "$days" -le $((SEED_HISTORY_DAYS / 2)) ]; then
      verdict="시드 날($kept_date)이 ${days}일 앞이다. 첫 reset 이 창을 밀어 되돌린다(rewind --slide $days)"; ok=0
    else
      verdict="시드 날(${kept_date:-없음})을 지난 기록 일수의 절반($((SEED_HISTORY_DAYS / 2))일) 안으로 밀 수 없다. 첫 reset 이 멈춘다"
    fi
    echo "$name: $verdict"
  done
  return "$ok"
}

#
# 시드가 끝나 운영과 같은 구성으로 돌아온 DB 를 스냅샷으로 남긴다. 직접 만든 스냅샷이라 member-env.sh down 이 지우지 않는다.
# 시드 날을 태그로 남긴다. 복원한 날이 시드 날과 다르면 reset 이 창을 민다(gen_data.py 의 --slide).
#
seed_snapshot() {
  local name kept i=0 status
  step snapshot
  [ "$SEED_HISTORY_DAYS" -gt 0 ] || die "지난 기록이 없는 시드는 스냅샷으로 남기지 않는다"
  name=$(seed_snapshot_name)
  case "$(db_state)" in
    "available True 1 0") ;;
    *) die "DB 가 운영과 같은 구성(Multi-AZ 켬, 백업 보존 1)의 available 이 아니다: $(db_state)" ;;
  esac
  kept=$(db_run "$COUNTS_SH
seeded_state" | awk 'NF' | tail -1) || die "시드 상태를 읽지 못했다"
  [ "${kept%|*}" = "$(seed_shape)" ] || die "DB 의 시드(${kept:-없음})가 지금 꼴과 다르다. reset 으로 시드를 먼저 넣는다"
  if aws rds describe-db-snapshots --db-snapshot-identifier "$name" > /dev/null 2>&1; then
    die "스냅샷 $name 이 이미 있다. 새로 만들려면 aws rds delete-db-snapshot --db-snapshot-identifier $name 으로 지운 뒤 다시 부른다"
  fi
  aws rds create-db-snapshot --db-instance-identifier "$PROJECT-db" --db-snapshot-identifier "$name" \
    --tags "Key=Project,Value=$PROJECT" "Key=SeedDate,Value=${kept##*|}" "Key=SeedShape,Value=${kept%|*}" > /dev/null
  while :; do
    status=$(aws rds describe-db-snapshots --db-snapshot-identifier "$name" --query 'DBSnapshots[0].Status' --output text)
    [ "$status" != available ] || break
    i=$((i + 1))
    [ "$i" -le 180 ] || die "스냅샷 $name 이 90분 안에 available 이 되지 않았다(지금 $status)"
    sleep 30
  done
  echo "스냅샷 $name 을 남겼다(시드 날 ${kept##*|}). 환경을 띄울 때 MEMBER_DB_SNAPSHOT=$name 을 준다"
}

seed() {
  step seed
  local shape
  [[ "$members" =~ ^[0-9]+$ ]] && [ "$members" -ge 1 ] && [ "$members" -le 999999 ] || die "회원 수는 1 이상 999,999 이하의 정수로 준다"
  shape=$(seed_shape)
  # 로컬은 지금 작업 트리의 생성기로 로컬 MySQL 에 넣는다
  if [ -n "$LOCAL" ]; then
    stop_batches
    python3 -B "$ROOT/loadtest/adserving/gen_data.py" --date "$(TZ=Asia/Seoul date +%F)" --members "$members" --stores "$SEED_STORES" --area-km "$SEED_AREA_KM" \
      --history-days "$SEED_HISTORY_DAYS" --history-rows "$SEED_HISTORY_ROWS" --filter-percent "$SEED_FILTER_PERCENT" --shape "$shape" $GEN_NO_DISPATCH | local_mysql
    if [ "$SEED_HISTORY_DAYS" -gt 0 ]; then db_run "$COUNTS_SH
snapshot_counts"; fi
    local_mysql -N -e "select 'member', count(*) from member where member_id >= 30000001;"
    start_batches
    return
  fi
  local after="" long="" rc=0 apps t0
  if [ "$SEED_HISTORY_DAYS" -gt 0 ]; then after="snapshot_counts"; long=1; fi
  stop_batches
  if [ -n "$long" ]; then
    wait_ssm_online
    # 시드가 쓰는 잔고는 넣는 행 수에 비례한다. 표 하나에 100만 행당 2.3%p 로 잡았다(2026-12-17 에 표마다 600만 행을 넣었을 때 11 ~ 14%p).
    # 그 뒤 첫 회차가 run_precheck 를 지나려면 LT_EBS_MIN 이 남아야 한다
    check_db_balance $((LT_EBS_MIN + SEED_HISTORY_DAYS * SEED_HISTORY_ROWS * 23 / 10000000)) "이 시드와 다음 회차"
    t0=$(utc_iso "$(date +%s)")
    #
    # 몇십 분 걸리는 시드 동안 API 서버의 교체를 멈춘다. DB 를 낮추면 백업 보존 기간을 바꿀 때 DB 가 재시작해 헬스체크가 실패할 수 있고,
    # 교체가 켜져 있으면 ASG 가 서버를 바꿔 그 서버에서 돌던 시드 명령이 죽는다(2026-12-17 시드 중에 한 번 있었고 원인은 밝히지 못했다). 대상 그룹이 healthy 가 된 뒤에 다시 켠다
    #
    apps=$(instances app)
    # shellcheck disable=SC2086
    aws autoscaling suspend-processes --auto-scaling-group-name "$PROJECT-app" --scaling-processes $SCALING_PAUSE
    # 낮추지 않는 시드도 앞 시드가 낮춘 채 끝낸 DB(원래 값이 SSM 에 남음)는 먼저 되돌린다. 그 DB 로는 시험을 걸지 않는다
    if [ "$SEED_LOWER_DB" = 1 ]; then db_lower; else db_restore_if_left; fi
  fi
  # remote 는 실패하면 종료하므로 하위 셸에서 불러 실패를 받는다
  ( remote "$(instance app)" "$SEED_TIMEOUT" "set -euo pipefail
$DB_ENV
$COUNTS_SH
rm -rf /tmp/lt && mkdir -p /tmp/lt && cd /tmp/lt
cat > gen.py <<'PY'
$(cat "$ROOT/loadtest/adserving/gen_data.py")
PY
cat > gen_history.py <<'PY'
$(cat "$ROOT/loadtest/adserving/gen_history.py")
PY
docker run --rm -v /tmp/lt:/w python:3.12-slim python /w/gen.py --date \"\$D\" --members $members --stores $SEED_STORES --area-km $SEED_AREA_KM \
  --history-days $SEED_HISTORY_DAYS --history-rows $SEED_HISTORY_ROWS --filter-percent $SEED_FILTER_PERCENT --shape $shape $GEN_NO_DISPATCH > seed.sql
mysql < seed.sql
$after
mysql -N -e \"select 'member', count(*) from member where member_id >= 30000001;
select 'batch', status from batch_execution_log where business_date = '\$D' and job_name = 'DAILY_0000';\"" ) || rc=$?
  #
  # 75 는 시드 명령의 종료를 확인하지 못했다는 뜻이다. 명령이 아직 DB 에 쓰고 있을 수 있어 DB 도 교체도 건드리지 않고 멈춘다
  # 그 밖의 실패는 DB 를 되돌리고 멈춘다. 배치는 멈춘 채 남는다(위 stop_batches 의 설명)
  #
  if [ "$rc" -eq 75 ]; then
    [ -z "$long" ] || echo "ERROR: 시드 명령의 종료를 확인하지 못했다. $([ "$SEED_LOWER_DB" = 1 ] && echo 'DB 를 낮춘 채, ')API 서버 교체를 멈춘 채 둔다. 명령이 끝났는지 확인한 뒤 문서의 중단 복구 절차를 따른다" >&2
    exit 75
  fi
  if [ -n "$long" ]; then
    [ "$SEED_LOWER_DB" != 1 ] || db_restore
    if [ "$rc" -ne 0 ]; then
      resume_replace_when_healthy "$apps"
      exit "$rc"
    fi
    echo "시드 시작 이후 DB 지표(5분 평균, 한국 시각)"
    db_metrics "$t0"
  fi
  [ "$rc" -eq 0 ] || exit "$rc"
  start_batches
  if [ -n "$long" ]; then resume_replace_when_healthy "$apps"; fi
}

#
# 지난 기록을 두고 시험일 이후의 행만 되돌려 다시 넣는다(rewind). reset_state 가 API 서버와 배치 서버를 모두 멈춘 뒤에 부른다.
# 서버가 도는 중에 지우면 배치의 릴레이가 지우기 전의 미발행 노출을 정산에 넘기고 API 서버의 쓰기 버퍼가 멈출 때 큐를 저장해 행이 새로 생긴다.
# 인자는 시드를 넣을 API 서버의 인스턴스 ID 이고 로컬은 비운다. 실패하면 0 이 아닌 값을 돌려주고, reset_state 가 서버를 다시 띄운 뒤 reset_round 가 전체 reset 으로 다시 한다
#
rewind_seed() {
  local id="${1:-}" shape
  step rewind
  shape=$(seed_shape) || return 1
  if [ -n "$LOCAL" ]; then
    db_run "$COUNTS_SH
truncate_empty" || return 1
    python3 -B "$ROOT/loadtest/adserving/gen_data.py" --date "$(TZ=Asia/Seoul date +%F)" --members "$members" --stores "$SEED_STORES" --area-km "$SEED_AREA_KM" \
      --history-days "$SEED_HISTORY_DAYS" --history-rows "$SEED_HISTORY_ROWS" --filter-percent "$SEED_FILTER_PERCENT" --shape "$shape" $GEN_NO_DISPATCH --rewind ${SLIDE_DAYS:+--slide "$SLIDE_DAYS"} | local_mysql || return 1
    db_run "$COUNTS_SH
verify_counts"
    return
  fi
  # DB 접속 정보를 읽은 같은 셸에서 서비스를 멈춘다. 서비스를 멈추면 컨테이너가 지워져 그 뒤에는 접속 정보를 읽지 못한다.
  # REWIND_ALLOW 의 값은 reset_round 가 표 이름에 쓰는 문자만 받도록 걸렀다
  remote "$id" "$SEED_TIMEOUT" "set -euo pipefail
$DB_ENV
systemctl stop $PROJECT
REWIND_ALLOW='${REWIND_ALLOW:-}'
$COUNTS_SH
truncate_empty
rm -rf /tmp/lt && mkdir -p /tmp/lt && cd /tmp/lt
cat > gen.py <<'PY'
$(cat "$ROOT/loadtest/adserving/gen_data.py")
PY
cat > gen_history.py <<'PY'
$(cat "$ROOT/loadtest/adserving/gen_history.py")
PY
docker run --rm -v /tmp/lt:/w python:3.12-slim python /w/gen.py --date \"\$D\" --members $members --stores $SEED_STORES --area-km $SEED_AREA_KM \
  --history-days $SEED_HISTORY_DAYS --history-rows $SEED_HISTORY_ROWS --filter-percent $SEED_FILTER_PERCENT --shape $shape $GEN_NO_DISPATCH --rewind${SLIDE_DAYS:+ --slide $SLIDE_DAYS} > seed.sql
mysql < seed.sql
verify_counts"
}

#
# 시드가 남아 있는데 되돌려 쓰지 못할 때 부른다. 인자는 쓰지 못하는 까닭이다.
# AWS 에서 처음부터 넣는 시드는 약 1시간 걸리고 DB 디스크 잔고를 써서 말없이 넣지 않고 멈춘다(#182). SEED_RESEED=1 을 주면 넣는다.
# 로컬은 몇 분이면 끝나 묻지 않고 넣는다
#
reseed_or_die() {
  if [ -n "$LOCAL" ]; then
    echo "$1. 로컬이라 데이터베이스를 다시 만들어 시드를 처음부터 넣는다" >&2
    return
  fi
  if [ "${SEED_RESEED:-}" = 1 ]; then
    echo "$1. SEED_RESEED=1 이라 데이터베이스를 다시 만들어 시드를 처음부터 넣는다" >&2
    return
  fi
  die "$1. 시드를 처음부터 넣으면 약 1시간 걸리고 DB 디스크 잔고를 쓴다. 넣으려면 SEED_RESEED=1 을 주고 다시 부른다"
}

#
# 회차의 출발점이다. 지난 기록을 넣은 같은 꼴의 시드가 있으면 서버를 모두 멈추고 기록을 두고 시험일 행만 되돌린다(rewind). 시드가 없으면 데이터베이스를 다시 만들어 시드를 처음부터 넣는다.
# 시드가 있는데 꼴이 다르거나 rewind 가 끝나지 않으면 reseed_or_die 가 멈춘다. 버전의 첫 회차는 switch --fresh-db 가 방금 데이터베이스를 새로 만들었으니 시드를 처음부터 넣는다.
# seed_reusable 이 데이터베이스를 두게 했으면 다른 회차처럼 되돌린다
#
reset_round() {
  local kept="" want slide_days
  [[ "$members" =~ ^[0-9]+$ ]] && [ "$members" -ge 1 ] && [ "$members" -le 999999 ] || die "회원 수는 1 이상 999,999 이하의 정수로 준다"
  # 이전 시드가 DB 를 낮춘 채 끝났으면(되돌리기가 실패해 원래 값이 SSM 에 남았으면) 어느 경로로 가든 먼저 원래 구성으로 되돌린다.
  # rewind 경로는 DB 구성을 보지 않아 그대로 두면 낮춘 DB 로 회차를 잰다
  db_restore_if_left
  # 읽기만 하는 확인이다. DB 와 서버를 바꾸기 전에 입력과 시드 상태를 본다
  case "${REWIND_ALLOW:-}" in *[!A-Za-z0-9_\ ]*) die "REWIND_ALLOW 는 표 이름을 공백으로 나눠 준다" ;; esac
  if [ -z "${RESET_KEEP_SERVERS:-}" ] && [ "$SEED_HISTORY_DAYS" -gt 0 ]; then
    # 조회가 실패하면(서버 목록, SSM, DB) 상태를 알 수 없으니 멈춘다. 출력 끝의 빈 줄은 거른다
    kept=$(db_run "$COUNTS_SH
seeded_state" | awk 'NF' | tail -1) || { reseed_or_die "시드 상태를 읽지 못했다"; kept=""; }
  fi
  # 시드 날이 오늘이 아니면 다시 만든다. 영업일이 바뀌면 전날의 배치 기록이 남고 보관 기간이 지난 접속 위치가 빠지며, 지난 기록의 창이 하루 밀린다
  want="$(seed_shape)|$(TZ=Asia/Seoul date +%F)"
  slide_days=""
  if [ -n "$kept" ] && [ "$kept" != "$want" ] && [ "${kept%|*}" = "${want%|*}" ]; then
    # 꼴은 같고 시드 날만 다르다. 스냅샷을 며칠 지나 복원했거나 며칠 뒤에 다시 부른 것이다.
    # 지난 기록의 일수의 절반까지는 창을 밀어 날짜 범위를 오늘에 맞춘다. 그보다 많이 밀려 있으면 낮추고 넣는 전체 시드가 더 빠르다
    slide_days=$(python3 -I -c 'import datetime, sys; print((datetime.date.fromisoformat(sys.argv[2]) - datetime.date.fromisoformat(sys.argv[1])).days)' "${kept##*|}" "${want##*|}") || slide_days=""
    case "$slide_days" in '' | *[!0-9]*) slide_days="" ;; esac
    if [ -n "$slide_days" ] && { [ "$slide_days" -lt 1 ] || [ "$slide_days" -gt $((SEED_HISTORY_DAYS / 2)) ]; }; then slide_days=""; fi
  fi
  if [ -n "$kept" ] && { [ "$kept" = "$want" ] || [ -n "$slide_days" ]; }; then
    if [ -n "$slide_days" ]; then
      echo "시드 날(${kept##*|})이 오늘과 ${slide_days}일 다르다. 서버를 모두 멈춘 뒤 지난 기록의 창을 ${slide_days}일 밀고 시험일 이후의 행을 되돌린다(rewind --slide)"
    else
      echo "reset 은 서버를 모두 멈춘 뒤 지난 기록을 두고 시험일 이후의 행만 되돌린다(rewind)"
    fi
    SLIDE_DAYS="$slide_days"
    reset_state keep-db rewind_seed
    if [ -z "$RESET_HOOK_FAILED" ]; then return; fi
    reseed_or_die "rewind 가 끝나지 않아 서버를 다시 띄웠다. 위 출력의 MISMATCH 가 어긋난 표다"
  elif [ -n "$kept" ]; then
    reseed_or_die "남은 시드($kept)를 지금 값($want)으로 되돌려 쓰지 못한다. 꼴의 끝 12자리는 gen_history.py 의 해시이고, 시드 날은 지난 기록 일수의 절반까지만 밀 수 있다"
  fi
  reset_state
  seed
}

#
# 버전의 측정이 switch 에서 데이터베이스를 다시 만들지 않아도 되는지 본다(#182). 되면 0 으로 끝나고 첫 회차의 reset 이 시드를 되돌린다.
# 스냅샷에서 띄운 환경은 이미 시드가 있어 다시 만들면 시드를 처음부터 넣는다. 지금 커밋과 바꿀 커밋의 마이그레이션이 같아야 둔다.
# 다르면 새 이미지의 Flyway 가 남은 이력을 받지 못할 수 있다. 확인이 하나라도 안 되면 다시 만든다
#
seed_reusable() {
  local target current kept
  # version 은 회원 수를 받지 않고 reset 의 기본값으로 시드한다. 그 값으로 꼴을 맞춘다
  local members="${members:-120000}"
  [ "$SEED_HISTORY_DAYS" -gt 0 ] || return 1
  target=$(full_sha "$1") || return 1
  current=$(aws ssm get-parameter --name "/$PROJECT/current-sha" --query Parameter.Value --output text 2> /dev/null) || return 1
  git -C "$ROOT" cat-file -e "$current^{commit}" 2> /dev/null || git -C "$ROOT" fetch -q origin "$current" 2> /dev/null || return 1
  git -C "$ROOT" cat-file -e "$target^{commit}" 2> /dev/null || git -C "$ROOT" fetch -q origin "$target" 2> /dev/null || return 1
  [ "$(git -C "$ROOT" rev-parse "$current:src/main/resources/db")" = "$(git -C "$ROOT" rev-parse "$target:src/main/resources/db")" ] || return 1
  kept=$(db_run "$COUNTS_SH
seeded_state" | awk 'NF' | tail -1) || return 1
  [ -n "$kept" ] || return 1
  # 마이그레이션은 같은데 남은 시드의 꼴만 다르면 말없이 다시 만들지 않는다(reseed_or_die)
  if [ "${kept%|*}" != "$(seed_shape)" ]; then
    reseed_or_die "남은 시드($kept)의 꼴이 지금($(seed_shape))과 달라 되돌려 쓰지 못한다. 꼴의 끝 12자리는 gen_history.py 의 해시다"
    return 1
  fi
  echo "데이터베이스에 같은 꼴의 시드($kept)가 있고 마이그레이션이 같아 다시 만들지 않는다. 첫 회차의 reset 이 되돌린다"
}

# 버전 폴더는 결과 문서 옆에 시험 이름을 붙여 둔다(부하 시험 문서 8장). 피드 서빙 버전은 이름이 feed-serving- 으로 시작해 그대로 쓴다
version_dir() {
  case "$1" in
    feed-serving-*) echo "$(dirname "$FEED_SERVING_RESULT_DOC")/$1" ;;
    *) echo "$(dirname "$RESULT_DOC")/impression-$1" ;;
  esac
}

#
# version 의 회원 대역이다(#1306, #132). 대역은 부하 시험 문서 5장이 갖는다.
# 시드 회원 120,000명 가운데 앞 12,000명(30000001 ~ 30012000)을 모든 회차와 모든 시나리오가 쓴다. 회차마다 reset 이 Valkey 와 시험일의 행을 비워 처음 상태로 되돌린다.
# RUN_BASES 의 원소 수가 --runs 의 상한이라 같은 번호를 셋 둔다. 노출 시험은 풀을 켠 조건으로만 잰다.
#
version_bands() {
  local scenario="$1" nopool="$2"
  case "$scenario:$nopool" in
    :|feed:|feed:1) RUN_BASES=(30000001 30000001 30000001); DIAG_BASE=30000001 ;;
    *) die "노출 시험은 풀을 끄고 재지 않는다. 풀 끔은 --scenario feed 와 함께 준다" ;;
  esac
}

#
# 배치 서버 안에서 그날 00:00 묶음을 다시 돌리고 끝날 때까지 기다린다(#1441). prepare.js 와 같은 일이다.
# 인자는 앱 주소, 영업일, 기다릴 초다. JWT_SECRET 은 환경 변수로 받는다(인자는 프로세스 목록에 보인다)
#
IFS= read -r -d '' PREPARE_PY <<'PY' || true
import base64, hashlib, hmac, json, os, sys, time, urllib.error, urllib.request
base, day, wait = sys.argv[1], sys.argv[2], int(sys.argv[3])
admin = 30000001
def b64(b):
    return base64.urlsafe_b64encode(b).rstrip(b'=').decode()
now = int(time.time())
head = b64(json.dumps({'alg': 'HS256', 'typ': 'JWT'}).encode())
body = b64(json.dumps({'sub': str(admin), 'role': 'SUPER_ADMIN', 'iat': now, 'exp': now + 3600}).encode())
sig = b64(hmac.new(os.environ['JWT_SECRET'].encode(), f'{head}.{body}'.encode(), hashlib.sha256).digest())
cookie = f'adminAccessToken={head}.{body}.{sig}'
def call(method, path):
    req = urllib.request.Request(base + path, method=method, headers={'Cookie': cookie})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except OSError as e:
        return 0, str(e).encode()
def items(raw):
    try:
        return json.loads(raw).get('data', {}).get('items', []) or []
    except ValueError:
        return []
def fail(reason):
    st, raw = call('GET', f'/v1/admin/batch-executions?from={day}&to={day}&status=FAILED')
    rows = items(raw) if st == 200 else []
    if not rows:
        print(f'prepare-step 실패한 실행 행을 읽지 못했다: {st}')
    for row in rows:
        print(f"prepare-step {row.get('jobName')} {row.get('failureReason')}")
    print(f'prepare-failed {reason}')
    sys.exit(1)
st, raw = call('POST', f'/v1/admin/batch-executions/DAILY_0000/{day}:retry')
if st != 202:
    fail(f'재실행 접수 실패: {st} {raw[:200]!r}')
for waited in range(5, wait + 5, 5):
    time.sleep(5)
    st, raw = call('GET', f'/v1/admin/batch-executions?from={day}&to={day}&jobName=DAILY_0000')
    rows = items(raw) if st == 200 else []
    status = rows[0].get('status') if rows else 'UNKNOWN'
    if status == 'SUCCESS':
        print(f'00:00 묶음이 끝났다({waited}초)')
        sys.exit(0)
    if status == 'FAILED':
        fail(f"00:00 묶음이 실패했다: {rows[0].get('failureReason')}")
fail(f'{wait}초 안에 00:00 묶음이 끝나지 않았다')
PY

case "${LOCAL:+local-}${1:-}" in
  plan|local-plan)
    # 측정 계획의 다음 걸음 하나를 간다. 상태와 멈춤은 공통의 run_plan 이 갖는다(#1307)
    shift
    run_plan "$0" "${1:?계획 파일을 준다(예: loadtest/adserving/plans/1088-remeasure.plan)}" "${@:2}"
    ;;
  capacity|local-capacity)
    # 서버 대수를 묶고 초당 피드를 계단으로 올려 한 대의 한계를 잰다. 순서와 판정은 공통의 run_capacity 가 갖는다(#1417)
    shift
    run_capacity "$0" "${1:?회차 이름을 준다(예: cap1)}" "${@:2}"
    ;;
  version|local-version)
    # 버전 하나를 측정과 진단까지 돈다. 순서와 멈춤은 공통의 run_version 이 갖는다(#1306)
    shift
    run_version "$0" "${1:?버전 이름을 준다(예: v1)}" "${@:2}"
    ;;
  local-snapshot|local-snapshot-name|local-seed-plan)
    die "스냅샷은 AWS 에서만 쓴다" ;;
  local-rows|local-drain|local-clean)
    die "로컬에서는 seed, reset, prepare, run, metrics, profile, switch 만 쓴다" ;;
  local-reset)
    # AWS 의 reset 과 같다. 회차를 이어 돌리면 기록 표가 쌓여 뒤 회차가 부풀어, 로컬도 같은 순서로 재려고 둔다(#1265)
    members="${2:-120000}"
    reset_round
    ;;
  local-switch)
    shift
    switch_options "$@"
    local_switch "$label" "$nopool" "$extra" "$app_extra" "$batch_extra" "$fresh_db"
    ;;
  seed|local-seed)
    members="${2:-120000}"
    seed
    ;;
  switch)
    sha="${2:?이미지 커밋을 준다}"
    shift 2
    switch_options "$@"
    sha=$(full_sha "$sha") || die "lc-backend 에 그 커밋이 없다"
    #
    # current-sha 를 바꾸고 전부 다시 띄우기 전에 이미지가 있는지 본다.
    # 없는 태그면 앱과 배치가 모두 이미지를 못 받아 죽고, 되돌릴 때까지 환경이 멈춘다.
    #
    rc=0
    image_exists "$sha" || rc=$?
    case "$rc" in
      0) ;;
      1) die "ghcr.io/$IMAGE_REPO:$sha 가 없다. develop 을 거친 커밋인지, Actions 의 '이미지 공개' 가 끝났는지 본다" ;;
      *) die "GHCR 에 이미지가 있는지 확인하지 못했다. 네트워크를 보고 다시 부른다" ;;
    esac
    # 다시 띄우고 healthy 를 기다릴 API 서버를 교체를 멈추기 전에 찾아 둔다. 못 찾으면 아무것도 바꾸지 않고 멈춘다
    apps=$(instances app) || die "API 서버를 찾지 못했다. member-env.sh status 로 환경을 확인한다"
    [ -n "$apps" ] || die "떠 있는 API 서버가 없다"
    aws ssm put-parameter --name "/$PROJECT/current-sha" --type String --overwrite --value "$sha" > /dev/null
    # 앱과 배치를 모두 새 이미지로 함께 다시 띄운다. 마이그레이션은 Flyway 가 먼저 뜬 쪽에서 한 번 돈다
    # 다시 뜨는 동안 헬스체크가 실패해 오토스케일링 그룹이 서버를 바꾸지 않게 헬스체크와 교체를 멈춰 둔다(#1427)
    # shellcheck disable=SC2086
    aws autoscaling suspend-processes --auto-scaling-group-name "$PROJECT-app" --scaling-processes $SCALING_PAUSE
    #
    # 트레이싱을 켜거나 풀을 끄면 compose 덮어쓰기 파일을 두고, 둘 다 아니면 그 파일을 지운다.
    # compose 가 같은 디렉터리의 compose.override.yaml 을 함께 읽어 lc-infra 의 설정을 고치지 않는다.
    #
    # 배치 서버는 서비스 이름을 lunchcatch-batch 로 띄운다. Alloy 가 그 이름으로 배치의 작업 트레이스를 따로 고른다(#1199)
    # API 서버에는 --env 와 --app-env 를, 배치 서버에는 --env 와 --batch-env 를 넣는다(#1244). 넣을 것이 없는 쪽은 덮어쓰기를 지운다
    fetch=""
    # 받다 끊긴 jar 가 남아 다음에 그대로 쓰이지 않게 다 받은 뒤에만 제 이름으로 옮긴다
    [ -z "$label" ] || fetch="[ -s /opt/$PROJECT/otel-$OTEL_VERSION.jar ] || { curl -fsSL $OTEL_JAR_URL -o /opt/$PROJECT/otel-$OTEL_VERSION.jar.part && mv /opt/$PROJECT/otel-$OTEL_VERSION.jar.part /opt/$PROJECT/otel-$OTEL_VERSION.jar; }"
    app_tracing="rm -f /opt/$PROJECT/compose.override.yaml"
    batch_tracing="$app_tracing"
    if [ -n "$label$nopool$extra$app_extra" ]; then
      app_tracing="$fetch
cat > /opt/$PROJECT/compose.override.yaml <<'OVERRIDE'
$(app_override "$label" "./otel-$OTEL_VERSION.jar" "$nopool" "$extra$app_extra" lunchcatch-api)
OVERRIDE"
    fi
    if [ -n "$label$nopool$extra$batch_extra" ]; then
      batch_tracing="$fetch
cat > /opt/$PROJECT/compose.override.yaml <<'OVERRIDE'
$(app_override "$label" "./otel-$OTEL_VERSION.jar" "$nopool" "$extra$batch_extra" lunchcatch-batch)
OVERRIDE"
    fi
    pids=""; rc=0
    # 여러 대면 aws 가 탭으로 잇는다. echo 로 공백 하나씩으로 펴서 아래 case 가 id 를 찾게 한다
    batches=" $(echo $(instances batch)) "
    #
    # 교체를 멈춘 뒤에 지운다. 지운 동안 헬스체크가 실패해도 서버가 바뀌지 않는다.
    # 배치 서버를 못 찾았으면 지우지 않는다. 지운 뒤 다시 띄울 서버가 모자라면 표 없이 남는다
    #
    if [ -n "$fresh_db" ]; then
      # shellcheck disable=SC2086
      [ -n "${batches// /}" ] || { aws autoscaling resume-processes --auto-scaling-group-name "$PROJECT-app" --scaling-processes $SCALING_PAUSE; die "떠 있는 배치 서버가 없다"; }
      # 지우다 실패해도 remote 의 die 가 스크립트를 끝내 교체를 멈춘 채 남기지 않게 서브셸에서 지운다
      # shellcheck disable=SC2086
      ( recreate_database ) || { aws autoscaling resume-processes --auto-scaling-group-name "$PROJECT-app" --scaling-processes $SCALING_PAUSE; die "데이터베이스를 다시 만들지 못했다. 교체는 다시 켰다"; }
    fi
    step restart
    for id in $apps $batches; do
      tracing="$app_tracing"
      case "$batches" in *" $id "*) tracing="$batch_tracing" ;; esac
      echo "restart $id"
      # 다시 뜰 때마다 5분을 새로 기다려, 다시 뜨기 READY_MAX_RESTARTS 번까지의 시간을 준다(#1367)
      remote "$id" 1800 "set -euo pipefail
$tracing
/usr/local/bin/$PROJECT-refresh-env
systemctl restart $PROJECT
PROJECT=$PROJECT
READY_MAX_RESTARTS=$READY_MAX_RESTARTS
$READY_SH
docker inspect $PROJECT --format '{{.Config.Image}}'
docker inspect $PROJECT --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -E '^(JDK_JAVA_OPTIONS|OTEL_SERVICE_NAME)=' || echo 'tracing off'
docker inspect $PROJECT --format '{{range .Config.Env}}{{println .}}{{end}}' | grep '^SPRING_DATA_REDIS_LETTUCE_POOL_ENABLED=' || echo 'pool on'
curl -fs localhost:8081/actuator/health/readiness" &
      pids="$pids $!"
    done
    for pid in $pids; do
      wait "$pid" || rc=1
    done
    # 서버 하나라도 새 이미지나 추적 설정으로 뜨지 못했으면 교체를 다시 켠 뒤 실패로 끝난다
    if [ "$rc" -ne 0 ]; then
      # shellcheck disable=SC2086
      aws autoscaling resume-processes --auto-scaling-group-name "$PROJECT-app" --scaling-processes $SCALING_PAUSE
      die "다시 띄우지 못한 서버가 있다. 위 출력에서 그 서버를 확인한다"
    fi
    # 모두 떴으면 대상 그룹에서 healthy 가 된 뒤에 교체를 켠다(#1409)
    resume_replace_when_healthy "$apps"
    ;;
  snapshot-name)
    members="${2:-120000}"
    seed_snapshot_name
    ;;
  seed-plan)
    members="${2:-120000}"
    seed_plan
    ;;
  snapshot)
    members="${2:-120000}"
    seed_snapshot
    ;;
  reset)
    # 버전 사이에 앞 버전이 쌓은 것을 지운다(부하 시험 문서 5장). 데이터베이스와 캐시를 비운 뒤 시드를 넣는다
    members="${2:-120000}"
    reset_round
    ;;
  prepare|local-prepare)
    if [ -n "${LOCAL:-}" ]; then
      out=$(loadgen 1200 "k6 run -q -e BASE_URL=\"\$BASE_URL\" -e JWT_SECRET=\"\$JWT\" -e BUSINESS_DATE=\$(TZ=Asia/Seoul date +%F) -e WAIT_SECONDS=900 \
  loadtest/adserving/prepare.js 2>&1 | grep -E 'level=' || true") || true
    else
      #
      # 부하 시험 환경은 배치 서버 안에서 그 서버에 재실행을 부른다(#1441). ALB 로 부르면 요청을 받은 API 서버가 묶음을 직접
      # 돌리는 옛 버전(v1 ~ v3c)이 있어, 요청용 시간 제한(--app-env 의 쿼리 5초)에 묶음이 걸린다. 2026-12-01 v3c 에서
      # 후보 예약액 UPDATE 500건 묶음이 5초 만에 취소돼 세 번 모두 실패했다. 운영의 00:00 묶음은 배치 서버가 배치용 제한으로 돈다.
      # 부하 생성기에서 배치 서버로는 보안 그룹이 닫혀 있어 배치 서버에서 localhost 로 부른다. 배치 서버에 k6 가 없어 prepare.js 와
      # 같은 일을 python 으로 한다(PREPARE_PY). 출력의 표시(prepare-step, prepare-failed, 끝났다)는 prepare.js 와 같다
      #
      batch=$(instances batch | awk '{print $1}') || die "배치 서버를 찾지 못했다"
      [ -n "$batch" ] || die "떠 있는 배치 서버가 없다"
      #
      # 저장 구조를 고친 뒤(#180) 피드 서빙 v1 의 00:00 묶음이 1,060초 걸려 900초 대기를 넘었다(#182).
      # 기다림을 1,800초로 두고 원격 명령의 제한을 그보다 길게 둔다
      #
      out=$(remote "$batch" 2100 "cat > /tmp/lt-prepare.py <<'PY'
$PREPARE_PY
PY
JWT=\$(docker inspect $PROJECT --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^JWT_SECRET=//p')
JWT_SECRET=\"\$JWT\" python3 /tmp/lt-prepare.py http://localhost:8080 \$(TZ=Asia/Seoul date +%F) 1800") || true
    fi
    printf '%s\n' "$out"
    # k6 는 fail() 로도 0 으로 끝나 출력의 표시로 가른다(#1435). 실패한 채 측정하면 후보가 덜 적재된 회차가 valid 로 적힌다
    if grep -q 'prepare-failed' <<< "$out" || ! grep -q '00:00 묶음이 끝났다' <<< "$out"; then
      die "prepare 가 실패했다. 위의 prepare-step 줄이 실패한 단계와 원인이다"
    fi
    ;;
  run|local-run)
    name="${2:?회차 이름을 준다}"; base="${3:?회원 시작 번호를 준다}"; rate=100; hold=5m
    prof=""; scenario=feed_impression; warmup=""
    shift 3
    # 초당 피드와 유지 시간은 생략할 수 있어 -- 로 시작하는 선택지가 나오기 전까지만 위치 인자로 읽는다
    [ $# -eq 0 ] || [ "${1#--}" != "$1" ] || { rate="$1"; shift; }
    [ $# -eq 0 ] || [ "${1#--}" != "$1" ] || { hold="$1"; shift; }
    while [ $# -gt 0 ]; do
      case "$1" in
        --profile) prof="${2:?--profile 뒤에 cpu, wall, both 가운데 하나를 준다}"; shift 2 ;;
        --scenario) scenario="${2:?--scenario 뒤에 feed 를 준다}"; shift 2 ;;
        --warmup) warmup=$(k6_seconds "${2:?--warmup 뒤에 데우기 길이를 준다. 예: 6m}"); shift 2 ;;
        *) die "모르는 선택지다: $1" ;;
      esac
    done
    # --warmup 을 준 회차는 도메인의 데우기 길이 없이도 돈다. 처음 길이를 정하는 회차가 그렇다
    [ -n "$warmup" ] || warmup=$(warmup_seconds) || exit 1
    case "$scenario" in
      feed) [ -n "$RESULT_DOC_GIVEN" ] || RESULT_DOC="$FEED_SERVING_RESULT_DOC" ;;
      feed_impression) ;;
      *) die "시나리오는 feed 나 feed_impression 이다" ;;
    esac
    # 유지 시간은 k6 의 DURATION 그대로 넘기고, 유지 구간의 경계를 출력하려고 밀리초로도 바꾼다(#1092)
    hold_ms=$(( $(k6_seconds "$hold") * 1000 ))
    step precheck "$name"
    # 실행 상한, 회원 범위, DB 의 EBS 대역폭 잔고가 맞을 때만 띄운다(#1413)
    run_precheck $(( warmup + RAMP_SECONDS + hold_ms / 1000 )) "$base" "$RUN_MEMBERS"
    #
    # 프로파일링은 램프업과 유지 구간 내내 붙인다. 표본을 뜨는 비용이 들어 그 회차는 결과에 적지 않는다.
    # 프로파일링 회차라는 것이 이름에 남게 -profile 로 끝나는 이름을 받는다.
    #
    if [ -n "$prof" ]; then
      case "$name" in *-profile) ;; *) die "프로파일링 회차는 이름을 -profile 로 끝낸다. 예: v3c-run1-profile" ;; esac
      # 보낸 묶음의 원래 구간을 회차 폴더에 모은다(#1343). 캡처의 프로파일 보관이 읽는다
      PROFILE_BATCHES=""
      if [ -n "${SNAPSHOT_OUT:-}" ]; then
        mkdir -p "$SNAPSHOT_OUT/$name"
        PROFILE_BATCHES="$SNAPSHOT_OUT/$name/profile-batches.txt"
        : > "$PROFILE_BATCHES"
      fi
      export PROFILE_BATCHES
      pyroscope_up
      profile "$name" $(( warmup + RAMP_SECONDS + hold_ms / 1000 + 10 )) "$prof" &
      prof_pid=$!
    fi
    require_snapshot "$name"
    step load "$name"
    # 경고 로그를 셀 구간이다. k6 가 중간에 멈추거나 원격 명령이 실패해도 그때까지를 센다
    start=$(now_ms); rc=0; out=$(mktemp)
    ( loadgen "$LOADGEN_TIMEOUT" "ulimit -n 250000 2> /dev/null || true
# 옛 커밋에는 피드만 보내는 시나리오가 없다. 없으면 피드를 보내지 않고 성공처럼 끝나므로 여기서 멈춘다
[ -f loadtest/adserving/$scenario.js ] || { echo \"scenario-missing loadtest/adserving/$scenario.js 가 이 ref 에 없다. LOADTEST_REF 로 #1127 뒤의 ref 를 준다\"; exit 2; }
# 옛 ref 의 k6 는 AREA_KM 을 읽지 않고 한 변 1km 에서 요청한다. 시드는 넓게 흩었으므로 성공한 것처럼 끝나 조건이 어긋난다
$( [ "$SEED_AREA_KM" = 0 ] || echo "grep -q AREA_KM loadtest/adserving/feed_common.js || { echo 'scenario-missing loadtest/adserving/feed_common.js 가 AREA_KM 을 읽지 않는다. LOADTEST_REF 로 #37 뒤의 ref 를 준다'; exit 2; }" )
start=\$(ms)
# 원격의 OUT 은 회차 사이에 남는다. 같은 이름으로 다시 돌다 k6 가 요약을 쓰기 전에 멈추면 앞 회차의 요약을 읽게 되어 먼저 지운다(#1329)
rm -f \$OUT/summary-$name.json
k6 run -q -o experimental-prometheus-rw --tag testid=adserving-$name \\
  -e BASE_URL=\"\$BASE_URL\" -e JWT_SECRET=\"\$JWT\" -e FEED_RATE=$rate -e WARMUP_SECONDS=$warmup -e RAMP_UP_SECONDS=$RAMP_SECONDS -e DURATION=$hold \\
  -e MEMBERS=$RUN_MEMBERS -e MEMBER_BASE=$base -e AREA_KM=$( [ "$SEED_AREA_KM" = 0 ] && echo 1 || echo "$SEED_AREA_KM") -e PRE_VUS=200 -e MAX_VUS=2000 \\
  --summary-export \$OUT/summary-$name.json loadtest/adserving/$scenario.js > \$OUT/k6-$name.log 2>&1 || true
echo \"window \$start \$(ms)\"
$(hold_line_cmd "\$OUT/k6-$name.log" "$warmup" "$hold_ms")
# 유지 구간의 실패를 결과 문서에 적으려고 k6 요약을 한 줄로 남긴다(#1329). 화면에는 내지 않는다
echo \"k6-summary \$(tr -d '\\n' < \$OUT/summary-$name.json 2> /dev/null || true)\"
grep -E '✓|✗|↳|impression_results|http_reqs|http_req_duration|http_req_failed|iterations|vus_max' \$OUT/k6-$name.log | head -40 || true
# 원격 쓰기 같은 k6 의 오류가 묻히지 않게 따로 보인다. 요약을 밀어내지 않게 마지막 몇 줄만 본다(lc-infra#60)
echo \"errors\"
grep 'level=error' \$OUT/k6-$name.log | tail -5 || true" ) > "$out" || rc=$?
    grep -v '^k6-summary ' "$out" || true
    # k6 요약을 회차 폴더에 남긴다. capacity 가 API 별 p99 와 실패율을 읽는다(#1417)
    [ -z "${SNAPSHOT_OUT:-}" ] || { mkdir -p "$SNAPSHOT_OUT/$name"; sed -n 's/^k6-summary //p' "$out" | head -1 > "$SNAPSHOT_OUT/$name/k6-summary.json"; }
    #
    # 시나리오가 없어 k6 를 띄우지 않은 회차는 적을 것이 없다. 원격은 remote 가 실패를 종료 코드 1 로 바꿔
    # 종료 코드로 가를 수 없어 출력의 표시로 가른다.
    #
    if grep -q '^scenario-missing ' "$out"; then
      rc=2
    else
      record_warnings "$name" "$start" "$(now_ms)"
      record_scaling "$name" "$start" "$(now_ms)"
    fi
    # 프로파일링은 회차가 끝난 뒤 JFR 을 변환해 보낸다(#1345). 그것이 끝나야 캡처의 Call Tree 와 프로파일 보관이 모든 묶음을 본다.
    # 실패하면 캡처는 그대로 남기되 5 로 끝난다. 묶음이 빠진 진단을 끝난 것으로 적지 않아 plan --diag 로 다시 돌게 한다
    prc=0
    [ -z "${prof_pid:-}" ] || wait "$prof_pid" || prc=$?
    wait
    # 회차의 지표, 캡처, 무효 판정을 잇는다. 무효면 3, 캡처가 실패하면 4 로 끝나 다음 회차로 넘어가지 않는다(#1305)
    if [ "$rc" -ne 2 ]; then
      # 프로파일링이 실패했으면 캡처만 남기고 결과 문서와 커밋은 건너뛰게 알린다
      arc=0; PROFILE_FAILED="$([ "$prc" -eq 0 ] || echo 1)" after_run "$name" "$out" || arc=$?
      [ "$rc" -ne 0 ] || rc=$arc
    fi
    # 캡처(Call Tree, 프로파일 보관)가 Pyroscope 를 읽은 뒤에 내린다
    [ -z "$prof" ] || pyroscope_down
    if [ "$prc" -ne 0 ] && [ "$rc" -eq 0 ]; then
      echo "PROFILE-FAILED $name: 프로파일링이 $prc 로 끝났다. 빠진 묶음이 있을 수 있어 진단을 끝난 것으로 적지 않는다" >&2
      rc=5
    fi
    exit "$rc"
    ;;
  metrics|local-metrics)
    metrics "${2:-}" "${3:-}"
    ;;
  profile|local-profile)
    # 회차 없이 붙일 때도 받을 곳이 있어야 한다. 끝난 뒤 그라파나에서 보게 내리지 않는다. 다 보면 진단 회차가 내리거나 down 이 지운다
    pyroscope_up
    profile "${2:-}" "${3:-60}" "${4:-wall}"
    ;;
  clean)
    #
    # drain 회차 사이에 앞 회차가 남긴 노출, 판정, 원장 DEDUCT 를 비운다(#1283). 비우지 않고 이어 재면 커지는 원장에 DEDUCT 를 쓰는 비용이 회차마다 늘어 조건의 효과를 가를 수 없다.
    # 대량 DELETE 는 쌓인 환경에서 15분 가까이 걸려(#1235) 노출과 판정은 TRUNCATE 한다. 노출 표에 지난 기록을 넣은 시드는 시험일 이후의 노출만 DELETE 한다. 시험이 넣은 노출은 drain 의 건수(기본 5만)뿐이라 오래 걸리지 않는다.
    # 원장은 그날 예약이 있어야 차감이 돌아 DEDUCT 가 아닌 행만 옮겨 두고 TRUNCATE 한 뒤 되돌린다. 표를 맞바꾸면 FK 가 따라오지 않아 그 표를 그대로 비운다.
    # 생성 컬럼에는 값을 넣을 수 없어 그 컬럼을 뺀 목록으로 옮긴다. 옮겨 둔 표는 다 되돌린 뒤에만 지워, 중간에 끊겨도 남는다.
    # 다 비우고 나면 dirty 페이지와 undo 가 가라앉을 때까지 기다린다. 비운 일의 뒷정리가 다음 회차와 겹치지 않게 한다.
    #
    remote "$(instance app)" 1200 "set -euo pipefail
$DB_ENV
$CUT_SH
[ \"\$(mysql -N -e \"SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'point_ledger_keep'\")\" -eq 0 ] \\
  || { echo '앞의 clean 이 남긴 point_ledger_keep 이 있다. 원장에 되돌렸는지 보고 지운 뒤 다시 부른다' >&2; exit 1; }
keep=\$(mysql -N -e \"SELECT COUNT(*) FROM point_ledger WHERE entry_type <> 'DEDUCT'\")
if [ \"\$cut\" = 1000-01-01 ]; then mysql -e 'TRUNCATE TABLE impression_log'; else mysql -e \"DELETE FROM impression_log WHERE business_date >= '\$cut'\"; fi
mysql -e \"TRUNCATE TABLE deduction_result;
SET SESSION group_concat_max_len = 65535;
SET @cols = (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY ORDINAL_POSITION) FROM information_schema.COLUMNS
             WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'point_ledger' AND GENERATION_EXPRESSION = '');
SET @s = CONCAT('CREATE TABLE point_ledger_keep AS SELECT ', @cols, ' FROM point_ledger WHERE entry_type <> ''DEDUCT''');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
TRUNCATE TABLE point_ledger;
SET @s = CONCAT('INSERT INTO point_ledger (', @cols, ') SELECT ', @cols, ' FROM point_ledger_keep');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;\"
left=\$(mysql -N -e \"SELECT (SELECT COUNT(*) FROM impression_log WHERE business_date >= '\$cut'), (SELECT COUNT(*) FROM deduction_result),
  (SELECT COUNT(*) FROM point_ledger WHERE entry_type = 'DEDUCT'), (SELECT COUNT(*) FROM point_ledger)\")
echo \"impression deduction ledger_deduct ledger: \$left\"
[ \"\$(echo \$left | awk '{print \$1 + \$2 + \$3}')\" -eq 0 ] && [ \"\$(echo \$left | awk '{print \$4}')\" -eq \"\$keep\" ] \\
  || { echo \"비우지 못했다. 원장에 되돌릴 행 \$keep 건은 point_ledger_keep 에 남아 있다\" >&2; exit 1; }
mysql -e 'DROP TABLE point_ledger_keep'
for i in \$(seq 1 90); do
  # 부하 시험 RDS 는 performance_schema 가 꺼져 있어 dirty 페이지는 SHOW 로 읽는다
  state=\"\$(mysql -N -e \"SHOW GLOBAL STATUS LIKE 'Innodb_buffer_pool_pages_dirty'\" | awk '{print \$2}') \$(mysql -N -e \"SELECT COUNT FROM information_schema.INNODB_METRICS WHERE NAME = 'trx_rseg_history_len'\")\"
  echo \"dirty history: \$state\"
  [ \"\$(echo \$state | awk '{print (\$1 < 200 && \$2 < 1000)}')\" -eq 1 ] && exit 0
  sleep 10
done
echo '15분 안에 가라앉지 않았다' >&2; exit 1"
    ;;
  drain)
    #
    # 노출 API 부하 없이 릴레이(ImpressionDispatchJob)가 대기 노출을 비우는 속도를 잰다(#1198).
    # API 서버에서 그날 유효 노출 N건을 한 트랜잭션으로 넣고, 넣은 뒤부터 남은 노출이 0 이 될 때까지를 한 구간으로 본다.
    # 노출은 시드의 캠페인 앞 1,000개와 회원 5,000명에 고르게 나눈다. 캠페인 하루 예산이 커서 회차마다 같은 비율로 과금된다.
    # 시험일의 노출이 한 건이라도 남아 있으면 넣지 않고 멈춘다. 지난 기록의 노출은 시드가 넣은 것이라 세지 않는다. 앞 회차가 남긴 판정과 원장 DEDUCT 위에서 재면 회차마다 느려져, 회차 사이에 clean 으로 비운다(#1283).
    # 도는 동안에는 넘기지 않은 노출을 idx_imp_dispatch 만으로 센다. 포기한 노출을 거르려고 행 본문을 읽으면 그 읽기가 차감과 버퍼 풀을 나눠 써 잴 대상을 늦춘다.
    # 그 수가 줄지 않을 때만 포기한 노출을 뺀 수를 다시 센다. 남은 것이 모두 포기한 노출이면 끝난 것이다.
    #
    name="${2:?회차 이름을 준다}"; count="${3:-50000}"
    case "$count" in ''|*[!0-9]*) die "건수는 양의 정수로 준다" ;; esac
    [ "$count" -gt 0 ] || die "건수는 양의 정수로 준다"
    out=$(remote "$(instance app)" 3900 "set -euo pipefail
$DB_ENV
$CUT_SH
PENDING=\"SELECT COUNT(*) FROM impression_log WHERE dispatched_at IS NULL AND dispatch_abandoned_at IS NULL AND created_at >= TIMESTAMP(DATE_SUB('\$D', INTERVAL 1 DAY))\"
UNSENT=\"SELECT COUNT(*) FROM impression_log WHERE dispatched_at IS NULL AND created_at >= TIMESTAMP(DATE_SUB('\$D', INTERVAL 1 DAY))\"
[ \"\$(mysql -N -e \"SELECT EXISTS (SELECT 1 FROM impression_log WHERE business_date >= '\$cut')\")\" -eq 0 ] || { echo '앞 회차의 노출이 남아 있다. run.sh clean 으로 비운 뒤 다시 부른다' >&2; exit 1; }
mysql -e \"SET SESSION time_zone = '+09:00';
SET SESSION cte_max_recursion_depth = $count;
INSERT INTO impression_log (serve_id, member_id, business_date, campaign_id, store_id, slot_type, slot_position, displayed_at,
                            lat_rounded, lng_rounded, validity, invalid_reason, sold_out, viewed_ms, created_at, updated_at)
WITH RECURSIVE n (i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i + 1 < $count)
SELECT UUID_TO_BIN(UUID(), 1), 30000001 + MOD(i, 5000), '\$D', 30000001 + MOD(i, 1000), 30000001 + MOD(i, 1000),
       'ALLOCATION', 1, NOW(6), 37.556, 126.922, 'VALID', NULL, FALSE, NULL, NOW(6), NOW(6)
FROM n;\"
echo \"start \$(date +%s%3N)\"
prev=-1
for i in \$(seq 1 720); do
  left=\$(mysql -N -e \"\$UNSENT\")
  [ \"\$left\" -eq 0 ] && { echo \"end \$(date +%s%3N)\"; exit 0; }
  if [ \"\$left\" -eq \"\$prev\" ]; then
    [ \"\$(mysql -N -e \"\$PENDING\")\" -eq 0 ] && { echo \"end \$(date +%s%3N)\"; exit 0; }
  fi
  prev=\$left
  sleep 5
done
echo \"1시간 안에 비우지 못했다. 남은 노출 \$left 건\" >&2; exit 1")
    printf '%s\n' "$out"
    start=$(printf '%s\n' "$out" | awk '$1 == "start" {print $2}')
    end=$(printf '%s\n' "$out" | awk '$1 == "end" {print $2}')
    [ -n "$start" ] && [ -n "$end" ] || die "구간을 읽지 못했다"
    echo "drain $name $count 건, $(( (end - start) / 1000 ))초, 초당 $(( count * 1000 / (end - start) ))건"
    metrics "$start" "$end"
    ;;
  rows)
    remote "$(instance app)" 300 "set -euo pipefail
$DB_ENV
$CUT_SH
mysql -N -e \"select 'serve_log', count(*) from serve_log where member_id >= 30000001 and business_date >= '\$cut';
select 'impression', validity, count(*) from impression_log where member_id >= 30000001 and business_date >= '\$cut' group by validity;
select 'deduction', billing_status, count(*) from deduction_result where campaign_id >= 30000001 group by billing_status;
select 'ledger', entry_type, count(*) from point_ledger where owner_id >= 30000001 group by entry_type;\""
    ;;
  *)
    sed -n '3,29p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
