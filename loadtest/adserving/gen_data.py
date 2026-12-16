# 광고 서빙 부하 시험의 원천 데이터 SQL 을 만든다(#997). 그날 예약과 후보는 넣지 않고 00:00 묶음이 만든다.
#
#   python3 loadtest/adserving/gen_data.py --date 2026-10-27 > build/loadtest-adserving.sql
#
# 번호는 3,000만 대역(B = 30000000)이다. 다시 돌리면 그 대역의 행과 그날 배치 기록을 지우고 다시 넣는다.
# 부하 시험 DB 와 로컬에서만 쓴다. 공유 환경의 배치 기록을 지우므로 개발과 운영에 넣지 않는다.
import argparse
import random

B = 30_000_000
# 기본 세계의 가게가 모인 강남에서 10km 넘게 떨어진 홍대입구역이다. 피드가 시험 캠페인만 내려주게 한다
CENTER = (37.5563, 126.9220)
CATEGORIES = ['KOREAN', 'CHINESE', 'JAPANESE', 'WESTERN', 'BUNSIK', 'ASIAN', 'CAFE_DESSERT']
AGES = ['AGE_20S', 'AGE_30S', 'AGE_40S', 'AGE_50_PLUS']
ALL_AGES = ','.join(AGES)
DAYS = ['MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY']
CHUNK = 1000
# 지난 기록을 남기는 하루 활성 회원 수다. 시스템 설계 부록 A 의 1년 뒤 DAU 11,329명을 올림했다.
ACTIVE = 12_000

p = argparse.ArgumentParser()
p.add_argument('--date', required=True, help='측정하는 영업일(YYYY-MM-DD)')
p.add_argument('--members', type=int, default=5000)
p.add_argument('--stores', type=int, default=1000)
p.add_argument('--daily-budget', type=int, default=1_000_000, help='캠페인 하루 예산(포인트). 시험 중 예약액에 닿지 않게 크게 둔다')
p.add_argument('--seed', type=int, default=997)
p.add_argument('--area-km', type=float, default=0,
               help='회원과 가게를 흩을 정사각형의 한 변(km). 0 이면 회원은 중심 1km, 가게는 1.5km 안에 둔다(#1589)')
p.add_argument('--history-days', type=int, default=0, help='측정일 앞에 쌓아 둘 서빙, 노출, 스와이프 기록의 일수(#1589)')
p.add_argument('--history-rows', type=int, default=600_000, help='쌓아 둘 기록의 표마다 하루 행 수')
p.add_argument('--filter-percent', type=int, default=0,
               help='피드 필터를 저장한 회원의 비율(0 ~ 100). 0 이면 필터 표를 비워 둔다(#129)')
p.add_argument('--rewind', action='store_true',
               help='지난 기록을 그대로 두고 시험일 이후의 행만 지운 뒤 나머지 데이터를 다시 넣는다. 먼저 지난 기록을 넣은 DB 에만 쓴다')
p.add_argument('--shape', default='', help='지난 기록을 만든 값의 꼴. lt_seed 에 남겨 rewind 가 같은 시드 위인지 가린다')
args = p.parse_args()
# 번호 표(lt_seq)는 7자리까지만 만든다. 범위 밖의 값은 DB 를 바꾸기 전에 막는다.
# 회원과 가게의 번호는 시험 대역(1,000,000 개) 안에 둔다
if not 1 <= args.members <= 999_999 or not 1 <= args.stores <= 999_999:
    p.error('--members 와 --stores 는 1 이상 999,999 이하다')
if not 0 <= args.area_km < 1000:
    p.error('--area-km 는 0 이상 1000 미만이다')
if args.history_days < 0:
    p.error('--history-days 는 0 이상이다')
if not 0 <= args.filter_percent <= 100:
    p.error('--filter-percent 는 0 이상 100 이하다')
if args.history_days > 0 and not 1 <= args.history_rows <= 10_000_000:
    p.error('--history-rows 는 1 이상 10,000,000 이하다')
rnd = random.Random(args.seed)
out = []


def w(s):
    out.append(s)


def q(s):
    return 'NULL' if s is None else "'" + str(s).replace("'", "''") + "'"


def near(km):
    # 중심에서 km 안의 좌표다. 위도 1도는 약 111km, 경도 1도는 이 위도에서 약 88km 다
    return (CENTER[0] + rnd.uniform(-km, km) / 111, CENTER[1] + rnd.uniform(-km, km) / 88)


def rows(table, cols, values):
    for i in range(0, len(values), CHUNK):
        part = values[i:i + CHUNK]
        w(f'INSERT INTO {table} ({", ".join(cols)})\nVALUES\n'
          + ',\n'.join('    (' + ', '.join(v) + ')' for v in part) + ';\n')


owners = range(B + 1, B + args.stores + 1)
members = range(B + 1, B + args.members + 1)
at = "TIMESTAMP(DATE_SUB(@d, INTERVAL 30 DAY), '09:00:00')"

if args.rewind:
    # 지난 기록은 시드 날(lt_seed)보다 앞이고 시험이 쓴 행은 그날 이후다. 이 날짜로 시험이 쓴 행만 지운다
    history_delete = '''SET @cut = (SELECT seed_date FROM lt_seed);
DELETE FROM impression_log WHERE business_date >= @cut;
DELETE FROM swipe_log WHERE business_date >= @cut;
DELETE FROM serve_log WHERE business_date >= @cut;
DELETE FROM feed_visit_daily WHERE business_date >= @cut;
DELETE FROM wishlist WHERE created_at >= @cut;
'''
else:
    # 처음부터 넣는 시드는 지우기 전에 기준 표를 LOADING 으로 다시 만든다. 지우는 중이나 넣는 중에 끊겨도 표식이 없어지거나 READY 로 남지 않는다.
    # 지난 기록을 넣지 않는 시드(일수 0)는 앞 시드의 표식을 지운다. 남겨 두면 clean 이 지난 시드의 날짜를 쓴다
    history_delete = ('DROP TABLE IF EXISTS lt_seed, lt_seed_counts;\n' + (f"""CREATE TABLE lt_seed (seed_date DATE NOT NULL, shape VARCHAR(200) NOT NULL, state VARCHAR(8) NOT NULL);
INSERT INTO lt_seed VALUES (@d, {q(args.shape)}, 'LOADING');
""" if args.history_days > 0 else '')) + '''DELETE FROM impression_log WHERE member_id BETWEEN @lo AND @hi;
DELETE FROM swipe_log WHERE member_id BETWEEN @lo AND @hi;
DELETE FROM wishlist WHERE member_id BETWEEN @lo AND @hi;
DELETE FROM serve_log WHERE member_id BETWEEN @lo AND @hi;
DELETE FROM feed_visit_daily WHERE member_id BETWEEN @lo AND @hi;
'''

#
# 시드가 적재하는 모든 표의 보조 인덱스를 적재 앞에서 지우고, 모든 적재가 끝난 뒤 표마다 한 문장(ADD INDEX 여러 개)으로 만든다(#132).
# 행마다 흩어진 인덱스 페이지를 고치는 쓰기가 정렬해서 한 번에 쌓는 쓰기로 바뀐다. 인덱스 정의는 코드에 베끼지 않고 information_schema.STATISTICS 에서 읽는다.
# 유일 인덱스는 남긴다. 찜의 INSERT IGNORE 가 그 인덱스로 중복을 거른다. 외래 키의 첫 열 인덱스와 표현식 인덱스도 건드리지 않는다.
# 시드는 새로 만든 DB 에만 넣으므로 끊긴 시드를 되돌리는 길은 두지 않는다. rewind 는 지난 기록 표를 두고 기본 표만 다시 넣으므로 기본 표만 다룬다.
# READY 표시는 인덱스를 다 만든 뒤에 한다.
# 시드 동안 배치는 멈춘다(run.sh). 노출 릴레이가 impression_log 를 idx_imp_dispatch 로 계속 조회하므로 배치가 떠 있으면 그 인덱스를 지울 수 없다.
#
BASE_TABLES = ['member', 'member_profile', 'feed_filter', 'feed_filter_category', 'owner', 'store', 'store_business_hour',
               'store_image', 'store_menu', 'campaign', 'campaign_status_log', 'point_account', 'payment', 'point_ledger',
               'admin', 'batch_execution_log']
HISTORY_TABLES = ['serve_log', 'impression_log', 'swipe_log', 'wishlist', 'feed_visit_daily']
DEFER_TABLES = BASE_TABLES + (HISTORY_TABLES if args.history_days > 0 and not args.rewind else [])
RUN_SQL = 'PREPARE p FROM @sql;\nEXECUTE p;\nDEALLOCATE PREPARE p;\n'


def defer_alter(t, var, column_sql):
    return (f"SET @{var} = NULL;\n"
            f"SELECT GROUP_CONCAT({column_sql} SEPARATOR ', ') INTO @{var} FROM lt_defer_idx WHERE table_name = '{t}';\n"
            f"SET @sql = IF(@{var} IS NULL, 'DO 0', CONCAT('ALTER TABLE {t} ', @{var}, ', ALGORITHM=INPLACE'));\n" + RUN_SQL)


in_list = ', '.join(q(t) for t in DEFER_TABLES)
DEFER_START = f"""-- 보조 인덱스를 적재 뒤에 만들려고 지운다
DROP TABLE IF EXISTS lt_defer_idx;
CREATE TABLE lt_defer_idx (table_name VARCHAR(64) NOT NULL, index_name VARCHAR(64) NOT NULL, add_clause TEXT NOT NULL, PRIMARY KEY (table_name, index_name));
INSERT INTO lt_defer_idx
SELECT s.TABLE_NAME, s.INDEX_NAME,
       CONCAT('ADD INDEX `', s.INDEX_NAME, '` (',
              GROUP_CONCAT(CONCAT('`', s.COLUMN_NAME, '`', IF(s.SUB_PART IS NULL, '', CONCAT('(', s.SUB_PART, ')')), IF(s.COLLATION = 'D', ' DESC', ''))
                           ORDER BY s.SEQ_IN_INDEX SEPARATOR ', '), ')')
  FROM information_schema.STATISTICS s
 WHERE s.TABLE_SCHEMA = DATABASE() AND s.TABLE_NAME IN ({in_list}) AND s.NON_UNIQUE = 1 AND s.INDEX_TYPE = 'BTREE' AND s.INDEX_NAME <> 'PRIMARY'
   AND NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS x WHERE x.TABLE_SCHEMA = s.TABLE_SCHEMA AND x.TABLE_NAME = s.TABLE_NAME
                      AND x.INDEX_NAME = s.INDEX_NAME AND x.COLUMN_NAME IS NULL)
   AND NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS f JOIN information_schema.KEY_COLUMN_USAGE k
                      ON k.TABLE_SCHEMA = f.TABLE_SCHEMA AND k.TABLE_NAME = f.TABLE_NAME AND k.COLUMN_NAME = f.COLUMN_NAME AND k.REFERENCED_TABLE_NAME IS NOT NULL
                    WHERE f.TABLE_SCHEMA = s.TABLE_SCHEMA AND f.TABLE_NAME = s.TABLE_NAME AND f.INDEX_NAME = s.INDEX_NAME AND f.SEQ_IN_INDEX = 1)
 GROUP BY s.TABLE_NAME, s.INDEX_NAME;
""" + ''.join(defer_alter(t, 'drop', "CONCAT('DROP INDEX `', index_name, '`')") for t in DEFER_TABLES)
DEFER_END = ('SET SESSION unique_checks = 1;\nSET SESSION foreign_key_checks = 1;\n-- 보조 인덱스를 다시 만든다\n' + ''.join(defer_alter(t, 'add', 'add_clause') for t in DEFER_TABLES)
             + 'DROP TABLE lt_defer_idx;\n')

w(f'''-- 광고 서빙 부하 시험 원천 데이터(loadtest/adserving/gen_data.py 가 만든다)
SET @d = DATE('{args.date}');
SET @lo = {B + 1};
SET @hi = {B + 999_999};
-- 대량 적재 동안 외래 키와 유일 검사를 끈다(MySQL 8.4 매뉴얼 10.5.5). 끝에서 켠다. 찜은 INSERT IGNORE 가 유일 인덱스로 중복을 거르므로 그 구간만 켠다
SET SESSION foreign_key_checks = 0;
SET SESSION unique_checks = 0;

-- 1. 지우기
DELETE FROM deduction_result WHERE campaign_id BETWEEN @lo AND @hi;
{history_delete}DELETE FROM ad_candidate WHERE campaign_id BETWEEN @lo AND @hi;
DELETE FROM budget_daily_plan WHERE campaign_id BETWEEN @lo AND @hi;
DELETE FROM point_ledger WHERE owner_id BETWEEN @lo AND @hi;
DELETE FROM payment WHERE owner_id BETWEEN @lo AND @hi;
DELETE FROM point_account WHERE owner_id BETWEEN @lo AND @hi;
DELETE FROM store_campaign_summary WHERE store_id BETWEEN @lo AND @hi;
DELETE FROM campaign_status_log WHERE campaign_id BETWEEN @lo AND @hi;
DELETE FROM campaign WHERE campaign_id BETWEEN @lo AND @hi;
DELETE FROM store_audience WHERE store_id BETWEEN @lo AND @hi;
DELETE FROM store_menu WHERE store_id BETWEEN @lo AND @hi;
DELETE FROM store_image WHERE store_id BETWEEN @lo AND @hi;
DELETE FROM store_business_hour WHERE store_id BETWEEN @lo AND @hi;
DELETE FROM store WHERE store_id BETWEEN @lo AND @hi;
DELETE FROM owner WHERE owner_id BETWEEN @lo AND @hi;
DELETE FROM feed_filter_category WHERE member_id BETWEEN @lo AND @hi;
DELETE FROM feed_filter WHERE member_id BETWEEN @lo AND @hi;
DELETE FROM member_profile WHERE member_id BETWEEN @lo AND @hi;
DELETE FROM member WHERE member_id BETWEEN @lo AND @hi;

{DEFER_START}
-- 2. 회원 {args.members}명(온보딩을 마쳤고 중심 1km 안에 산다)
''')

rows('member', ['member_id', 'provider_user_id', 'nickname', 'status', 'last_login_at', 'created_at', 'updated_at',
                'withdrawn_at', 'notification_opt_in', 'location_opt_in', 'location_opt_in_at', 'suspended_at',
                'suspended_until', 'suspension_reason'],
     [[str(m), q(f'loadtest-{m}'), q(f'부하{m - B}'), "'ACTIVE'", at, at, at, 'NULL', '1', '1', at, 'NULL', 'NULL', 'NULL']
      for m in members])
profiles = []
for m in members:
    lat, lng = near(args.area_km / 2 if args.area_km else 1.0)
    profiles.append([str(m), str(m), q(['MALE', 'FEMALE'][m % 2]), q(AGES[m % 4]), "'회사'", q(f'서울 마포구 부하로 {m - B}'),
                     f'{lat:.7f}', f'{lng:.7f}', at, at, at])
rows('member_profile', ['member_profile_id', 'member_id', 'gender', 'age_group', 'location_nickname', 'road_address',
                        'latitude', 'longitude', 'onboarding_completed_at', 'created_at', 'updated_at'], profiles)

# 피드 필터를 저장한 회원이다(#129). 회원 순번 i 의 i % 100 이 비율보다 작으면 저장한 회원이고, (i // 100) % 3 으로 셋으로 가른다.
# 0 은 거리순만, 1 은 할인율순만, 2 는 정렬을 번갈아 두고 업종 1 ~ 3개를 고른다. 업종은 시드 가게가 쓰는 7개를 돌려 가며 고른다.
# 난수를 쓰지 않아 뒤의 가게와 캠페인 좌표가 필터 유무와 상관없이 같다
filters, filter_categories, picked = [], [], 0
for i, m in enumerate(members):
    if i % 100 >= args.filter_percent:
        continue
    kind = (i // 100) % 3
    if kind < 2:
        filters.append([str(m), q(['DISTANCE', 'DISCOUNT_RATE'][kind]), at, at])
        continue
    filters.append([str(m), q(['DISTANCE', 'DISCOUNT_RATE'][picked % 2]), at, at])
    for k in range(1 + picked % 3):
        filter_categories.append([str(m), q(CATEGORIES[(picked + k) % len(CATEGORIES)]), at, at])
    picked += 1
if filters:
    w(f'\n-- 2-1. 피드 필터를 저장한 회원 {len(filters)}명, 업종 {len(filter_categories)}행(feed_filter_category 가 feed_filter 를 참조하므로 feed_filter 를 먼저 넣는다)\n')
    rows('feed_filter', ['member_id', 'sort_type', 'created_at', 'updated_at'], filters)
    rows('feed_filter_category', ['member_id', 'category_code', 'created_at', 'updated_at'], filter_categories)

w(f'\n-- 3. 점주와 가게 {args.stores}개(중심 1.5km 안, 확정, 로고 하나, 메뉴 하나, 휴무 없음)\n')
rows('owner', ['owner_id', 'email', 'password_hash', 'role', 'status', 'tutorial_viewed', 'suspended_at', 'suspension_reason',
               'withdrawn_at', 'last_login_at', 'created_at', 'updated_at'],
     [[str(o), q(f'loadtest-{o}@lunchcatch.test'), "'loadtest'", "'OWNER'", "'ACTIVE'", '1', 'NULL', 'NULL', 'NULL', 'NULL',
       at, at] for o in owners])
stores = []
for o in owners:
    lat, lng = near(args.area_km / 2 if args.area_km else 1.5)
    stores.append([str(o), str(o), q(f'부하가게{o - B}'), q(CATEGORIES[o % len(CATEGORIES)]), q(f'부하대표{o - B}'),
                   q(f'02-000-{(o - B) % 10000:04d}'), q(f'서울 마포구 부하대로 {o - B}'), f'{lat:.7f}', f'{lng:.7f}',
                   q(f'loadtest-{o}'), q(f'{(o - B) % 10**10:010d}'), "'VERIFIED'", at, '1', at, at, at])
rows('store', ['store_id', 'owner_id', 'name', 'category_code', 'representative_name', 'phone', 'road_address', 'latitude',
               'longitude', 'kakao_place_id', 'business_registration_number', 'business_verification_status',
               'business_verified_at', 'finalized', 'finalized_at', 'created_at', 'updated_at'], stores)
rows('store_business_hour', ['store_business_hour_id', 'store_id', 'day_of_week', 'open_time', 'close_time', 'closed',
                             'break_start_time', 'break_end_time', 'last_order_time', 'created_at', 'updated_at'],
     [[str(B + (o - B) * 10 + i), str(o), q(day), "'00:00'", "'23:59'", '0', 'NULL', 'NULL', 'NULL', at, at]
      for o in owners for i, day in enumerate(DAYS, 1)])
rows('store_image', ['store_image_id', 'store_id', 'upload_id', 'image_type', 'object_key', 'original_filename',
                     'content_type', 'file_size', 'width', 'height', 'sort_order', 'upload_status', 'verified_at',
                     'created_at', 'updated_at'],
     [[str(o), str(o), q(f'0000000f-0000-4000-8000-{o:012x}'), "'LOGO'", q(f'loadtest/stores/{o}/logo.jpg'), "'logo.jpg'",
       "'image/jpeg'", '180000', '800', '800', 'NULL', "'VERIFIED'", at, at, at] for o in owners])
rows('store_menu', ['store_menu_id', 'store_id', 'name', 'price', 'description', 'sort_order', 'created_at', 'updated_at'],
     [[str(o), str(o), q(f'부하메뉴{o - B}'), '9000', "'부하 시험 메뉴'", '1', at, at] for o in owners])

w('\n-- 4. 캠페인(가게마다 하나, 어제 시작해 진행 중, 전 연령과 성별, 반경 3000, 쿠폰 수량 10. 00:00 묶음이 수량만큼 쿠폰 재고 행을 만들고 시나리오는 쿠폰을 발급하지 않아 작게 둔다)\n')
start = "DATE_SUB(@d, INTERVAL 1 DAY)"
changed = f"TIMESTAMP({start}, '00:00:00')"
rows('campaign', ['campaign_id', 'owner_id', 'store_id', 'status', 'status_changed_at', 'paused_reason', 'discount_target_type',
                  'discount_type', 'discount_value', 'target_menu_id', 'issue_quantity', 'usable_start_time', 'usable_end_time',
                  'min_order_amount', 'notice', 'target_radius', 'target_gender', 'target_age_groups', 'daily_budget',
                  'pending_daily_budget', 'start_date', 'end_date', 'created_at', 'updated_at'],
     [[str(o), str(o), str(o), "'ACTIVE'", changed, 'NULL', "'ALL'", "'AMOUNT'", str(1000 + (o % 5) * 500), 'NULL', '10',
       "'11:30:00'", "'15:00:00'", 'NULL', 'NULL', '3000', "'ALL'", q(ALL_AGES), str(args.daily_budget), 'NULL', start,
       'DATE_ADD(@d, INTERVAL 30 DAY)', at, changed] for o in owners])
rows('campaign_status_log', ['campaign_status_log_id', 'campaign_id', 'from_status', 'to_status', 'actor_type', 'reason',
                             'created_at', 'updated_at'],
     [[str(o), str(o), "'SCHEDULED'", "'ACTIVE'", "'SYSTEM'", 'NULL', changed, changed] for o in owners])

w('\n-- 5. 정산(포인트 계정과 승인된 충전 하나. 00:00 묶음이 그날 하루 예산을 예약한다)\n')
charge = args.daily_budget * 40
rows('point_account', ['point_account_id', 'owner_id', 'created_at', 'updated_at'], [[str(o), str(o), at, at] for o in owners])
rows('payment', ['payment_id', 'owner_id', 'order_id', 'pg_tid', 'amount', 'status', 'failure_reason', 'pg_cancel_id',
                 'approved_at', 'canceled_at', 'created_at', 'updated_at'],
     [[str(o), str(o), q(f'loadtest-order-{o}'), q(f'loadtest_tgen_{o}'), str(charge), "'APPROVED'", 'NULL', 'NULL', at, 'NULL',
       at, at] for o in owners])
rows('point_ledger', ['point_ledger_id', 'owner_id', 'campaign_id', 'serve_id', 'payment_id', 'refund_request_id', 'business_date',
                      'adjust_target_date', 'entry_type', 'source', 'amount', 'reason', 'idempotency_key', 'created_at',
                      'updated_at'],
     [[str(o), str(o), 'NULL', 'NULL', str(o), 'NULL', 'NULL', 'NULL', "'CHARGE'", "'REALTIME'",
       str(charge), 'NULL', 'NULL', at, at] for o in owners])

w(f'''
-- 6. 재실행 API 를 부를 관리자(B + 1). 감사 로그가 이 관리자를 남긴다
INSERT INTO admin (admin_id, login_id, password_hash, name, role, status, deleted_at, created_at, updated_at)
SELECT {B + 1}, 'loadtest-admin', 'loadtest', '부하관리자', 'SUPER_ADMIN', 'ACTIVE', NULL, {at}, {at}
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM admin WHERE admin_id = {B + 1});
''')

w('''
/*
 * 7. 그날 00:00 묶음을 실패로 둔다.
 * run.sh 가 관리자 재실행 API 로 이 묶음을 다시 돌려 예약, 활성화, 당일 광고 후보 적재를 만든다.
 * 그날 배치 기록을 지우고 넣는 것을 한 트랜잭션으로 한다. 묶음의 행이 비면 배치 서버가 시작하지 못한 묶음으로 보고 돈다(#1516).
 * 묶음은 전날 날짜로도 행을 남긴다(BILLING_DAILY_RELEASE). 전날 행도 함께 지운다. 남기면 rewind 의 행 수 대조가 1 에서 2 로 어긋나 전체 재생성으로 떨어진다(#132).
 */
START TRANSACTION;
DELETE FROM batch_execution_log WHERE business_date >= DATE_SUB(@d, INTERVAL 1 DAY);
INSERT INTO batch_execution_log (job_name, business_date, status, finished_at, failure_reason, processed_count, owner_id,
                                 created_at, updated_at)
VALUES ('DAILY_0000', @d, 'FAILED', NOW(6), 'loadtest: 재실행으로 돌린다', NULL, 'loadtest', NOW(6), NOW(6));
COMMIT;
''')

if args.history_days > 0 and not args.rewind:
    #
    # 8. 측정일 앞의 서빙, 노출, 스와이프 기록(#1589). 표가 버퍼 풀보다 커진 상태에서 재려고 쌓는다.
    # 수가 커서 SQL 글로 만들지 않고 번호 표(lt_seq)로 MySQL 이 행을 만든다.
    # 하루치를 10:00 부터 4시간에 고르게 펴고 serve_id 앞 6바이트를 그 시각(밀리초)으로 둔다. 운영의 UUIDv7 처럼 시간 순으로 쌓인다.
    # 노출은 이미 정산에 넘긴 것으로 둔다. 비워 두면 릴레이가 지난 노출을 넘기려 들어 측정이 틀어진다.
    # 하루에 ACTIVE 명이 기록을 남긴다. 하루 60만 행이면 한 명이 50행(피드 5번, 카드 10장)이다. 활성 회원은 날마다 ACTIVE 명씩 밀려 회원 전체를 돈다.
    # 찜은 카드의 30%(시스템 설계 부록 B 의 #4)이고, 찜은 찜 목록에도 행으로 둔다. 접속 위치는 보관하는 7일치만 둔다.
    #
    n_rows = args.history_rows
    step_ms = 4 * 3600 * 1000 // n_rows
    cats = ', '.join(q(c) for c in CATEGORIES)
    w(f'''
-- 8. 지난 기록 {args.history_days}일, 표마다 하루 {n_rows}행
DROP TABLE IF EXISTS lt_digit, lt_seq;
CREATE TABLE lt_digit (d INT PRIMARY KEY);
INSERT INTO lt_digit VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9);
CREATE TABLE lt_seq (n INT PRIMARY KEY);
INSERT INTO lt_seq
SELECT a.d + 10 * b.d + 100 * c.d + 1000 * e.d + 10000 * f.d + 100000 * g.d + 1000000 * h.d
FROM lt_digit a, lt_digit b, lt_digit c, lt_digit e, lt_digit f, lt_digit g, lt_digit h
WHERE a.d + 10 * b.d + 100 * c.d + 1000 * e.d + 10000 * f.d + 100000 * g.d + 1000000 * h.d < {n_rows};
''')
    # 카드 열 장이 피드 하나다. 피드의 회원은 ACTIVE 명 사이를 돌고 날마다 ACTIVE 명씩 밀린다. 캠페인은 피드마다 다른 자리에서 시작해 한 피드의 카드가 서로 다르다
    cols = (f"n, DATE_SUB(@d, INTERVAL @k DAY) AS bd, "
            f"TIMESTAMP(DATE_SUB(@d, INTERVAL @k DAY), '10:00:00') + INTERVAL n * {step_ms} * 1000 MICROSECOND AS t, "
            f"UNHEX(CONCAT(LPAD(HEX(@t0 + n * {step_ms}), 12, '0'), LPAD(HEX(@k), 4, '0'), LPAD(HEX(n), 16, '0'))) AS sid, "
            f"UNHEX(CONCAT(LPAD(HEX(@t0 + (n DIV 10) * 10 * {step_ms}), 12, '0'), LPAD(HEX(@k), 4, '0'), 'f', LPAD(HEX(n DIV 10), 15, '0'))) AS fid, "
            f"{B + 1} + (((n DIV 10) % {ACTIVE}) + @k * {ACTIVE}) % {args.members} AS mid, "
            f"{B + 1} + (n + 137 * (n DIV 10)) % {args.stores} AS cid")
    chunk = 100_000
    for k in range(args.history_days, 0, -1):
        w(f"SET @k = {k};\nSET @t0 = UNIX_TIMESTAMP(TIMESTAMP(DATE_SUB(@d, INTERVAL @k DAY), '10:00:00')) * 1000;\n")
        for lo in range(0, n_rows, chunk):
            src = f'(SELECT {cols} FROM lt_seq WHERE n BETWEEN {lo} AND {min(lo + chunk, n_rows) - 1}) s'
            w(f'''INSERT INTO serve_log (serve_id, business_date, feed_id, member_id, campaign_id, store_id, slot_type, slot_position,
                       served_at, created_at, updated_at)
SELECT sid, bd, fid, mid, cid, cid, IF(n % 2 = 0, 'ALLOCATION', 'RELEVANCE'), n % 10 + 1, t, t, t FROM {src};
INSERT INTO impression_log (serve_id, member_id, business_date, campaign_id, store_id, slot_type, slot_position, displayed_at,
                            lat_rounded, lng_rounded, validity, invalid_reason, sold_out, viewed_ms, created_at, updated_at,
                            dispatched_at, dispatch_attempts)
SELECT sid, mid, bd, cid, cid, IF(n % 2 = 0, 'ALLOCATION', 'RELEVANCE'), n % 10 + 1, t, {CENTER[0]:.3f}, {CENTER[1]:.3f},
       'VALID', NULL, 0, 1500, t + INTERVAL 1 SECOND, t + INTERVAL 1 SECOND, t + INTERVAL 2 SECOND, 0 FROM {src};
INSERT INTO swipe_log (serve_id, member_id, business_date, campaign_id, category_code, action, occurred_at, created_at, updated_at)
SELECT sid, mid, bd, cid, ELT(cid % {len(CATEGORIES)} + 1, {cats}), IF(((n DIV 10) + n) % 10 < 3, 'WISH', 'PASS'),
       t + INTERVAL 3 SECOND, t + INTERVAL 3 SECOND, t + INTERVAL 3 SECOND FROM {src};
SET SESSION unique_checks = 1;
INSERT IGNORE INTO wishlist (member_id, campaign_id, store_id, serve_id, created_at, updated_at)
SELECT mid, cid, cid, sid, t + INTERVAL 3 SECOND, t + INTERVAL 3 SECOND FROM {src} WHERE ((n DIV 10) + n) % 10 < 3;
SET SESSION unique_checks = 0;
''')
        if k <= 7:
            half = args.area_km / 2 if args.area_km else 1.0
            w(f'''INSERT INTO feed_visit_daily (business_date, member_id, lat_rounded, lng_rounded, created_at, updated_at)
SELECT bd, mid, ROUND({CENTER[0]} + (MOD(mid * 7919, 10007) / 10007 - 0.5) * 2 * {half} / 111, 3),
       ROUND({CENTER[1]} + (MOD(mid * 104729, 10009) / 10009 - 0.5) * 2 * {half} / 88, 3), t, t
  FROM (SELECT DATE_SUB(@d, INTERVAL @k DAY) AS bd, {B + 1} + (n + @k * {ACTIVE}) % {args.members} AS mid,
               TIMESTAMP(DATE_SUB(@d, INTERVAL @k DAY), '10:00:00') + INTERVAL n SECOND AS t
          FROM lt_seq WHERE n < {min(ACTIVE, args.members)}) s;
''')
    w(DEFER_END)
    w('DROP TABLE lt_digit, lt_seq;\n')
    # 지난 기록을 넣은 날과 꼴이다. rewind 가 이 날짜 이후의 행만 시험이 쓴 것으로 보고 지운다
    w("UPDATE lt_seed SET state = 'READY';\n")
else:
    w(DEFER_END)

print('\n'.join(out))
