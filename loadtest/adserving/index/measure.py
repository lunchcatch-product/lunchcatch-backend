#!/usr/bin/env python3
"""로컬 Docker MySQL에서 고정 쿼리의 계획과 조회 결과를 수집한다."""
import argparse
import calendar
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time

TABLES = ('ad_candidate', 'feed_filter', 'feed_filter_category', 'feed_visit_daily',
          'impression_log', 'serve_log', 'swipe_log', 'wishlist')


def catalog(path=None):
    text = (path or Path(__file__).with_name('queries.sql')).read_text()
    parts = re.split(r'^-- query: ([a-z_][a-z0-9_]*) (read|plan)\s*$', text, flags=re.M)
    queries = {}
    for i in range(1, len(parts), 3):
        name, kind, sql = parts[i:i + 3]
        sql = sql.strip().removesuffix(';')
        if name in queries or ';' in sql:
            raise ValueError(f'쿼리가 중복되거나 여러 문장이다: {name}')
        if not sql.upper().startswith('SELECT ' if kind == 'read' else ('UPDATE ', 'DELETE ')):
            raise ValueError(f'허용하지 않는 쿼리다: {name}')
        queries[name] = (kind, sql)
    return queries


def positive(value):
    value = int(value)
    if value < 1:
        raise argparse.ArgumentTypeError('1 이상이어야 한다')
    return value


def parameters(args):
    day = args.business_date
    now = args.now or dt.datetime.combine(day, dt.time(23, 59, 59))
    month = day.year * 12 + day.month - 1 - 13
    year, m = divmod(month, 12)
    cutoff = day.replace(year=year, month=m + 1, day=min(day.day, calendar.monthrange(year, m + 1)[1]))
    return dict(day=day, from_day=day - dt.timedelta(days=29),
                visit_from=day - dt.timedelta(days=7), visit_to=day - dt.timedelta(days=1),
                dispatch_from=dt.datetime.combine(day - dt.timedelta(days=1), dt.time()),
                now=now, wish_cutoff=dt.datetime.combine(day - dt.timedelta(days=3), dt.time()),
                log_cutoff=cutoff, member=args.member_id, other_member=args.member_id + 1,
                campaign=args.campaign_id, serve_hex=args.serve_id,
                batch=args.batch, top_members=args.top_members)


def render(sql, values):
    def literal(match):
        value = values[match.group(1)]
        if isinstance(value, int):
            return str(value)
        return "'" + str(value).replace("'", "''") + "'"
    return re.sub(r':([a-z_]+)', literal, sql)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--list', action='store_true', help='DB에 접속하지 않고 대상 쿼리를 나열한다')
    parser.add_argument('--query-file', type=Path, help='실제 API에서 수집한 고정 SQL 목록을 사용한다')
    parser.add_argument('--container', default='lunchcatch-local-mysql-1')
    parser.add_argument('--database', default='lunchcatch')
    parser.add_argument('--user', default='root')
    parser.add_argument('--business-date', type=dt.date.fromisoformat)
    parser.add_argument('--now', type=dt.datetime.fromisoformat, help='KST 기준 시각을 모든 구성에서 고정한다')
    parser.add_argument('--member-id', type=positive, default=30000001)
    parser.add_argument('--campaign-id', type=positive, default=30000001)
    parser.add_argument('--serve-id', default='00000000000000000000000000000000', help='같은 회원의 실제 serve_id를 HEX 32자리로 준다')
    parser.add_argument('--batch', type=positive, default=1000)
    parser.add_argument('--top-members', type=positive, default=10)
    parser.add_argument('--repeat', type=positive, default=3)
    parser.add_argument('--query', action='append', help='지정하지 않으면 전체 쿼리를 측정한다')
    parser.add_argument('--inventory', action='store_true', help='측정 전에 과거 기록의 날짜별 행 수·분포도 수집한다')
    parser.add_argument('--plan-only', action='store_true', help='EXPLAIN만 실행한다')
    parser.add_argument('--cache-state', choices=('unspecified', 'repeated', 'after-restart'), default='unspecified')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    queries = catalog(args.query_file)
    if args.list:
        for name, (kind, _) in queries.items():
            print(f'{name}\t{kind}')
        return
    if not args.business_date or not args.output:
        parser.error('--business-date와 --output을 지정한다')
    if not re.fullmatch(r'[0-9a-fA-F]{32}', args.serve_id):
        parser.error('--serve-id는 HEX 32자리로 준다')
    if args.now and args.now.tzinfo:
        parser.error('--now는 시간대 표기 없이 KST 시각으로 준다')
    selected = args.query or list(queries)
    if set(selected) - queries.keys():
        parser.error('알 수 없는 쿼리: ' + ', '.join(sorted(set(selected) - queries.keys())))
    if 'MYSQL_PWD' not in os.environ:
        parser.error('로컬 DB 비밀번호를 환경변수 MYSQL_PWD로 제공한다')
    args.output.mkdir(parents=True, exist_ok=False)
    values = parameters(args)
    command = ['docker', 'exec', '-i', '-e', 'MYSQL_PWD', args.container, 'mysql',
               '--batch', '--binary-as-hex', '--default-character-set=utf8mb4', '-u', args.user, args.database]

    def mysql(sql, raw=False, dml_plan=False):
        # MySQL은 UPDATE·DELETE의 EXPLAIN도 읽기 전용 트랜잭션에서 거부한다. 그 경우에는 고정된 단일 EXPLAIN만 허용한다.
        if dml_plan and (not sql.startswith('EXPLAIN ') or sql.startswith('EXPLAIN ANALYZE ') or ';' in sql):
            raise ValueError('행 변경 쿼리는 단일 EXPLAIN만 허용한다')
        prefix = "SET SESSION time_zone = '+09:00';\n"
        if not dml_plan:
            prefix += 'START TRANSACTION READ ONLY;\n'
        result = subprocess.run(command + (['--raw'] if raw else []), input=prefix + sql + ';\nROLLBACK;',
                                text=True, capture_output=True, check=True)
        return result.stdout

    def save(name, value):
        (args.output / name).write_text(value)

    def counters():
        output = mysql("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_buffer_pool_reads', "
                       "'Innodb_buffer_pool_read_requests', 'Innodb_data_read', 'Innodb_data_written', "
                       "'Innodb_data_reads', 'Innodb_data_writes', 'Innodb_log_waits')")
        return {k: int(v) for k, v in (row.split('\t') for row in output.splitlines()[1:])}

    try:
        settings = mysql("SELECT VERSION() AS version, @@innodb_buffer_pool_size AS buffer_pool_bytes, "
                         "@@innodb_page_size AS page_bytes, @@innodb_change_buffering AS change_buffering, "
                         "@@performance_schema AS performance_schema, @@optimizer_switch AS optimizer_switch")
        save('settings.tsv', settings)
        save('docker.json', subprocess.check_output(['docker', 'inspect', '--format',
             '{{json .HostConfig}}', args.container], text=True))
        tables = ', '.join("'" + t + "'" for t in TABLES)
        save('index-sizes.tsv', mysql("SELECT table_name, index_name, stat_value AS pages, "
             "stat_value * @@innodb_page_size AS bytes FROM mysql.innodb_index_stats "
             f"WHERE database_name = DATABASE() AND table_name IN ({tables}) AND stat_name = 'size' "
             "ORDER BY table_name, index_name"))
        for table in TABLES:
            save(f'{table}.schema.tsv', mysql(f'SHOW CREATE TABLE {table}'))
        save('day-counts.tsv', mysql(' UNION ALL '.join(
            f"SELECT '{t}' AS table_name, COUNT(*) AS day_rows FROM {t} WHERE business_date = '{args.business_date}'"
            for t in ('serve_log', 'impression_log', 'swipe_log', 'feed_visit_daily', 'ad_candidate'))))
        if args.inventory:
            for table in ('serve_log', 'impression_log', 'swipe_log', 'feed_visit_daily'):
                save(table + '.dates.tsv', mysql(f'SELECT business_date, COUNT(*) AS rows_count, '
                     f'COUNT(DISTINCT member_id) AS members FROM {table} GROUP BY business_date ORDER BY business_date'))
            save('swipe-actions.tsv', mysql('SELECT business_date, action, COUNT(*) FROM swipe_log '
                 'GROUP BY business_date, action ORDER BY business_date, action'))
        manifest = dict(source_commit=subprocess.check_output(['git', '-C', str(Path(__file__).parent),
                       'rev-parse', 'HEAD'], text=True).strip(),
                        sql_sha256=hashlib.sha256((args.query_file or Path(__file__).with_name('queries.sql')).read_bytes()).hexdigest(),
                        tool_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                        container=args.container, database=args.database, repeat=args.repeat,
                        cache_state=args.cache_state, plan_only=args.plan_only, parameters=values,
                        queries=selected)
        save('manifest.json', json.dumps(manifest, ensure_ascii=False, indent=2, default=str))
        with (args.output / 'measurements.jsonl').open('w') as log:
            for name in selected:
                kind, template = queries[name]
                sql = render(template, values)
                save(name + '.sql', sql + ';\n')
                save(name + '.explain.tsv', mysql('EXPLAIN ' + sql, dml_plan=kind == 'plan'))
                if kind == 'plan' or args.plan_only:
                    continue
                for iteration in range(1, args.repeat + 1):
                    before = counters()
                    started = time.perf_counter()
                    plan = mysql('EXPLAIN ANALYZE ' + sql, raw=True)
                    client_seconds = time.perf_counter() - started
                    after = counters()
                    save(f'{name}.{iteration}.analyze.txt', plan)
                    log.write(json.dumps(dict(query=name, iteration=iteration, client_seconds=client_seconds,
                              global_counter_delta={k: after[k] - v for k, v in before.items()})) + '\n')
                    log.flush()
                result = mysql(sql).splitlines()
                # 순서를 정하지 않은 조회도 같은 행 집합이면 같은 해시가 되도록 정렬한다.
                canonical = '\n'.join(result[:1] + sorted(result[1:]))
                save(name + '.result.json', json.dumps(dict(rows=len(result) - 1,
                     sha256=hashlib.sha256(canonical.encode()).hexdigest())))
                print(f'{name}: {args.repeat}회 완료', flush=True)
        save('COMPLETE', '수집 완료. 환경과 데이터의 동일성, 계획, 결과 해시를 확인해 비교한다.\n')
    except (subprocess.CalledProcessError, OSError, UnicodeError) as error:
        save('FAILED', str(error) + '\n' + (getattr(error, 'stderr', '') or ''))
        raise SystemExit('측정 실패. 부분 출력은 비교에 쓰지 않고 FAILED를 확인한다.') from error


if __name__ == '__main__':
    main()
