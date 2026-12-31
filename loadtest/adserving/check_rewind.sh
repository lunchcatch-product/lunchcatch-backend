#!/usr/bin/env bash
#
# 광고 서빙 시드의 되돌리기(rewind)를 작은 시드로 시험한다(#182). PR 게이트가 부하 시험 스크립트나 마이그레이션을 바꾼 PR 에서 돌린다.
# 부하 시험 환경에서 rewind 가 어긋나면 시드를 처음부터 넣어야 해 1시간과 디스크 잔고를 쓴다. 그 어긋남을 AWS 에 가기 전에 잡는다.
#
#   LT_MYSQL='mysql -h127.0.0.1 -uroot lunchcatch' loadtest/adserving/check_rewind.sh
#
# 빈 DB 를 준다. 표가 없으면 앱의 마이그레이션으로 먼저 만든다. 시드를 넣고 행 수를 남긴 뒤 시험과 00:00 묶음이 그날 쓰는 행을 흉내 낸다.
# 그다음 같은 날 rewind 와 다음 날 rewind --slide 1 이 행 수를 시드 직후로 되돌리는지 run.sh 와 같은 함수(counts.sh)로 맞댄다.
#
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
: "${LT_MYSQL:?LT_MYSQL 에 시험 DB 로 잇는 mysql 명령을 준다}"
#
# counts.sh 의 함수가 부르는 mysql 을 시험 DB 로 잇는다. LT_MYSQL 은 명령과 인자라 단어로 나눠 부른다.
# command 를 붙여야 LT_MYSQL 이 mysql 로 시작할 때 이 함수가 자기를 끝없이 부르지 않는다. CI 가 그렇게 주어 아무것도 찍지 않고 멈췄다.
#
# shellcheck disable=SC2086
mysql() { command $LT_MYSQL "$@"; }
# shellcheck source=counts.sh
. "$HERE/counts.sh"

#
# 표가 없는 DB 면 앱의 마이그레이션을 넣는다. 순서는 DomainFlywayMigrator 와 같다(도메인 폴더 이름순, 그 안에서 버전 번호순).
# Flyway 를 거치지 않고 SQL 을 그대로 넣는다. 마이그레이션이 자리표시자 같은 Flyway 만의 문법을 쓰기 시작하면 이 단계가 SQL 오류로 멈춘다
#
MIGRATION="$HERE/../../src/main/resources/db/migration"
if [ "$(mysql -N -e 'SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()')" = 0 ]; then
  echo "0. 앱의 마이그레이션으로 표를 만든다"
  for d in $(find "$MIGRATION" -mindepth 1 -maxdepth 1 -type d -exec basename {} \; | LC_ALL=C sort); do
    for f in $(find "$MIGRATION/$d" -maxdepth 1 -name 'V*__*.sql' -exec basename {} \; | sort -t_ -k1.2 -n); do
      mysql < "$MIGRATION/$d/$f" || { echo "마이그레이션 $d/$f 를 넣지 못했다" >&2; exit 1; }
    done
  done
fi

D0=2026-01-10
D1=2026-01-11

gen() {
  python3 -B "$HERE/gen_data.py" --members 2000 --stores 300 --area-km 6.3 --history-days 4 --history-rows 2000 \
    --filter-percent 30 --shape ci "$@"
}

#
# 시험과 00:00 묶음이 영업일 하루에 쓰는 행을 흉내 낸다. 인자는 영업일이다.
# 묶음은 그날 행을 끝냄으로 바꾸고 전날 날짜로도 행을 남긴다(BILLING_DAILY_RELEASE). 2026-12-25 의 rewind 실패가 이 전날 행이었다
#
touch_day() {
  mysql -e "UPDATE batch_execution_log SET status = 'SUCCESS', failure_reason = NULL WHERE job_name = 'DAILY_0000' AND business_date = '$1';
INSERT INTO batch_execution_log (job_name, business_date, status, finished_at, failure_reason, processed_count, owner_id, created_at, updated_at)
VALUES ('BILLING_DAILY_RELEASE', DATE_SUB('$1', INTERVAL 1 DAY), 'SUCCESS', NOW(6), NULL, 0, 'ci', NOW(6), NOW(6));
INSERT INTO feed_visit_daily (business_date, member_id, lat_rounded, lng_rounded, created_at, updated_at)
VALUES ('$1', 30000001, 37.556, 126.922, NOW(6), NOW(6));"
}

echo "1. 시드를 $D0 로 넣고 행 수를 남긴다"
gen --date "$D0" | mysql
snapshot_counts

echo "2. 같은 날 시험한 뒤 되돌린다(rewind)"
touch_day "$D0"
truncate_empty
gen --date "$D0" --rewind | mysql
verify_counts

echo "3. 다시 시험하고 다음 날 창을 하루 밀어 되돌린다(rewind --slide 1)"
touch_day "$D0"
truncate_empty
gen --date "$D1" --rewind --slide 1 | mysql
verify_counts
state=$(mysql -N -e "SELECT CONCAT(seed_date, ' ', state) FROM lt_seed")
[ "$state" = "$D1 READY" ] || { echo "창을 민 뒤 시드 날과 상태가 '$D1 READY' 가 아니다: $state" >&2; exit 1; }

echo "rewind 시험을 통과했다"
