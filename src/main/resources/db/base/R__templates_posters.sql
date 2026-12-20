/*
 * 기본 세계 캠페인의 포스터다 (#858). 받은 디자인으로 바꿀 수 있게 기본 세계(V4)에서 떼어 냈다.
 * 내용이나 자리표시자 값이 바뀌면 다시 돈다. 다시 돌 때 기본 세계 캠페인의 포스터를 지우고 지금의 서버 레이아웃으로 다시 만든다.
 * 템플릿 표는 없다(#66). 포스터는 이미지 생성으로 만든 포스터와 같은 서버 레이아웃(PosterLayout.HTML)에 글자와 이미지를 채워 만든다.
 * 포스터 사진(poster.jpg)은 받은 이미지로 같은 키에 덮어쓴다.
 * 캠페인 값은 campaign, store, store_menu 행을 읽어 만든다. 기본 세계(V4)와 시연 층(R__demo) 뒤에 돈다.
 * 시연 캠페인의 포스터는 R__demo 가 만든다.
 */

/*
 * 1. 지우기: 기본 세계(1,000만) 캠페인의 포스터와 검수 결과.
 */
DELETE FROM poster_moderation_result
WHERE poster_id IN (SELECT poster_id FROM poster WHERE campaign_id BETWEEN 10000001 AND 19999999);
DELETE FROM poster WHERE campaign_id BETWEEN 10000001 AND 19999999;

/*
 * 2. 서버 레이아웃.
 * 이미지 생성으로 만든 포스터가 저장하는 HTML 과 같은 모양이다. 점주 앱의 텍스트 수정과 자동 검수가 그대로 동작한다.
 * 자리표시자 넷(__EVENT_NAME__, __DISCOUNT__, __PERIOD__, __IMAGE_URL__)을 포스터마다 바꿔 채운다.
 * PosterLayout.HTML 이 바뀌면 이 레이아웃도 함께 바꾼다.
 */
SET @poster_layout = '<div style="position:relative;width:100%;aspect-ratio:210/297;overflow:hidden;background:#222;font-family:''Pretendard'',''Apple SD Gothic Neo'',''Noto Sans KR'',sans-serif;">
 <img data-slot="image" alt="" style="position:absolute;top:0;left:0;width:100%;height:100%;min-height:0;object-fit:cover" src="__IMAGE_URL__">
 <div style="position:absolute;left:0;right:0;bottom:0;padding:10% 7% 8%;color:#fff;background:linear-gradient(to top,rgba(0,0,0,0.72),rgba(0,0,0,0.45) 65%,rgba(0,0,0,0));text-shadow:0 1px 6px rgba(0,0,0,0.7);">
  <h1 data-slot="eventName" style="margin:0;font-size:32px;font-weight:800;line-height:1.25;">__EVENT_NAME__</h1>
  <p data-slot="discount" style="margin:10px 0 0;font-size:26px;font-weight:700;line-height:1.3;">__DISCOUNT__</p>
  <p data-slot="period" style="margin:10px 0 0;font-size:16px;opacity:0.9;">__PERIOD__</p>
 </div>
</div>';

/*
 * 3. 기본 세계 캠페인의 포스터 (PST.PASSED, PST.SAVED, PST.SAVED_FAILING).
 * DRAFT 222 ~ 241 은 단계 (n - 222) % 4 이고 단계 0 ~ 2 는 포스터가 없다. 그 밖의 캠페인은 모두 포스터가 있다.
 * image 칸은 그 캠페인의 포스터 사진(poster.jpg, image_object_key)이다. 앱에서 점주가 올리는 이미지 칸 사진과 같은 자리다 (#905).
 * 포스터 사진은 받은 이미지로 같은 키에 덮어쓴다. 메뉴 사진을 가리키면 덮어써도 피드가 바뀌지 않아 이 키로 모은다 (#886). 키는 world/campaigns/<캠페인>/poster.jpg 다.
 * DRAFT 단계 3 중 241 은 검수 전, 나머지는 금지 표현 "최저가 보장" 이 들어가 검수 FAIL 이다.
 */
CREATE TEMPORARY TABLE tpl_poster AS
SELECT c.campaign_id AS id,
       c.campaign_id - 10000000 AS n,
       CASE WHEN c.status = 'DRAFT' THEN (c.campaign_id - 10000000 - 222) % 4 END AS stage,
       st.name AS store_name,
       CONCAT(IF(c.discount_target_type = 'ALL', '전체 메뉴', m.name), ' ',
              IF(c.discount_type = 'PERCENT', CONCAT(c.discount_value, '%'), CONCAT(FORMAT(c.discount_value, 0), '원')), ' 할인') AS discount_text,
       CONCAT('오늘 ', TIME_FORMAT(c.usable_start_time, '%H:%i'), ' ~ ', TIME_FORMAT(c.usable_end_time, '%H:%i')) AS period_text,
       CONCAT(TRIM(TRAILING '/' FROM '${baseCdnBaseUrl}'), '/world/campaigns/', c.campaign_id, '/poster.jpg') AS image_url,
       c.created_at + INTERVAL 30 MINUTE AS created_at
FROM campaign c
JOIN store st ON st.store_id = c.store_id
LEFT JOIN store_menu m ON m.store_menu_id = c.target_menu_id
WHERE c.campaign_id BETWEEN 10000001 AND 19999999
  AND (c.status <> 'DRAFT' OR (c.campaign_id - 10000000 - 222) % 4 = 3);

UPDATE tpl_poster SET discount_text = CONCAT(discount_text, ' 최저가 보장') WHERE stage = 3 AND n <> 241;

INSERT INTO poster (poster_id, campaign_id, title, slot_values, html_content, created_at, updated_at,
                    image_object_key)
SELECT p.id, p.id, LEFT(p.store_name, 100),
       JSON_OBJECT('eventName', JSON_OBJECT('type', 'text', 'value', p.store_name, 'baseText', p.store_name),
                   'discount', JSON_OBJECT('type', 'text', 'value', p.discount_text, 'baseText', p.discount_text),
                   'period', JSON_OBJECT('type', 'text', 'value', p.period_text),
                   'image', JSON_OBJECT('type', 'image', 'value', p.image_url)),
       REPLACE(REPLACE(REPLACE(REPLACE(@poster_layout,
           '__EVENT_NAME__', p.store_name),
           '__DISCOUNT__', p.discount_text),
           '__PERIOD__', p.period_text),
           '__IMAGE_URL__', p.image_url),
       p.created_at, p.created_at, CONCAT('world/campaigns/', p.id, '/poster.jpg')
FROM tpl_poster p;

INSERT INTO poster_moderation_result (poster_moderation_result_id, poster_id, result, reason, created_at, updated_at)
SELECT p.id, p.id, IF(p.stage = 3, 'FAIL', 'PASS'), IF(p.stage = 3, 'FORBIDDEN_EXPRESSION', NULL),
       p.created_at + INTERVAL 10 MINUTE, p.created_at + INTERVAL 10 MINUTE
FROM tpl_poster p
WHERE p.stage IS NULL OR (p.stage = 3 AND p.n <> 241);

DROP TEMPORARY TABLE tpl_poster;
