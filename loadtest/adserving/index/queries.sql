-- query: swipe_category read
SELECT category_code, COUNT(*) FROM swipe_log
WHERE member_id = :member AND business_date BETWEEN :from_day AND :day AND action = 'WISH'
GROUP BY category_code;

-- query: swipe_campaign_wish read
SELECT campaign_id, COUNT(*) FROM swipe_log WHERE business_date = :day AND action = 'WISH' GROUP BY campaign_id;

-- query: swipe_campaign_pass read
SELECT campaign_id, COUNT(*) FROM swipe_log WHERE business_date = :day AND action = 'PASS' GROUP BY campaign_id;

-- query: swipe_member_wish read
SELECT member_id, COUNT(*) FROM swipe_log WHERE business_date = :day AND action = 'WISH' GROUP BY member_id ORDER BY member_id;

-- query: swipe_members read
SELECT DISTINCT member_id FROM swipe_log WHERE business_date = :day;

-- query: swipe_exists read
SELECT serve_id, member_id FROM swipe_log WHERE serve_id = UNHEX(:serve_hex) AND member_id = :member LIMIT 1;

-- query: impression_campaign read
SELECT campaign_id,
 SUM(CASE WHEN validity = 'VALID' THEN 1 ELSE 0 END) AS valid_count,
 SUM(CASE WHEN validity = 'VALID' AND sold_out THEN 1 ELSE 0 END) AS sold_out_count,
 SUM(CASE WHEN invalid_reason = 'EXPIRED_OR_UNKNOWN' THEN 1 ELSE 0 END) AS expired_count,
 SUM(CASE WHEN invalid_reason = 'NOT_OWNER' THEN 1 ELSE 0 END) AS not_owner_count
FROM impression_log WHERE business_date = :day GROUP BY campaign_id ORDER BY campaign_id;

-- query: impression_slot read
SELECT campaign_id, slot_type, COUNT(*) FROM impression_log
WHERE business_date = :day AND validity = 'VALID' GROUP BY campaign_id, slot_type;

-- query: impression_hour read
SELECT campaign_id, HOUR(created_at), COUNT(*) FROM impression_log
WHERE business_date = :day AND validity = 'VALID' GROUP BY campaign_id, HOUR(created_at);

-- query: impression_invalid_member read
SELECT campaign_id, member_id,
 SUM(CASE WHEN invalid_reason = 'EXPIRED_OR_UNKNOWN' THEN 1 ELSE 0 END),
 SUM(CASE WHEN invalid_reason = 'NOT_OWNER' THEN 1 ELSE 0 END)
FROM impression_log WHERE business_date = :day AND invalid_reason IS NOT NULL
GROUP BY campaign_id, member_id ORDER BY campaign_id, member_id;

-- query: impression_concentration read
SELECT ranked.campaign_id, COUNT(*), SUM(CASE WHEN ranked.rn <= :top_members THEN ranked.cnt ELSE 0 END)
FROM (
 SELECT campaign_id, COUNT(*) AS cnt,
 ROW_NUMBER() OVER (PARTITION BY campaign_id ORDER BY COUNT(*) DESC, member_id) AS rn
 FROM impression_log WHERE business_date = :day AND validity = 'VALID' GROUP BY campaign_id, member_id
) ranked GROUP BY ranked.campaign_id ORDER BY ranked.campaign_id;

-- query: impression_members read
SELECT DISTINCT member_id FROM impression_log WHERE business_date = :day AND invalid_reason IS NULL;

-- query: impression_inserted_keys read
SELECT serve_id, member_id, created_at FROM impression_log
WHERE (serve_id, member_id) IN ((UNHEX(:serve_hex), :member));

-- query: dispatch_pending read
SELECT serve_id, member_id, campaign_id, business_date, created_at FROM impression_log
WHERE dispatched_at IS NULL AND created_at >= :dispatch_from
AND (next_dispatch_at IS NULL OR next_dispatch_at <= :now)
AND dispatch_abandoned_at IS NULL AND validity = 'VALID' AND sold_out = FALSE
ORDER BY created_at LIMIT :batch;

-- query: dispatch_summary read
SELECT COALESCE(SUM(created_at >= :dispatch_from AND dispatch_abandoned_at IS NULL), 0),
MIN(CASE WHEN created_at >= :dispatch_from AND dispatch_abandoned_at IS NULL
 AND (next_dispatch_at IS NULL OR next_dispatch_at <= :now) THEN created_at END),
COALESCE(SUM(dispatch_abandoned_at IS NOT NULL), 0),
COALESCE(SUM(created_at < :dispatch_from AND dispatch_abandoned_at IS NULL), 0)
FROM impression_log WHERE dispatched_at IS NULL;

-- query: wishlist_list read
SELECT * FROM wishlist WHERE member_id = :member ORDER BY created_at DESC, wishlist_id DESC;

-- query: wishlist_active read
SELECT campaign_id FROM wishlist WHERE member_id = :member AND campaign_ended_at IS NULL;

-- query: wishlist_exists read
SELECT wishlist_id FROM wishlist
WHERE member_id = :member AND campaign_id = :campaign AND campaign_ended_at IS NULL LIMIT 1;

-- query: wishlist_members read
SELECT member_id FROM wishlist WHERE campaign_id = :campaign
AND member_id IN (:member, :other_member) AND campaign_ended_at IS NULL;

-- query: candidate_day read
SELECT * FROM ad_candidate WHERE business_date = :day;

-- query: candidate_campaign read
SELECT * FROM ad_candidate WHERE business_date = :day AND campaign_id = :campaign;

-- query: filter_member read
SELECT * FROM feed_filter WHERE member_id = :member;

-- query: filter_categories read
SELECT category_code FROM feed_filter_category WHERE member_id = :member ORDER BY category_code;

-- query: visit_points read
SELECT DISTINCT member_id, lat_rounded, lng_rounded FROM feed_visit_daily WHERE business_date BETWEEN :visit_from AND :visit_to;

-- query: purge_serve plan
DELETE FROM serve_log WHERE business_date < :log_cutoff LIMIT :batch;

-- query: purge_impression plan
DELETE FROM impression_log WHERE business_date < :log_cutoff LIMIT :batch;

-- query: purge_swipe plan
DELETE FROM swipe_log WHERE business_date < :log_cutoff LIMIT :batch;

-- query: purge_visit plan
DELETE FROM feed_visit_daily WHERE business_date < :visit_from LIMIT :batch;

-- query: wishlist_end plan
UPDATE wishlist SET campaign_ended_at = :now, updated_at = :now WHERE campaign_id = :campaign AND campaign_ended_at IS NULL;

-- query: wishlist_purge plan
DELETE FROM wishlist WHERE campaign_ended_at < :wish_cutoff;

-- query: wishlist_delete plan
DELETE FROM wishlist WHERE member_id = :member AND campaign_id = :campaign;

-- query: candidate_purge plan
DELETE FROM ad_candidate WHERE business_date < :visit_from;

-- query: candidate_sold_out plan
UPDATE ad_candidate SET sold_out_at = :now, updated_at = :now
WHERE business_date = :day AND campaign_id = :campaign AND sold_out_at IS NULL;

-- query: filter_replace plan
DELETE FROM feed_filter_category WHERE member_id = :member;

-- query: dispatch_mark plan
UPDATE impression_log SET dispatched_at = :now, updated_at = :now
WHERE (serve_id, member_id) IN ((UNHEX(:serve_hex), :member)) AND dispatched_at IS NULL;
