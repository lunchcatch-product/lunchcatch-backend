#!/usr/bin/env bash
#
# lc-infra 의 member-env.sh 로 띄운 부하 시험 환경에서 쿠폰 발급 시험을 돌린다.
# 조건은 docs/design/coupon/loadtest/쿠폰_부하_시험.md 가 갖는다. 공통 순서는 loadtest/README.md 가 갖는다.
#
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh reset                  데이터베이스를 다시 만들고 시험 데이터를 넣는다
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh prepare                그날 쿠폰 회차와 재고, 발급 큐, 오픈을 만든다
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh run <이름> <회원 시작 번호> [초당 데우기] [유지 시간] [--profile cpu|wall|both]
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh metrics <시작 ms> <끝 ms>  그 구간의 서버 지표
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh rows                   발급 결과의 행 수
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh switch <sha> [...]       앱과 배치를 그 커밋 이미지로 다시 띄운다. 선택지는 광고 서빙의 switch 와 같다
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh dashboard              lc-infra 작업 트리의 쿠폰 대시보드를 모니터링 서버의 그라파나에 넣는다
#   AWS_PROFILE=<프로필> loadtest/coupon/run.sh version <버전> --sha <sha> --rate 90 --hold 30s --env COUPON_ISSUE_START_TIME=00:10 --env COUPON_ISSUE_END_TIME=23:50 [--from measure|diag] [--runs 측정 회차 수]
#                      버전 하나를 API 서버 대수 고정, switch, 측정 1회(--runs 로 3회까지 늘린다)까지 돌고 멈춘다. 회차마다 reset, prepare 를 먼저 부른다
#
# version 에는 --rate 와 --hold 를 꼭 준다. 주지 않으면 공통의 기본값(100, 5m)이 넘어와 유지 구간이 몰림(약 30초)보다 길어져 무효가 된다.
# 발급 시간은 기본이 11:00 ~ 14:00 이다. 하루 중 언제든 재도록 --env 로 넓힌다. 큐 준비가 오픈 5분 전이라 시작을 00:10 보다 당기지 않는다.
# 시나리오와 시드 생성기는 이 작업 트리의 파일을 원격 명령에 실어 보낸다. 저장소에 올리지 않은 채로 잰다.
set -euo pipefail

LOCAL=""
[ "${1:-}" = --local ] && { LOCAL=1; shift; }
[ -z "$LOCAL" ] || { echo "ERROR: 쿠폰 시험은 부하 시험 환경에서만 돈다" >&2; exit 1; }
DOMAIN_SNAPSHOT=coupon
CALLTREE_ENTRIES='POST /v1/coupons=CouponController.issueCoupon
coupon.issue=CouponIssueBatcher.runWorker'
# 기준 초과 표의 API 대표 값은 k6 가 본 성공한 요청의 p99 다(#1463). k6 의 api 꼬리표를 그 API 이름으로 잇는다
K6_API_ROUTES='coupon=POST /v1/coupons'
# 데우기 300초와 몰림 앞의 빈 10초다. issue.js 의 WARM_SECONDS + GAP_SECONDS 와 같다
RAMP_SECONDS=310
PREPARE_STEP=1
RESULT_DOC="${RESULT_DOC:-docs/design/coupon/loadtest/쿠폰_부하_시험_결과.md}"
DOMAIN_METRICS='
issue_success_inc sum(increase(coupon_issue_results_total{result="SUCCESS"}[$W]))
issue_sold_out_inc sum(increase(coupon_issue_results_total{result="COUPON-006"}[$W]))
issue_system_error_inc sum(increase(coupon_issue_results_total{result="SYSTEM_ERROR"}[$W]))
issue_rejected_inc sum(increase(coupon_issue_results_total{result="COUPON-008"}[$W]))
issue_queue_max max_over_time(sum(async_worker_queue_size{worker="coupon.issue"})[$W:5s])
recovery_queue_max max_over_time(sum(async_worker_queue_size{worker="coupon.issue-recovery"})[$W:5s])
'
DOMAIN_METRIC_NOTES='
issue_success_inc 발급 서비스가 확정한 발급 수
issue_sold_out_inc 재고 소진으로 거절한 수(COUPON-006)
issue_system_error_inc 시스템 오류로 끝난 발급 수
issue_rejected_inc 접수 상한이나 처리 기한으로 거절한 수(COUPON-008)
issue_queue_max 발급 묶음 대기열 길이의 최대(API 서버 합)
recovery_queue_max 발급 큐 복구 대기열 길이의 최대(API 서버 합)
'
. "$(dirname "$0")/../lib/common.sh"

HERE="$ROOT/loadtest/coupon"
# 이 작업 트리의 파일을 원격에 그대로 풀어 놓는 명령이다. 부하 생성기는 $REF 의 저장소 위에, API 서버는 /tmp/lt 에 푼다
ship() {
  local f
  for f in "$@"; do
    printf 'mkdir -p %q && echo %s | base64 -d > %q\n' "$(dirname "$f")" "$(base64 < "$ROOT/$f" | tr -d '\n')" "$f"
  done
}

#
# 유지 구간의 4xx 비율로 시험 설정의 오류를 가리는 공통 판정을 쿠폰에 맞게 바꾼다.
# 몰림에서는 5,000건 가운데 3,000건이 기대한 소진(409)이라 409 를 빼고 센다. 409 의 업무 코드가 맞는지는 k6 의 coupon_unexpected 가 가린다.
#
client_errors() {
  local out
  out=$(printf '%s\n' 'k6_4xx sum by (status) (max_over_time(k6_http_reqs_total{phase="hold",status=~"4..",status!="409"}[$W]))' \
      'k6_all sum(max_over_time(k6_http_reqs_total{phase="hold"}[$W]))' | prom_metrics "$1" "$2" | python3 -c 'import sys, ast
rows = dict(l.split(" ", 1) for l in sys.stdin.read().splitlines() if " " in l)
total = ast.literal_eval(rows.get("k6_all", "[]"))
errors = ast.literal_eval(rows.get("k6_4xx", "[]"))
if not total or not total[0][1]:
    print("NA")
else:
    n = sum(v for _, v in errors)
    pct = 100 * n / total[0][1]
    codes = ",".join("%s:%d" % (m.get("status"), v) for m, v in errors if v) or "-"
    print("%.2f %d %d %s %d" % (pct, n, total[0][1], codes, pct > float(sys.argv[1])))' "$CLIENT_ERROR_MAX_PCT") || out=NA
  if [ "$out" = NA ]; then
    echo "WARN: 유지 구간의 k6 요청 수를 읽지 못해 4xx 의 무효 조건을 판정하지 않았다" >&2
    return 0
  fi
  read -r pct n total codes over <<< "$out"
  [ "$over" != 1 ] \
    || printf '\n유지 구간의 409 가 아닌 4xx 응답이 %s%% 를 넘었다: %s%% (%s / %s, %s). 회원 대역과 시드를 본다' "$CLIENT_ERROR_MAX_PCT" "$pct" "$n" "$total" "$codes"
}

seed() {
  remote "$(instance app)" 900 "set -euo pipefail
$DB_ENV
rm -rf /tmp/lt && mkdir -p /tmp/lt && cd /tmp/lt
$(ship loadtest/coupon/gen_data.py)
docker run --rm -v /tmp/lt:/w python:3.12-slim python /w/loadtest/coupon/gen_data.py --date \"\$D\" > seed.sql
mysql < seed.sql
mysql -N -e \"select 'member', count(*) from member where member_id >= 30000001;
select 'wishlist', count(*) from wishlist where member_id >= 30000001;
select 'batch', job_name, status from batch_execution_log where business_date = '\$D' and job_name like 'COUPON_%';\""
}

# 측정과 진단은 회차마다 reset 으로 데이터베이스째 다시 만들어 같은 회원 대역을 다시 쓴다
version_bands() {
  [ -z "$1$2" ] || die "쿠폰 시험은 --scenario 와 --no-pool 을 받지 않는다"
  RUN_BASES=(30000001 30000001 30000001); DIAG_BASE=30000001
}

version_dir() { echo "docs/design/coupon/loadtest/$1"; }

case "${1:-}" in
  version)
    shift
    run_version "$0" "${1:?버전 이름을 준다(예: v3)}" "${@:2}"
    ;;
  switch)
    # 앱과 배치를 다시 띄우는 일은 도메인과 상관없어 광고 서빙의 switch 를 그대로 쓴다
    shift
    exec "$ROOT/loadtest/adserving/run.sh" switch "$@"
    ;;
  reset)
    # reset_state 는 데이터베이스를 지운 뒤에 교체를 멈춰, 그 사이 헬스체크가 실패하면 서버가 바뀐다. 지우기 전에 먼저 멈춘다. 다시 켜는 것은 reset_state 가 한다
    aws autoscaling suspend-processes --auto-scaling-group-name "$PROJECT-app" --scaling-processes ReplaceUnhealthy
    reset_state
    seed
    ;;
  prepare)
    loadgen 900 "$(ship loadtest/coupon/prepare.js)
k6 run -q -e BASE_URL=\"\$BASE_URL\" -e JWT_SECRET=\"\$JWT\" -e BUSINESS_DATE=\$(TZ=Asia/Seoul date +%F) \
  loadtest/coupon/prepare.js 2>&1 | grep -E 'level=' || true"
    rows=$(remote "$(instance app)" 300 "set -euo pipefail
$DB_ENV
mysql -N -e \"select count(*), coalesce(sum(issue_quantity), 0) from coupon_event where business_date = '\$D';\"")
    echo "coupon_event $rows"
    [ "$(echo $rows | awk '{print $1}')" = 23 ] || die "그날 쿠폰 회차가 23개가 아니다. 위의 작업 로그와 배치 서버 로그를 본다"
    ;;
  run)
    name="${2:?회차 이름을 준다}"; base="${3:?회원 시작 번호를 준다}"; rate=90; hold=30s; prof=""
    shift 3
    [ $# -eq 0 ] || [ "${1#--}" != "$1" ] || { rate="$1"; shift; }
    [ $# -eq 0 ] || [ "${1#--}" != "$1" ] || { hold="$1"; shift; }
    while [ $# -gt 0 ]; do
      case "$1" in
        --profile) prof="${2:?--profile 뒤에 cpu, wall, both 가운데 하나를 준다}"; shift 2 ;;
        *) die "모르는 선택지다: $1" ;;
      esac
    done
    hold_ms=$(( $(k6_seconds "$hold") * 1000 ))
    [ "$hold_ms" -le 60000 ] || die "유지 시간은 몰림(약 30초)에 맞춰 60초 안으로 준다: $hold"
    # 회차와 이벤트 번호는 COUPON_PREPARE 가 매긴다. 캠페인 번호 순으로 측정 20개와 데우기 3개를 읽는다
    ids=$(remote "$(instance app)" 300 "set -euo pipefail
$DB_ENV
mysql -N -e \"select group_concat(coupon_event_id order by campaign_id) from coupon_event where business_date = '\$D' and campaign_id between 30000001 and 30000020;
select group_concat(coupon_event_id order by campaign_id) from coupon_event where business_date = '\$D' and campaign_id between 30000021 and 30000023;\"")
    events=$(sed -n 1p <<< "$ids"); warm_events=$(sed -n 2p <<< "$ids")
    [ "$(tr ',' '\n' <<< "$events" | grep -c .)" = 20 ] && [ "$(tr ',' '\n' <<< "$warm_events" | grep -c .)" = 3 ] \
      || die "그날 쿠폰 회차를 읽지 못했다. prepare 를 먼저 부른다: $ids"
    if [ -n "$prof" ]; then
      case "$name" in *-profile) ;; *) die "프로파일링 회차는 이름을 -profile 로 끝낸다. 예: v3-run1-profile" ;; esac
      PROFILE_BATCHES=""
      if [ -n "${SNAPSHOT_OUT:-}" ]; then
        mkdir -p "$SNAPSHOT_OUT/$name"
        PROFILE_BATCHES="$SNAPSHOT_OUT/$name/profile-batches.txt"
        : > "$PROFILE_BATCHES"
      fi
      export PROFILE_BATCHES
      pyroscope_up
      profile "$name" $(( RAMP_SECONDS + hold_ms / 1000 + 10 )) "$prof" &
      prof_pid=$!
    fi
    require_snapshot "$name"
    start=$(now_ms); rc=0; out=$(mktemp)
    ( loadgen 1800 "ulimit -n 250000 2> /dev/null || true
$(ship loadtest/coupon/issue.js)
start=\$(ms)
rm -f \$OUT/summary-$name.json
k6 run -q -o experimental-prometheus-rw --tag testid=coupon-$name \\
  -e BASE_URL=\"\$BASE_URL\" -e JWT_SECRET=\"\$JWT\" -e WARM_RATE=$rate -e MEMBER_BASE=$base -e HOLD_MS=$hold_ms \\
  -e EVENT_IDS=$events -e WARM_EVENT_IDS=$warm_events \\
  --summary-export \$OUT/summary-$name.json loadtest/coupon/issue.js > \$OUT/k6-$name.log 2>&1 || true
echo \"window \$start \$(ms)\"
s0=\$(grep -m1 -o 'scenario_start [0-9]*' \$OUT/k6-$name.log | cut -d' ' -f2 || true)
s0=\${s0:-\$start}
echo \"hold \$((s0 + $((RAMP_SECONDS * 1000)))) \$((s0 + $((RAMP_SECONDS * 1000)) + $hold_ms))\"
echo \"k6-summary \$(tr -d '\\n' < \$OUT/summary-$name.json 2> /dev/null || true)\"
grep -E '✓|✗|↳|coupon_|http_reqs|http_req_duration|http_req_failed|iterations|vus_max' \$OUT/k6-$name.log | head -40 || true
echo \"errors\"
grep 'level=error' \$OUT/k6-$name.log | tail -5 || true" ) > "$out" || rc=$?
    grep -v '^k6-summary ' "$out" || true
    record_warnings "$name" "$start" "$(now_ms)"
    prc=0
    [ -z "${prof_pid:-}" ] || wait "$prof_pid" || prc=$?
    wait
    arc=0; PROFILE_FAILED="$([ "$prc" -eq 0 ] || echo 1)" after_run "$name" "$out" || arc=$?
    [ "$rc" -ne 0 ] || rc=$arc
    # 캡처(Call Tree, 프로파일 보관)가 Pyroscope 를 읽은 뒤에 내린다
    [ -z "$prof" ] || pyroscope_down
    if [ "$prc" -ne 0 ] && [ "$rc" -eq 0 ]; then
      echo "PROFILE-FAILED $name: 프로파일링이 $prc 로 끝났다. 빠진 묶음이 있을 수 있어 진단을 끝난 것으로 적지 않는다" >&2
      rc=5
    fi
    exit "$rc"
    ;;
  metrics)
    metrics "${2:-}" "${3:-}"
    ;;
  profile)
    # 회차 없이 붙일 때도 받을 곳이 있어야 한다. 끝난 뒤 그라파나에서 보게 내리지 않는다
    pyroscope_up
    profile "${2:-}" "${3:-60}" "${4:-wall}"
    ;;
  rows)
    # 발급된 쿠폰과 재고와 일일 한도가 서로 맞는지 본다. 측정 이벤트 20개의 발급이 2,000건이어야 한다
    remote "$(instance app)" 300 "set -euo pipefail
$DB_ENV
mysql -N -e \"select 'member_coupon', count(*) from member_coupon m join coupon_event e on e.coupon_event_id = m.coupon_event_id where e.business_date = '\$D' and e.campaign_id between 30000001 and 30000020;
select 'inventory', i.status, count(*) from coupon_inventory i join coupon_event e on e.coupon_event_id = i.coupon_event_id where e.business_date = '\$D' and e.campaign_id between 30000001 and 30000020 group by i.status;
select 'over_stock', count(*) from (select coupon_event_id from member_coupon group by coupon_event_id having count(*) > 100) x join coupon_event e using (coupon_event_id) where e.campaign_id between 30000001 and 30000020;
select 'duplicate', count(*) from (select member_id, coupon_event_id from member_coupon group by member_id, coupon_event_id having count(*) > 1) x;
select 'over_limit', count(*) from coupon_daily_limit where business_date = '\$D' and issued_count > 3;\""
    ;;
  dashboard)
    #
    # 모니터링 서버는 띄울 때 lc-infra 의 기본 브랜치를 받아 그라파나를 올린다. 저장소에 올리지 않은 쿠폰 대시보드는 거기에 없어 직접 넣는다.
    # 그라파나가 30초마다 대시보드 폴더를 다시 읽어 다시 띄우지 않는다. 모니터링 서버를 다시 만들면 다시 부른다.
    #
    f="$LC_INFRA_DIR/observability/grafana/dashboards/domain/coupon.json"
    [ -f "$f" ] || die "LC_INFRA_DIR 에 쿠폰 대시보드가 없다: $f"
    remote "$(instance monitoring)" 120 "set -euo pipefail
d=\$(ls -d /opt/$PROJECT/infra/observability/grafana/dashboards/domain)
echo $(base64 < "$f" | tr -d '\n') | base64 -d > \$d/coupon.json
ls -l \$d"
    ;;
  *)
    sed -n '3,17p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
