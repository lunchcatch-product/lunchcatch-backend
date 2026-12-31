# shellcheck shell=bash
#
# 시드의 행 수를 남기고 되돌린 뒤 맞대는 함수다. run.sh 가 DB 를 부르는 셸(db_run, 원격 시드)에 글로 넣는다.
# CI 의 되돌리기 시험(check_rewind.sh)도 이 파일을 불러 같은 함수로 맞댄다(#182). mysql 은 부르는 쪽이 시험 DB 로 잇는다
#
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
