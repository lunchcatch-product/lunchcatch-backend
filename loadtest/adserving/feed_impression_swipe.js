import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE_URL, FEED_THRESHOLDS, feedOptions, feedSetup, requestFeed } from './feed_common.js';
import { holdThresholds } from '../lib/phases.js';

/*
 * 기존 피드·노출 조건으로 받은 카드마다 스와이프도 보낸다.
 * WISH 비율은 시험 입력이며 운영 비율로 해석하지 않는다.
 * SQL 로그의 찜 업종 집계 실행 횟수와 DB의 신규 스와이프 행 수를 같은 실행 구간에서 비교한다.
 */
const wishPercent = Number(__ENV.WISH_PERCENT);
if (__ENV.WISH_PERCENT === undefined || !Number.isInteger(wishPercent) || wishPercent < 0 || wishPercent > 100) {
  throw new Error('WISH_PERCENT를 0~100의 정수로 지정한다. 운영 비율을 기본값으로 가정하지 않는다.');
}
const swipeApplied = new Counter('swipe_applied');
const swipeNotApplied = new Counter('swipe_not_applied');

export const options = feedOptions({
  ...FEED_THRESHOLDS,
  ...holdThresholds('impression', 500),
  ...holdThresholds('swipe', 300),
});

export function setup() {
  feedSetup();
}

export default function () {
  const { cards, headers, lat, lng, phase } = requestFeed();
  for (let i = 0; i < cards.length; i++) {
    const card = cards[i];
    const impression = http.post(`${BASE_URL}/v1/impressions`, JSON.stringify({
      serveId: card.serveId,
      campaignId: card.campaignId,
      displayedAt: new Date().toISOString(),
      latitude: lat,
      longitude: lng,
      viewedMs: 1500,
    }), { headers, tags: { api: 'impression', phase, name: 'POST /v1/impressions' } });
    check(impression, { 'impression 202': (r) => r.status === 202 });

    const action = (exec.scenario.iterationInTest + i * 10) % 100 < wishPercent ? 'WISH' : 'PASS';
    const swipe = http.post(`${BASE_URL}/v1/swipes`, JSON.stringify({
      serveId: card.serveId,
      campaignId: card.campaignId,
      action,
      occurredAt: new Date().toISOString(),
    }), { headers, tags: { api: 'swipe', phase, name: 'POST /v1/swipes' } });
    if (check(swipe, { 'swipe 200': (r) => r.status === 200 })) {
      if (swipe.json('data.applied')) {
        swipeApplied.add(1, { action, phase });
      } else {
        swipeNotApplied.add(1, { action, phase });
      }
    }
  }
}
