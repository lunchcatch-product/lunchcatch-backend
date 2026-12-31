#
# 광고 서빙 부하 시험의 지난 기록 SQL 을 만든다. gen_data.py 가 불러 쓴다.
# rewind 는 이 파일이 만든 행을 두고 나머지를 gen_data.py 로 다시 넣는다. 그래서 run.sh 의 시드 꼴에는 이 파일의 해시만 넣는다(#182).
# 두는 행의 모양이나 그 행이 가리키는 번호를 바꾸는 것만 이 파일에 둔다. 되돌리는 SQL 은 gen_data.py 에 둔다.
#

B = 30_000_000
# 기본 세계의 가게가 모인 강남에서 10km 넘게 떨어진 홍대입구역이다. 피드가 시험 캠페인만 내려주게 한다
CENTER = (37.5563, 126.9220)
CATEGORIES = ['KOREAN', 'CHINESE', 'JAPANESE', 'WESTERN', 'BUNSIK', 'ASIAN', 'CAFE_DESSERT']
# 지난 기록을 남기는 하루 활성 회원 수다. 시스템 설계 부록 A 의 1년 뒤 DAU 11,329명을 올림했다.
ACTIVE = 12_000


def history(args, w, q, dispatch_cols, dispatch_vals):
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
-- 8. 지난 기록 {args.slide or args.history_days}일, 표마다 하루 {n_rows}행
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
            f"{B + 1} + (((n DIV 10) % {ACTIVE}) + @r * {ACTIVE}) % {args.members} AS mid, "
            f"{B + 1} + (n + 137 * (n DIV 10)) % {args.stores} AS cid")
    # 회원 대역은 날짜가 정한다. 날짜의 일련번호를 대역 수로 나눈 나머지다. 지난 날 하나가 밀려 나가고 새 날이 들어와도 남은 날과 같은 대역을 쓰지 않는다
    # (@k 로 정하면 슬라이드가 넣는 새 날이 남은 날과 같은 회원과 캠페인 쌍을 만들어 찜의 INSERT IGNORE 가 버려진다)
    bands = max(1, args.members // ACTIVE)
    chunk = 100_000
    for k in range(args.slide or args.history_days, 0, -1):
        w(f"SET @k = {k};\nSET @r = TO_DAYS(DATE_SUB(@d, INTERVAL @k DAY)) % {bands};\nSET @t0 = UNIX_TIMESTAMP(TIMESTAMP(DATE_SUB(@d, INTERVAL @k DAY), '10:00:00')) * 1000;\n")
        for lo in range(0, n_rows, chunk):
            src = f'(SELECT {cols} FROM lt_seq WHERE n BETWEEN {lo} AND {min(lo + chunk, n_rows) - 1}) s'
            w(f'''INSERT INTO serve_log (serve_id, business_date, feed_id, member_id, campaign_id, store_id, slot_type, slot_position,
                       served_at, created_at, updated_at)
SELECT sid, bd, fid, mid, cid, cid, IF(n % 2 = 0, 'ALLOCATION', 'RELEVANCE'), n % 10 + 1, t, t, t FROM {src};
INSERT INTO impression_log (serve_id, member_id, business_date, campaign_id, store_id, slot_type, slot_position, displayed_at,
                            lat_rounded, lng_rounded, validity, invalid_reason, sold_out, viewed_ms, created_at, updated_at{dispatch_cols})
SELECT sid, mid, bd, cid, cid, IF(n % 2 = 0, 'ALLOCATION', 'RELEVANCE'), n % 10 + 1, t, {CENTER[0]:.3f}, {CENTER[1]:.3f},
       'VALID', NULL, 0, 1500, t + INTERVAL 1 SECOND, t + INTERVAL 1 SECOND{dispatch_vals} FROM {src};
INSERT INTO swipe_log (serve_id, member_id, business_date, campaign_id, category_code, action, occurred_at, created_at, updated_at)
SELECT sid, mid, bd, cid, ELT(cid % {len(CATEGORIES)} + 1, {cats}), IF(((n DIV 10) + n) % 10 < 3, 'WISH', 'PASS'),
       t + INTERVAL 3 SECOND, t + INTERVAL 3 SECOND, t + INTERVAL 3 SECOND FROM {src};
INSERT IGNORE INTO wishlist (member_id, campaign_id, store_id, serve_id, created_at, updated_at)
SELECT mid, cid, cid, sid, t + INTERVAL 3 SECOND, t + INTERVAL 3 SECOND FROM {src} WHERE ((n DIV 10) + n) % 10 < 3;
''')
        if k <= 7:
            half = args.area_km / 2 if args.area_km else 1.0
            w(f'''INSERT INTO feed_visit_daily (business_date, member_id, lat_rounded, lng_rounded, created_at, updated_at)
SELECT bd, mid, ROUND({CENTER[0]} + (MOD(mid * 7919, 10007) / 10007 - 0.5) * 2 * {half} / 111, 3),
       ROUND({CENTER[1]} + (MOD(mid * 104729, 10009) / 10009 - 0.5) * 2 * {half} / 88, 3), t, t
  FROM (SELECT DATE_SUB(@d, INTERVAL @k DAY) AS bd, {B + 1} + (n + @r * {ACTIVE}) % {args.members} AS mid,
               TIMESTAMP(DATE_SUB(@d, INTERVAL @k DAY), '10:00:00') + INTERVAL n SECOND AS t
          FROM lt_seq WHERE n < {min(ACTIVE, args.members)}) s;
''')
    w('DROP TABLE lt_digit, lt_seq;\n')
    # 지난 기록을 넣은 날과 꼴이다. rewind 가 이 날짜 이후의 행만 시험이 쓴 것으로 보고 지운다
    w(f"UPDATE lt_seed SET seed_date = @d, shape = {q(args.shape)}, state = 'READY';\n" if args.slide else "UPDATE lt_seed SET state = 'READY';\n")
