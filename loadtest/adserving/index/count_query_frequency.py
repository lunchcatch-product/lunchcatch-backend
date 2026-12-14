#!/usr/bin/env python3
"""SQL 로그와같은 실행 구간의 행 수 차이로 찜 업종 읽기·신규 스와이프 쓰기를 센다."""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import re
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--app-container', required=True)
    parser.add_argument('--db-container', required=True)
    parser.add_argument('--database', required=True)
    parser.add_argument('--business-date', type=dt.date.fromisoformat, required=True)
    parser.add_argument('--member-base', type=int, required=True)
    parser.add_argument('--members', type=int, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('command', nargs=argparse.REMAINDER, help='같은 구간에서 실행할 부하 명령을 -- 뒤에 준다')
    a = parser.parse_args()
    command = a.command[1:] if a.command[:1] == ['--'] else a.command
    if not command or a.members < 1 or a.member_base < 1 or not re.fullmatch(r'[A-Za-z0-9_]*indexbench', a.database):
        parser.error('전용 indexbench DB, 유효한 회원 대역과 실행 명령이 필요하다')
    if 'MYSQL_PWD' not in os.environ:
        parser.error('MYSQL_PWD가 필요하다')
    a.output.mkdir(parents=True, exist_ok=False)

    def counts():
        query = (f"SELECT action,COUNT(*) FROM swipe_log WHERE business_date='{a.business_date}' "
                 f"AND member_id BETWEEN {a.member_base} AND {a.member_base+a.members-1} GROUP BY action;")
        raw = subprocess.check_output(['docker', 'exec', '-e', 'MYSQL_PWD', a.db_container, 'mysql', '-uroot',
                                       '--batch', '--skip-column-names', a.database, '-e', query], text=True)
        return {row.split('\t')[0]: int(row.split('\t')[1]) for row in raw.splitlines()}

    def clock():
        return dt.datetime.now(dt.timezone.utc).isoformat()

    try:
        before = counts()
        start = clock()
        (a.output / 'before.json').write_text(json.dumps(before))
        # 출력은 파일에 남긴다. 명령에 주입한 자격 증명이나 환경 변수는 메타데이터에 기록하지 않는다.
        with (a.output / 'load.log').open('w') as log:
            result = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT)
        end = clock()
        after = counts()
        logs = subprocess.check_output(['docker', 'logs', '--since', start, '--until', end, a.app_container],
                                       text=True, stderr=subprocess.STDOUT)
        matches, sql_logging_seen, query_errors = [], False, 0
        for line in logs.splitlines():
            try:
                item = json.loads(line)
            except ValueError:
                continue
            logger = item.get('logger_name', '')
            message = ' '.join(item.get('message', '').lower().split())
            if logger == 'org.hibernate.SQL':
                sql_logging_seen = True
                if re.search(r'\bfrom swipe_log\b', message) and 'group by' in message and 'category_code' in message:
                    matches.append(item)
            if item.get('level') == 'ERROR':
                query_errors += 1
        if not sql_logging_seen:
            raise ValueError('SQL DEBUG 로그가 없다. 읽기 0회로 판정하지 않는다')
        inserted = {action: after.get(action, 0)-before.get(action, 0) for action in ('WISH', 'PASS')}
        if any(n < 0 for n in inserted.values()):
            raise ValueError('측정 중 삭제 또는 초기화가 있었다')
        writes = sum(inserted.values())
        summary = dict(start=start, end=end, load_exit_code=result.returncode,
                       category_query_executions=len(matches), inserted=inserted,
                       inserted_total=writes, reads_per_new_swipe=len(matches)/writes if writes else None,
                       app_error_logs=query_errors, before=before, after=after,
                       limitation='전체 실행 구간의 SQL 실행 시도와 순증 행 수다. 동시 외부 쓰기·삭제 없이 실행하며 유지 구간 전용 비율이나 운영 비율이 아니다')
        (a.output / 'category-queries.json').write_text(json.dumps(matches, ensure_ascii=False, indent=2))
        (a.output / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2))
        (a.output / 'COMPLETE').write_text('부하 종료 코드와 오류·실패 요청을 함께 확인한다.\n')
        (a.output / ('VALID' if result.returncode == 0 and query_errors == 0 else 'INVALID')).write_text('부하 종료 코드와 앱 오류를 기준으로 구분한다.\n')
        print(json.dumps(summary, ensure_ascii=False), flush=True)
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        (a.output / 'FAILED').write_text(str(exc))
        raise


if __name__ == '__main__':
    main()
