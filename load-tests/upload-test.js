/**
 * Upload + poll test — stress tests the upload pipeline.
 *
 * Each VU: registers a user, logs in, uploads a video, polls until READY.
 * This finds: connection pool exhaustion, RabbitMQ queue depth buildup,
 *             worker throughput ceiling.
 *
 * Run:
 *   k6 run load-tests/upload-test.js
 */

import http from 'k6/http';
import { check, sleep } from 'k6';

export const options = {
  stages: [
    { duration: '20s', target: 5  },
    { duration: '40s', target: 15 },
    { duration: '20s', target: 0  },
  ],
  thresholds: {
    http_req_failed: ['rate<0.05'],
  },
};

const BASE_URL = 'http://localhost';

export default function () {
  const user = `loadtest_${__VU}_${Date.now()}`;
  const pass = 'password123';

  // Register
  const reg = http.post(`${BASE_URL}/auth/register`,
    JSON.stringify({ username: user, password: pass }),
    { headers: { 'Content-Type': 'application/json' } });
  check(reg, { 'registered': r => r.status === 200 });

  const token = reg.json('token');
  if (!token) return;

  // Upload (use a small test file if available)
  const uploadRes = http.post(`${BASE_URL}/api/videos/upload`, {
    title: `Load Test ${__VU}`,
    file:  http.file(open('../try_run1.mp4', 'b'), 'try_run1.mp4', 'video/mp4'),
  }, { headers: { Authorization: `Bearer ${token}` } });

  check(uploadRes, { 'upload accepted': r => r.status === 200 });
  const videoId = uploadRes.json('id');
  if (!videoId) return;

  // Poll for completion (max 30s)
  for (let i = 0; i < 30; i++) {
    sleep(1);
    const status = http.get(`${BASE_URL}/api/videos/${videoId}`).json('status');
    if (status === 'READY' || status === 'FAILED') break;
  }
}
