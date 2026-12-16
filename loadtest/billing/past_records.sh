#!/usr/bin/env bash
#
# 규모 시드(loadtest/adserving/gen_data.py --history-days)가 넣은 지난 노출 위에 정산과 분석이 읽는 지난 기록을 넣는다(#99).
# 규모 시드는 서빙, 노출, 스와이프 기록만 넣어 지난 날짜의 판정, 예산 계획, 원장, 쿠폰, event_log 가 빈다.
# 이 스크립트가 그 표를 같은 날짜만큼 채워, 날짜를 당기지 않고 어제 날짜의 수동 재계산(A-05)과 정산 조회를 잴 수 있게 한다.
#
#   AWS_PROFILE=<프로필> loadtest/billing/past_records.sh [날짜 수]
#   loadtest/billing/past_records.sh --print [날짜 수] | <mysql>     SQL 만 찍는다. 로컬 MySQL 에 넣어 확인할 때 쓴다
#
# --print 는 멈추고 실패하는 판정을 하지 않는다. 출력의 seed_check 가 ok 인지, 끝의 over_budget, ledger_mismatch,
# wishlist_short 행이 없는지 넣는 쪽이 본다. ok 가 아니면 SQL 이 이어 돌아도 그 결과를 쓰지 않는다.
#
# 규모 시드를 넣은 뒤, 시험 전에 한 번 부른다. 날짜 수는 규모 시드의 SEED_HISTORY_DAYS 를 넘지 않는다(기본 30).
#
# reset 을 되풀이하는 시험이면 따로 부르지 않고 loadtest/adserving/run.sh 에 SEED_PAST_RECORDS=1 을 준다(#127).
# seed 가 이 스크립트를 행 수를 남기기 전에 불러, reset 의 rewind 가 이 기록을 남기고 시험일 행만 되돌린다.
# 시드 뒤에 따로 부르면 남긴 행 수와 달라져 다음 reset 이 rewind 대신 시드를 처음부터 넣고, 그때 이 기록은 사라진다.
# 재계산처럼 원본을 바꾸지 않는 시험은 따로 한 번 넣고 reset 없이 되풀이해도 된다.
#
# 넣는 양은 규모 시드와 시스템 설계를 따른다. 캠페인, 점주, 가게는 시드의 것(같은 번호)을 그대로 쓴다.
#   예산 계획      캠페인마다 하루 한 행. 하루 예산은 캠페인의 값, 단가는 platform_setting 의 IMPRESSION_UNIT_PRICE. 다음 날 13:30 에 해제했다.
#                  시드 날 하루 전의 계획만 해제 전이다. 운영에서도 그날 01:00 집계는 13:30 해제보다 먼저 돈다
#   판정           그날의 유효 노출마다 같은 serve_id 로 한 행. 20건에 한 건을 NOT_BILLED_BUDGET 으로 둬 상태별로 세는 길을 탄다
#   원장           계획마다 00:00 예약(하루 예산만큼)과 다음 날 13:30 해제(예약에서 과금 합을 뺀 몫). 해제 전인 계획은 예약만 있다. 소진은 판정이 정본이라 DEDUCT 는 넣지 않는다
#   쿠폰           캠페인 3%(시스템 설계 부록 D 기준)가 그날 쿠폰을 열고 캠페인의 발급 수량만큼 발급한다. 발급의 절반은 사용, 나머지는 만료다
#   event_log      하루 EVENT_ROWS 행(기본 57,000, 부록 E). 쿠폰 이벤트는 위 쿠폰 행과 짝을 맞추고, 찜 목록 보기는 부록 C 의 하루 22,658건, 나머지는 지도, 포스터, 알림으로 나눈다
#
set -euo pipefail

# --print 는 AWS 없이 돈다. 원격으로 넣을 때만 common.sh 를 읽는다(AWS_PROFILE 을 요구한다)
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
PRINT=""
[ "${1:-}" = --print ] && { PRINT=1; shift; }
DAYS="${1:-30}"
EVENT_ROWS="${EVENT_ROWS:-57000}"
WISHLIST_VIEWS="${WISHLIST_VIEWS:-22658}"
# 쿠폰을 거는 캠페인의 비율(%)이다. 시스템 설계 부록 D 의 기준 3%
COUPON_PERCENT="${COUPON_PERCENT:-3}"

for name in DAYS EVENT_ROWS WISHLIST_VIEWS COUPON_PERCENT; do
  value="${!name}"
  [[ "$value" =~ ^[1-9][0-9]{0,6}$ ]] || die "$name 은 1 이상의 정수여야 한다: $value"
done
[ "$DAYS" -le 400 ] || die "DAYS 는 400 이하다: $DAYS"
# 번호 표(lt_past_seq)가 다섯 자리라 하루 100,000행까지다
[ "$EVENT_ROWS" -le 100000 ] || die "EVENT_ROWS 는 100000 이하다: $EVENT_ROWS"
[ "$COUPON_PERCENT" -le 100 ] || die "COUPON_PERCENT 는 100 이하다: $COUPON_PERCENT"
[ "$WISHLIST_VIEWS" -lt "$EVENT_ROWS" ] || die "WISHLIST_VIEWS 는 EVENT_ROWS 보다 작아야 한다"

# 시드의 번호 대역이다(gen_data.py 의 B). 캠페인, 가게, 점주는 같은 번호다
LO=30000001
HI=30999999

# 시드를 확인하고 번호 표를 만든다. 지난 노출이 없거나 이미 넣었으면 멈춘다
prologue_sql() {
  cat <<SQL
SET @lo = $LO, @hi = $HI;
SET @cut = (SELECT seed_date FROM lt_seed WHERE state = 'READY');
SELECT CASE WHEN (SELECT COUNT(*) FROM lt_seed WHERE state = 'READY') <> 1 THEN 'no_seed'
            WHEN EXISTS (SELECT 1 FROM budget_daily_plan WHERE campaign_id BETWEEN @lo AND @hi AND business_date < @cut)
              THEN 'already_loaded'
            WHEN NOT EXISTS (SELECT 1 FROM impression_log WHERE business_date = DATE_SUB(@cut, INTERVAL $DAYS DAY))
              THEN 'short_seed'
            ELSE 'ok' END AS seed_check;
SELECT '시드 뒤에 따로 넣어 다음 reset 이 이 기록을 지운다. reset 을 되풀이하면 run.sh 에 SEED_PAST_RECORDS=1 을 준다' AS warning
  FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'lt_seed_counts';
DROP TABLE IF EXISTS lt_past_digit, lt_past_seq;
CREATE TABLE lt_past_digit (d INT PRIMARY KEY);
INSERT INTO lt_past_digit VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9);
CREATE TABLE lt_past_seq (n INT PRIMARY KEY);
INSERT INTO lt_past_seq
SELECT a.d + 10 * b.d + 100 * c.d + 1000 * e.d + 10000 * f.d
  FROM lt_past_digit a, lt_past_digit b, lt_past_digit c, lt_past_digit e, lt_past_digit f
 WHERE a.d + 10 * b.d + 100 * c.d + 1000 * e.d + 10000 * f.d < $EVENT_ROWS;
DROP TABLE lt_past_digit;
SQL
}

# 하루치다. @k 일 전의 기록을 넣는다
day_sql() {
  local k="$1"
  cat <<SQL
SET @lo = $LO, @hi = $HI;
SET @cut = (SELECT seed_date FROM lt_seed WHERE state = 'READY');
SET @d = DATE_SUB(@cut, INTERVAL $k DAY);
SET @price = (SELECT CAST(setting_value AS UNSIGNED) FROM platform_setting WHERE setting_key = 'IMPRESSION_UNIT_PRICE');
SET @members = (SELECT COUNT(*) FROM member WHERE member_id BETWEEN @lo AND @hi);
SET @campaigns = (SELECT COUNT(*) FROM campaign WHERE campaign_id BETWEEN @lo AND @hi);
SET @reserved_at = TIMESTAMP(@d, '00:00:01');
-- 시드 날 하루 전의 계획은 시드 날 13:30 에 해제되므로 아직 해제 전이다
SET @released_at = IF($k = 1, NULL, TIMESTAMP(DATE_ADD(@d, INTERVAL 1 DAY), '13:30:00'));
START TRANSACTION;
INSERT INTO budget_daily_plan (campaign_id, owner_id, business_date, daily_budget, unit_price, paused, status_changed_at,
                               created_at, updated_at, released_at)
SELECT campaign_id, owner_id, @d, daily_budget, @price, 0, @reserved_at, @reserved_at, COALESCE(@released_at, @reserved_at), @released_at
  FROM campaign WHERE campaign_id BETWEEN @lo AND @hi;
INSERT INTO deduction_result (serve_id, campaign_id, owner_id, business_date, billing_status, unit_price, created_at, updated_at)
SELECT i.serve_id, i.campaign_id, p.owner_id, @d, IF(CRC32(i.serve_id) % 20 = 0, 'NOT_BILLED_BUDGET', 'BILLED'), p.unit_price,
       i.created_at + INTERVAL 1 SECOND, i.created_at + INTERVAL 1 SECOND
  FROM impression_log i
  JOIN budget_daily_plan p ON p.campaign_id = i.campaign_id AND p.business_date = @d
 WHERE i.business_date = @d AND i.campaign_id BETWEEN @lo AND @hi AND i.validity = 'VALID'
 ORDER BY i.created_at;
INSERT INTO point_ledger (owner_id, campaign_id, business_date, entry_type, source, amount, created_at, updated_at)
SELECT owner_id, campaign_id, @d, 'RESERVE', 'RECONCILIATION', -daily_budget, @reserved_at, @reserved_at
  FROM budget_daily_plan WHERE campaign_id BETWEEN @lo AND @hi AND business_date = @d;
INSERT INTO point_ledger (owner_id, campaign_id, business_date, entry_type, source, amount, created_at, updated_at)
SELECT p.owner_id, p.campaign_id, @d, 'RELEASE', 'RECONCILIATION', p.daily_budget - COALESCE(s.billed, 0), @released_at, @released_at
  FROM budget_daily_plan p
  LEFT JOIN (SELECT campaign_id, SUM(unit_price) AS billed FROM deduction_result
              WHERE business_date = @d AND campaign_id BETWEEN @lo AND @hi AND billing_status = 'BILLED'
              GROUP BY campaign_id) s ON s.campaign_id = p.campaign_id
 WHERE p.campaign_id BETWEEN @lo AND @hi AND p.business_date = @d AND p.released_at IS NOT NULL
   AND p.daily_budget - COALESCE(s.billed, 0) > 0;
INSERT INTO coupon_event (campaign_id, business_date, issue_quantity, usable_start_at, usable_end_at, status, status_changed_at,
                          created_at, updated_at, store_id, store_name, store_image_url, discount_target_type, discount_type,
                          discount_value)
SELECT c.campaign_id, @d, c.issue_quantity, TIMESTAMP(@d, c.usable_start_time), TIMESTAMP(@d, c.usable_end_time), 'ENDED',
       @reserved_at, @reserved_at, TIMESTAMP(@d, c.usable_end_time), c.store_id, s.name, NULL, c.discount_target_type, c.discount_type, c.discount_value
  FROM campaign c JOIN store s ON s.store_id = c.store_id
 WHERE c.campaign_id BETWEEN @lo AND @hi AND c.discount_target_type = 'ALL'
   AND (c.campaign_id + $k) % 100 < $COUPON_PERCENT;
INSERT INTO member_coupon (coupon_event_id, member_id, coupon_code, status, usable_start_at, usable_end_at, created_at, updated_at)
SELECT e.coupon_event_id, @lo + MOD(e.campaign_id * 7919 + $k * 131 + q.n, @members),
       UNHEX(MD5(CONCAT('lt-past-', e.coupon_event_id, '-', q.n))), IF(q.n % 2 = 0, 'USED', 'EXPIRED'),
       e.usable_start_at, e.usable_end_at, e.usable_start_at + INTERVAL q.n MINUTE, e.usable_end_at
  FROM coupon_event e JOIN lt_past_seq q ON q.n < e.issue_quantity
 WHERE e.business_date = @d AND e.campaign_id BETWEEN @lo AND @hi;
INSERT INTO coupon_usage_history (member_coupon_id, store_id, discount_amount, created_at, updated_at)
SELECT m.member_coupon_id, e.store_id, IF(e.discount_type = 'AMOUNT', e.discount_value, 1000),
       m.created_at + INTERVAL 30 MINUTE, m.created_at + INTERVAL 30 MINUTE
  FROM member_coupon m JOIN coupon_event e ON e.coupon_event_id = m.coupon_event_id
 WHERE e.business_date = @d AND e.campaign_id BETWEEN @lo AND @hi AND m.status = 'USED';
COMMIT;
START TRANSACTION;
INSERT INTO event_log (event_id, event_type, member_id, campaign_id, store_id, coupon_event_id, occurred_at, created_at, updated_at)
SELECT CONCAT('lt-past-open-', e.coupon_event_id), 'issue_open', NULL, e.campaign_id, e.store_id, e.coupon_event_id,
       e.usable_start_at, e.usable_start_at, e.usable_start_at
  FROM coupon_event e WHERE e.business_date = @d AND e.campaign_id BETWEEN @lo AND @hi;
INSERT INTO event_log (event_id, event_type, member_id, campaign_id, store_id, coupon_event_id, member_coupon_id, occurred_at,
                       created_at, updated_at)
SELECT CONCAT('lt-past-', t.kind, '-', m.member_coupon_id), t.kind, m.member_id, e.campaign_id, e.store_id,
       IF(t.kind = 'issue', e.coupon_event_id, NULL), m.member_coupon_id, t.at, t.at, t.at
  FROM member_coupon m
  JOIN coupon_event e ON e.coupon_event_id = m.coupon_event_id
  JOIN LATERAL (SELECT 'issue' AS kind, m.created_at AS at
                UNION ALL SELECT IF(m.status = 'USED', 'redeem', 'expire'),
                                 IF(m.status = 'USED', m.created_at + INTERVAL 30 MINUTE, m.usable_end_at)) t
 WHERE e.business_date = @d AND e.campaign_id BETWEEN @lo AND @hi;
SET @coupon_events = (SELECT COUNT(*) FROM event_log WHERE event_id LIKE 'lt-past-%' AND occurred_at >= @d
                         AND occurred_at < DATE_ADD(@d, INTERVAL 1 DAY));
INSERT INTO event_log (event_id, event_type, member_id, campaign_id, store_id, occurred_at, created_at, updated_at)
SELECT CONCAT('lt-past-', @d, '-', q.n), t.kind, @lo + MOD(q.n * 104729 + $k * 12000, @members),
       IF(t.kind IN ('poster_open', 'notification_sent'), @lo + MOD(q.n * 37 + $k, @campaigns), NULL),
       IF(t.kind IN ('poster_open', 'notification_sent'), @lo + MOD(q.n * 37 + $k, @campaigns), NULL),
       t.at, t.at, t.at
  FROM lt_past_seq q
  JOIN LATERAL (SELECT CASE WHEN q.n < $WISHLIST_VIEWS THEN 'wishlist_view'
                            WHEN q.n % 3 = 0 THEN 'map_view'
                            WHEN q.n % 3 = 1 THEN 'poster_open'
                            ELSE 'notification_sent' END AS kind,
                       TIMESTAMP(@d, '10:00:00') + INTERVAL (q.n * 14400 DIV $EVENT_ROWS) SECOND AS at) t
 WHERE q.n < $EVENT_ROWS - @coupon_events;
COMMIT;
SELECT CONCAT('day -', $k, ' ', @d) AS day,
       (SELECT COUNT(*) FROM deduction_result WHERE business_date = @d AND campaign_id BETWEEN @lo AND @hi) AS deductions,
       (SELECT COUNT(*) FROM member_coupon m JOIN coupon_event e ON e.coupon_event_id = m.coupon_event_id
         WHERE e.business_date = @d AND e.campaign_id BETWEEN @lo AND @hi) AS coupons,
       (SELECT COUNT(*) FROM event_log WHERE occurred_at >= @d AND occurred_at < DATE_ADD(@d, INTERVAL 1 DAY)
           AND event_id LIKE 'lt-past-%') AS events;
SQL
}

# 넣은 기록이 서로 맞는지 본다. 어긋나면 그 행을 찍고 실패로 끝낸다
epilogue_sql() {
  cat <<SQL
SET @lo = $LO, @hi = $HI;
SET @cut = (SELECT seed_date FROM lt_seed WHERE state = 'READY');
DROP TABLE IF EXISTS lt_past_seq;
ANALYZE TABLE budget_daily_plan, deduction_result, point_ledger, coupon_event, member_coupon, coupon_usage_history, event_log;
SELECT 'over_budget' AS problem, p.campaign_id, p.business_date
  FROM budget_daily_plan p
  JOIN (SELECT campaign_id, business_date, SUM(unit_price) AS billed FROM deduction_result
         WHERE campaign_id BETWEEN @lo AND @hi AND business_date < @cut AND billing_status = 'BILLED'
         GROUP BY campaign_id, business_date) s ON s.campaign_id = p.campaign_id AND s.business_date = p.business_date
 WHERE s.billed > p.daily_budget
 LIMIT 5;
-- 원장 합은 충전에서 해제한 날의 과금 합과 해제 전 계획의 예약을 뺀 값이다
SELECT 'ledger_mismatch' AS problem, l.owner_id, l.ledger, COALESCE(b.billed, 0) AS billed, COALESCE(u.held, 0) AS held, c.charged
  FROM (SELECT owner_id, SUM(amount) AS ledger FROM point_ledger WHERE owner_id BETWEEN @lo AND @hi GROUP BY owner_id) l
  JOIN (SELECT owner_id, SUM(amount) AS charged FROM point_ledger
         WHERE owner_id BETWEEN @lo AND @hi AND entry_type = 'CHARGE' GROUP BY owner_id) c ON c.owner_id = l.owner_id
  LEFT JOIN (SELECT r.owner_id, SUM(r.unit_price) AS billed FROM deduction_result r
               JOIN budget_daily_plan p ON p.campaign_id = r.campaign_id AND p.business_date = r.business_date
              WHERE r.owner_id BETWEEN @lo AND @hi AND r.business_date < @cut AND r.billing_status = 'BILLED'
                AND p.released_at IS NOT NULL
              GROUP BY r.owner_id) b ON b.owner_id = l.owner_id
  LEFT JOIN (SELECT owner_id, SUM(daily_budget) AS held FROM budget_daily_plan
              WHERE owner_id BETWEEN @lo AND @hi AND business_date < @cut AND released_at IS NULL
              GROUP BY owner_id) u ON u.owner_id = l.owner_id
 WHERE l.ledger + COALESCE(b.billed, 0) + COALESCE(u.held, 0) <> c.charged
 LIMIT 5;
-- 쿠폰 로그가 많아 찜 목록 보기가 WISHLIST_VIEWS 에 못 미친 날이다
SELECT 'wishlist_short' AS problem, DATE(occurred_at) AS day, COUNT(*) AS views
  FROM event_log WHERE event_type = 'wishlist_view' AND event_id LIKE 'lt-past-%' AND occurred_at < @cut
 GROUP BY DATE(occurred_at) HAVING COUNT(*) < $WISHLIST_VIEWS
 LIMIT 5;
SELECT table_name, table_rows, ROUND(data_length / 1048576) AS data_mb, ROUND(index_length / 1048576) AS index_mb
  FROM information_schema.tables
 WHERE table_schema = DATABASE()
   AND table_name IN ('budget_daily_plan', 'deduction_result', 'point_ledger', 'coupon_event', 'member_coupon',
                      'coupon_usage_history', 'event_log');
SQL
}

# 확인 쿼리의 결과에 문제 행이 있으면 실패로 본다
check_epilogue() {
  local out="$1"
  printf '%s\n' "$out"
  if printf '%s\n' "$out" | grep -q -E '^(over_budget|ledger_mismatch|wishlist_short)'; then
    die "넣은 기록이 서로 맞지 않는다. 위 행을 본다"
  fi
}

if [ -n "$PRINT" ]; then
  prologue_sql
  for k in $(seq "$DAYS" -1 1); do day_sql "$k"; done
  epilogue_sql
  exit 0
fi

. "$(dirname "$0")/../lib/common.sh"
app=$(instance app)
run_sql() {
  remote "$app" "$1" "set -euo pipefail
$DB_ENV
mysql -N <<'LTSQL'
$2
LTSQL"
}

out=$(run_sql 300 "$(prologue_sql)")
printf '%s\n' "$out"
printf '%s\n' "$out" | grep -q '^ok$' || die "규모 시드의 지난 기록이 없거나(no_seed), 이미 넣었거나(already_loaded), 날짜 수만큼 쌓여 있지 않다(short_seed)"
for k in $(seq "$DAYS" -1 1); do
  started=$(date +%s)
  run_sql 1800 "$(day_sql "$k")"
  echo "past day -$k $(( $(date +%s) - started ))s"
done
check_epilogue "$(run_sql 1800 "$(epilogue_sql)")"
