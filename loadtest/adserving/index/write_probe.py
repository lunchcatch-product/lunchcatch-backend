#!/usr/bin/env python3
"""별도 로컬 indexbench DB에서 스와이프 삽입·만료 삭제와 커밋 비용을 비교한다."""
import argparse
import calendar
import datetime as dt
import hashlib
import json
import math
import os
from pathlib import Path
import re
import subprocess
import time


def positive(value):
    value = int(value)
    if value < 1:
        raise argparse.ArgumentTypeError('1 이상이어야 한다')
    return value


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--container', required=True)
    p.add_argument('--database', required=True)
    p.add_argument('--day', type=dt.date.fromisoformat, required=True)
    p.add_argument('--rows', type=positive, default=5000)
    p.add_argument('--delete-rows', type=positive, default=1000)
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--allow-writes', action='store_true')
    a = p.parse_args()
    if not a.allow_writes or not re.fullmatch(r'[A-Za-z0-9_]*indexbench', a.database):
        p.error('별도 indexbench DB와 --allow-writes가 필요하다')
    if 'MYSQL_PWD' not in os.environ:
        p.error('MYSQL_PWD를 제공한다')
    a.output.mkdir(parents=True, exist_ok=False)
    cmd = ['docker', 'exec', '-i', '-e', 'MYSQL_PWD', a.container, 'mysql', '-uroot',
           '--batch', '--skip-column-names', '--default-character-set=utf8mb4', a.database]

    def sql(text):
        return subprocess.run(cmd, input="SET time_zone='+09:00';\n" + text,
                              text=True, capture_output=True, check=True).stdout

    month = a.day.year * 12 + a.day.month - 1 - 13
    year, m = divmod(month, 12)
    cutoff = a.day.replace(year=year, month=m + 1, day=min(a.day.day, calendar.monthrange(year, m + 1)[1]))
    expired = cutoff - dt.timedelta(days=1)
    categories = ('KOREAN', 'CHINESE', 'JAPANESE', 'WESTERN', 'BUNSIK', 'ASIAN', 'CAFE_DESSERT')

    def insert(i, day):
        # UUIDv7의 시각·버전·variant를 고정하고 뒤의 값만 바꿔 같은 입력을 반복한다.
        stamp = int(dt.datetime.combine(day, dt.time(12), tzinfo=dt.timezone(dt.timedelta(hours=9))).timestamp() * 1000) + i
        sid = (stamp << 80) | (7 << 76) | (2 << 62) | i
        member = 30000001 + (i * 7919) % 12000
        campaign = 30000001 + (i + 137 * (i // 10)) % 10000
        category = categories[campaign % len(categories)]
        action = 'WISH' if i % 10 < 3 else 'PASS'
        return ("INSERT IGNORE INTO swipe_log (serve_id,member_id,business_date,campaign_id,category_code,action,"
                "occurred_at,created_at,updated_at) VALUES ("
                f"UNHEX('{sid:032x}'),{member},'{day}',{campaign},'{category}','{action}',"
                f"'{day} 12:00:00','{day} 12:00:00','{day} 12:00:00');")

    try:
        present = sql(f"SELECT COUNT(*) FROM swipe_log WHERE business_date = '{a.day}' OR business_date < '{cutoff}';")
        if present.strip() != '0':
            raise ValueError('삽입일 또는 삭제 범위에 기존 행이 있다. 같은 초기 스냅샷으로 복원해야 한다')
        inserts = [insert(i, a.day) for i in range(a.rows)]
        (a.output / 'insert-input.sql').write_text('\n'.join(inserts) + '\n')
        workload = []
        for i, statement in enumerate(inserts):
            workload += ['START TRANSACTION;', 'SET @started=NOW(6);', statement,
                         'SET @affected=ROW_COUNT();', 'COMMIT;',
                         f"SELECT 'insert',{i},@affected,TIMESTAMPDIFF(MICROSECOND,@started,NOW(6));"]
        started = time.perf_counter()
        results = sql('\n'.join(workload))
        elapsed = time.perf_counter() - started
        (a.output / 'insert-results.tsv').write_text(results)
        rows = [line.split('\t') for line in results.splitlines()]
        if len(rows) != a.rows or any(row[2] != '1' for row in rows):
            raise ValueError('삽입 행 수가 입력과 다르다')
        # 만료 대상은 모든 구성에서 같은 행으로 별도 준비하고 준비 시간은 삭제 측정에서 뺀다.
        sql('\n'.join(insert(i, expired) for i in range(a.delete_rows)))
        deleted = sql(f"START TRANSACTION; SET @started=NOW(6); "
                      f"DELETE FROM swipe_log WHERE business_date < '{cutoff}' LIMIT {a.delete_rows}; "
                      "SET @affected=ROW_COUNT(); COMMIT; "
                      "SELECT @affected,TIMESTAMPDIFF(MICROSECOND,@started,NOW(6));")
        (a.output / 'delete-results.tsv').write_text(deleted)
        if int(deleted.split('\t')[0]) != a.delete_rows:
            raise ValueError('삭제 행 수가 준비한 행 수와 다르다')
        values = sorted(int(row[3]) for row in rows)
        summary = dict(insert_rows=a.rows, client_total_seconds=elapsed,
                       insert_microseconds={str(q): values[max(0, math.ceil(len(values) * q) - 1)] for q in (0.5, 0.95, 0.99)},
                       delete_rows=a.delete_rows, delete_microseconds=int(deleted.strip().split('\t')[1]),
                       input_sha256=hashlib.sha256(('\n'.join(inserts) + '\n').encode()).hexdigest(),
                       day=str(a.day), container=a.container, database=a.database,
                       limitation='계측용 SET/SELECT와 COMMIT을 포함한 로컬 DB 경과 시간이며 API p99가 아니다')
        (a.output / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2))
        (a.output / 'COMPLETE').write_text('삽입 행은 남아 있다. 다음 구성 전에 초기 스냅샷으로 복원한다.\n')
        print(json.dumps(summary, ensure_ascii=False), flush=True)
    except (subprocess.CalledProcessError, OSError, ValueError) as e:
        (a.output / 'FAILED').write_text(str(e) + '\n' + (getattr(e, 'stderr', '') or ''))
        raise SystemExit('쓰기 비교 실패. 부분 변경 상태에서 재측정하지 말고 초기 스냅샷으로 복원한다.') from e


if __name__ == '__main__':
    main()
