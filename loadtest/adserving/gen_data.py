# 광고 서빙 부하 시험의 원천 데이터 SQL 을 만든다(#997). 그날 예약과 후보는 넣지 않고 00:00 묶음이 만든다.
#
#   python3 loadtest/adserving/gen_data.py --date 2026-10-27 > build/loadtest-adserving.sql
#
# 번호는 3,000만 대역(B = 30000000)이다. 다시 돌리면 그 대역의 행과 그날 배치 기록을 지우고 다시 넣는다.
# 부하 시험 DB 와 로컬에서만 쓴다. 공유 환경의 배치 기록을 지우므로 개발과 운영에 넣지 않는다.
import argparse
import random

# 지난 기록과 그 기록이 가리키는 번호는 gen_history.py 가 갖는다. rewind 가 두는 행이라 시드 꼴의 해시를 그 파일에만 건다(#182)
from gen_history import B, CATEGORIES, CENTER, history

AGES = ['AGE_20S', 'AGE_30S', 'AGE_40S', 'AGE_50_PLUS']
ALL_AGES = ','.join(AGES)
DAYS = ['MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY']
CHUNK = 1000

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
p.add_argument('--slide', type=int, default=0,
               help='--rewind 와 함께 쓴다. 지난 기록의 창을 이 일수만큼 앞으로 민다. 가장 오래된 날의 행을 지우고 새로 지난 날의 행을 넣어 시드 날짜를 오늘로 옮긴다. 스냅샷을 만든 날과 복원한 날이 다를 때 쓴다')
p.add_argument('--target-mix', action='store_true',
               help='캠페인의 반경, 성별, 연령을 섞는다. 없으면 모두 반경 3000, 전 성별, 전 연령이다(#230)')
p.add_argument('--no-dispatch', action='store_true',
               help='노출 로그에 dispatched_at 과 dispatch_attempts 를 넣지 않는다. 그 열이 생기기 전의 스키마(서빙 마이그레이션 V7 이하, 노출 수집 v1)에 지난 기록을 넣을 때 쓴다')
p.add_argument('--shape', default='', help='지난 기록을 만든 값의 꼴. lt_seed 에 남겨 rewind 가 같은 시드 위인지 가린다')
args = p.parse_args()
DISPATCH_COLS = '' if args.no_dispatch else ',\n                            dispatched_at, dispatch_attempts'
DISPATCH_VALS = '' if args.no_dispatch else ', t + INTERVAL 2 SECOND, 0'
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
if args.slide and not (args.rewind and 1 <= args.slide <= args.history_days):
    p.error('--slide 는 --rewind 와 함께 쓰고 1 이상 --history-days 이하다')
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
    if args.slide:
        #
        # 창을 미는 중에 끊기면 지난 기록의 날이 모자라거나 겹친다. 끝날 때까지 READY 가 아니게 두어 다음 reset 이 이 시드를 쓰지 않게 한다.
        # 밀기 전 창은 새 시드 날 기준으로 history_days + 1 일 전부터 history_days + slide 일 전까지다. 그 날의 행을 하루씩 지워 한 번의 지우기를 작게 둔다.
        #
        history_delete += "UPDATE lt_seed SET state = 'LOADING';\n"
        for k in range(args.history_days + args.slide, args.history_days, -1):
            for table in ('impression_log', 'swipe_log', 'serve_log'):
                history_delete += f"DELETE FROM {table} WHERE business_date = DATE_SUB(@d, INTERVAL {k} DAY);\n"
        history_delete += (f"DELETE FROM wishlist WHERE created_at < DATE_SUB(@d, INTERVAL {args.history_days} DAY);\n"
                           f"DELETE FROM feed_visit_daily WHERE business_date < DATE_SUB(@d, INTERVAL {min(7, args.history_days)} DAY);\n")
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

w(f'''-- 광고 서빙 부하 시험 원천 데이터(loadtest/adserving/gen_data.py 가 만든다)
SET @d = DATE('{args.date}');
SET @lo = {B + 1};
SET @hi = {B + 999_999};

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

w('\n-- 4. 캠페인(가게마다 하나, 어제 시작해 진행 중, 쿠폰 수량 10. 00:00 묶음이 수량만큼 쿠폰 재고 행을 만들고 시나리오는 쿠폰을 발급하지 않아 작게 둔다)\n')


#
# --target-mix 면 반경을 500 25%, 1000 40%, 2000 20%, 3000 15% 로 섞는다. 기본값 1000 을 가장 많이 고른다고 본다.
# 성별은 전체 70%, 남 15%, 여 15% 이고, 연령은 전체 60%, 나머지는 붙은 두 연령대다. 실제 분포 자료가 없어 정한 가정이다(#230).
# 위치를 흩는 rnd 와 따로 두어 섞어도 가게와 회원의 자리가 바뀌지 않는다
#
def target(mix):
    if not args.target_mix:
        return '3000', "'ALL'", q(ALL_AGES)
    radius = mix.choices(['500', '1000', '2000', '3000'], [25, 40, 20, 15])[0]
    gender = mix.choices(['ALL', 'MALE', 'FEMALE'], [70, 15, 15])[0]
    if mix.random() < 0.6:
        ages = ALL_AGES
    else:
        i = mix.randrange(len(AGES) - 1)
        ages = ','.join(AGES[i:i + 2])
    return radius, q(gender), q(ages)


mix = random.Random(args.seed + 1)
targets = {o: target(mix) for o in owners}

start = "DATE_SUB(@d, INTERVAL 1 DAY)"
changed = f"TIMESTAMP({start}, '00:00:00')"
rows('campaign', ['campaign_id', 'owner_id', 'store_id', 'status', 'status_changed_at', 'paused_reason', 'discount_target_type',
                  'discount_type', 'discount_value', 'target_menu_id', 'issue_quantity', 'usable_start_time', 'usable_end_time',
                  'min_order_amount', 'notice', 'target_radius', 'target_gender', 'target_age_groups', 'daily_budget',
                  'pending_daily_budget', 'start_date', 'end_date', 'created_at', 'updated_at'],
     [[str(o), str(o), str(o), "'ACTIVE'", changed, 'NULL', "'ALL'", "'AMOUNT'", str(1000 + (o % 5) * 500), 'NULL', '10',
       "'11:30:00'", "'15:00:00'", 'NULL', 'NULL', *targets[o], str(args.daily_budget), 'NULL', start,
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
 * 묶음은 전날 날짜로도 행을 남긴다(BILLING_DAILY_RELEASE). 전날 행도 함께 지운다. 창을 밀어 시드 날이 며칠 뛰었으면(--slide) 옛 시드 날의 전날 이후의 행도 지운다(@cut). 옛 시드 날의 묶음도 그 전날 행을 남겼기 때문이다(#182). 남기면 rewind 의 행 수 대조가 1 에서 2 로 어긋나 전체 재생성으로 떨어진다(#132).
 */
START TRANSACTION;
DELETE FROM batch_execution_log WHERE business_date >= DATE_SUB(LEAST(@d, IFNULL(@cut, @d)), INTERVAL 1 DAY);
INSERT INTO batch_execution_log (job_name, business_date, status, finished_at, failure_reason, processed_count, owner_id,
                                 created_at, updated_at)
VALUES ('DAILY_0000', @d, 'FAILED', NOW(6), 'loadtest: 재실행으로 돌린다', NULL, 'loadtest', NOW(6), NOW(6));
COMMIT;
''')

if args.history_days > 0 and (not args.rewind or args.slide):
    history(args, w, q, DISPATCH_COLS, DISPATCH_VALS)

print('\n'.join(out))
