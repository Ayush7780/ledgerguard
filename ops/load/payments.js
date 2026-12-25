// Sends payouts at a fixed rate, whether or not the server keeps up, so queueing shows in the latencies.
import http from 'k6/http';
import { check } from 'k6';

const base = __ENV.BASE_URL || 'http://localhost:8088';

export const options = {
  scenarios: {
    payouts: { executor: 'constant-arrival-rate', rate: Number(__ENV.RATE || 200), timeUnit: '1s', duration: __ENV.DURATION || '20s', preAllocatedVUs: 100, maxVUs: 400 },
  },
  thresholds: { http_req_failed: ['rate<0.01'], 'http_req_duration{name:create}': ['p(99)<500'] },
};

export function setup() {
  return http.post(`${base}/api/demo/token/MERCHANT`).json();
}

export default function ({ token, merchant }) {
  const response = http.post(`${base}/api/payments`,
    JSON.stringify({ merchantAccountId: merchant, beneficiary: 'load-test', amount: 100 }),
    { tags: { name: 'create' }, headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}`, 'Idempotency-Key': `${__VU}-${__ITER}` } });
  check(response, { accepted: r => r.status === 202 });
}
