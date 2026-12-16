#!/usr/bin/env bash
#
# 부하 시험 환경의 RDS 에 지난 날짜의 노출 기록을 넣는다(#1594).
# reset 은 데이터베이스를 지워 serve_log, impression_log, deduction_result 가 빈 채로 시작한다. 운영처럼 표가 버퍼 풀보다 큰 조건을 만들려고 넣는다.
# reset 과 prepare 뒤, run 앞에 부른다. 다음 reset 이 데이터베이스째 지우므로 따로 지우지 않는다.
# 규모 시드(SEED_HISTORY_DAYS)를 쓰는 환경에서는 부르지 않는다. 다음 reset 의 rewind 가 시드 대역의 판정을 지우거나 행 수가 달라져
# 시드를 처음부터 다시 넣는다. 그 환경의 지난 판정은 loadtest/billing/past_records.sh 가 넣는다.
#
#   AWS_PROFILE=<프로필> loadtest/billing/history.sh [날짜 수]
#
# 날마다 run 이 쓰는 회원 대역(MEMBER_BASE 부터 MEMBERS 명)마다 serve_log 를 SERVE_PER_DAY 행, impression_log 와 deduction_result 를 IMP_PER_DAY 행 넣는다.
# serve_id 는 그 행의 시각을 앞 48비트에 둔 UUIDv7 꼴이라 앱이 쓰는 행처럼 시간 순으로 쌓인다.
# 판정은 NOT_BILLED_BUDGET 으로 넣는다. BILLED 로 넣으면 점주의 소진 합에 들어가 시험 중의 예산 판정이 바뀔 수 있다.
#
set -euo pipefail
. "$(dirname "$0")/../lib/common.sh"

DAYS="${1:-30}"
MEMBER_BASE="${MEMBER_BASE:-30000001}"
MEMBERS="${MEMBERS:-10000}"
SERVE_PER_DAY="${SERVE_PER_DAY:-20}"
IMP_PER_DAY="${IMP_PER_DAY:-7}"
# 시드의 캠페인, 가게, 점주는 같은 번호(30000001 부터 1,000개)다(loadtest/adserving/gen_data.py)
CAMPAIGN_BASE="${CAMPAIGN_BASE:-30000001}"
CAMPAIGNS="${CAMPAIGNS:-1000}"

# 수열(lt_seq)을 만드는 재귀의 한도다
SEQ_MAX=100000
for name in MEMBERS SERVE_PER_DAY IMP_PER_DAY; do
  value="${!name}"
  if ! [[ "$value" =~ ^[1-9][0-9]{0,5}$ ]] || [ "$value" -gt "$SEQ_MAX" ]; then
    echo "$name 은 1 이상 $SEQ_MAX 이하의 정수여야 한다: $value" >&2
    exit 1
  fi
done

# 도는 중에 한국 시각으로 자정을 넘겨도 같은 날짜를 다시 넣지 않게 기준일을 시작할 때 한 번만 정한다
BASE_DATE=$(TZ=KST-9 date +%F)

app=$(instance app)

remote "$app" 300 "set -euo pipefail
$DB_ENV
mysql -N <<'LTSQL'
SELECT 'campaign_id=store_id=owner_id', COUNT(*) FROM campaign
 WHERE campaign_id BETWEEN $CAMPAIGN_BASE AND $CAMPAIGN_BASE + $CAMPAIGNS - 1
   AND store_id = campaign_id AND owner_id = campaign_id;
SET SESSION cte_max_recursion_depth = $SEQ_MAX;
DROP TABLE IF EXISTS lt_seq;
CREATE TABLE lt_seq (n INT NOT NULL PRIMARY KEY);
INSERT INTO lt_seq WITH RECURSIVE s (n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM s WHERE n < GREATEST($MEMBERS, $SERVE_PER_DAY, $IMP_PER_DAY) - 1) SELECT n FROM s;
LTSQL"

for d in $(seq 1 "$DAYS"); do
  started=$(date +%s)
  remote "$app" 1800 "set -euo pipefail
$DB_ENV
mysql -N <<'LTSQL'
SET @d = DATE('$BASE_DATE') - INTERVAL $d DAY;
INSERT INTO serve_log (serve_id, business_date, feed_id, member_id, campaign_id, store_id, slot_type, slot_position, served_at, created_at, updated_at)
SELECT /*+ NO_MERGE(t) */ CONCAT(UNHEX(LPAD(HEX(FLOOR(UNIX_TIMESTAMP(t.at) * 1000)), 12, '0')), RANDOM_BYTES(10)), @d, RANDOM_BYTES(16),
       t.member_id, t.c, t.c, 'ALLOCATION', t.pos, t.at, t.at, t.at
  FROM (SELECT $MEMBER_BASE + m.n AS member_id, $CAMPAIGN_BASE + FLOOR(RAND() * $CAMPAIGNS) AS c,
               1 + k.n % 10 AS pos, TIMESTAMP(@d) + INTERVAL FLOOR(RAND() * 86400000000) MICROSECOND AS at
          FROM lt_seq m JOIN lt_seq k ON k.n < $SERVE_PER_DAY
         WHERE m.n < $MEMBERS) t
 ORDER BY t.at;
INSERT INTO impression_log (serve_id, member_id, business_date, campaign_id, store_id, slot_type, slot_position, displayed_at,
                            lat_rounded, lng_rounded, validity, sold_out, created_at, updated_at, dispatched_at, dispatch_attempts)
SELECT /*+ NO_MERGE(t) */ CONCAT(UNHEX(LPAD(HEX(FLOOR(UNIX_TIMESTAMP(t.at) * 1000)), 12, '0')), RANDOM_BYTES(10)), t.member_id, @d, t.c, t.c,
       'ALLOCATION', t.pos, t.at, 37.555, 126.923, 'VALID', FALSE, t.at, t.at, t.at + INTERVAL 1 SECOND, 0
  FROM (SELECT $MEMBER_BASE + m.n AS member_id, $CAMPAIGN_BASE + FLOOR(RAND() * $CAMPAIGNS) AS c,
               1 + k.n % 10 AS pos, TIMESTAMP(@d) + INTERVAL FLOOR(RAND() * 86400000000) MICROSECOND AS at
          FROM lt_seq m JOIN lt_seq k ON k.n < $IMP_PER_DAY
         WHERE m.n < $MEMBERS) t
 ORDER BY t.at;
INSERT INTO deduction_result (serve_id, campaign_id, owner_id, business_date, billing_status, unit_price, created_at, updated_at)
SELECT serve_id, campaign_id, campaign_id, business_date, 'NOT_BILLED_BUDGET', 100, created_at + INTERVAL 1 SECOND, created_at + INTERVAL 1 SECOND
  FROM impression_log WHERE business_date = @d
 ORDER BY created_at;
LTSQL"
  echo "history day -$d $(( $(date +%s) - started ))s"
done

remote "$app" 1800 "set -euo pipefail
$DB_ENV
mysql -t <<'LTSQL'
DROP TABLE lt_seq;
ANALYZE TABLE serve_log, impression_log, deduction_result;
SELECT table_name, table_rows, ROUND(data_length / 1048576) AS data_mb, ROUND(index_length / 1048576) AS index_mb
  FROM information_schema.tables
 WHERE table_schema = DATABASE() AND table_name IN ('serve_log', 'impression_log', 'deduction_result');
SELECT @@innodb_buffer_pool_size / 1048576 AS buffer_pool_mb;
LTSQL"
