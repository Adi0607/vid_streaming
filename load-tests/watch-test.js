/**
 * HLS segment watch test — measures CDN cache effectiveness.
 *
 * What this tests: N virtual users all hammering the same HLS segments.
 * Before Nginx caching: every request hits MinIO.
 * After Nginx caching:  first request is a MISS (hits MinIO), all subsequent are HITs
 *                       served from Nginx memory — orders of magnitude faster.
 *
 * Run (pre-upload a video and paste its ID below):
 *   brew install k6
 *   VIDEO_ID=your-uuid k6 run load-tests/watch-test.js
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate, Trend } from 'k6/metrics';

const cacheHits   = new Rate('cache_hits');
const segmentTime = new Trend('segment_fetch_ms');

export const options = {
  stages: [
    { duration: '30s', target: 10  },   // warm up
    { duration: '60s', target: 50  },   // ramp to 50 users
    { duration: '60s', target: 100 },   // ramp to 100 users
    { duration: '30s', target: 0   },   // cool down
  ],
  thresholds: {
    http_req_duration: ['p(95)<500'],    // 95% of requests under 500ms
    http_req_failed:   ['rate<0.01'],    // less than 1% errors
    cache_hits:        ['rate>0.80'],    // cache hit rate must exceed 80%
  },
};

const BASE_URL  = 'http://localhost';
const VIDEO_ID  = __ENV.VIDEO_ID || 'REPLACE_WITH_REAL_VIDEO_ID';

export default function () {
  // Fetch the master playlist
  const masterRes = http.get(`${BASE_URL}/hls/${VIDEO_ID}/master.m3u8`);
  check(masterRes, { 'master playlist 200': r => r.status === 200 });

  // Fetch the 720p sub-playlist and parse real segment filenames
  const playlistRes = http.get(`${BASE_URL}/hls/${VIDEO_ID}/720p.m3u8`);
  if (playlistRes.status !== 200) return;

  // Extract .ts filenames from the playlist body
  const segments = playlistRes.body
    .split('\n')
    .filter(line => line.trim().endsWith('.ts'))
    .slice(0, 3);   // fetch up to 3 real segments per iteration

  for (const seg of segments) {
    const url   = `${BASE_URL}/hls/${VIDEO_ID}/${seg.trim()}`;
    const start = Date.now();
    const res   = http.get(url);
    const elapsed = Date.now() - start;

    segmentTime.add(elapsed);

    const isHit = res.headers['X-Cache-Status'] === 'HIT';
    cacheHits.add(isHit);

    check(res, {
      'segment 200': r => r.status === 200,
      'cache header present': () => res.headers['X-Cache-Status'] !== undefined,
    });
  }

  sleep(1);
}

export function handleSummary(data) {
  return {
    'stdout': JSON.stringify({
      cache_hit_rate:    data.metrics.cache_hits?.values?.rate?.toFixed(3),
      p95_latency_ms:    data.metrics.http_req_duration?.values['p(95)']?.toFixed(1),
      total_requests:    data.metrics.http_reqs?.values?.count,
      error_rate:        data.metrics.http_req_failed?.values?.rate?.toFixed(4),
    }, null, 2),
  };
}
