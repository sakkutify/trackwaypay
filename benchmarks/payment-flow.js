import http from 'k6/http';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const base = __ENV.TRACKWAYPAY_BASE_URL || 'http://127.0.0.1:8080';
const token = __ENV.TRACKWAYPAY_ACCESS_TOKEN;
const run = __ENV.TRACKWAYPAY_RUN_ID || Date.now().toString(36);
const rate = Number(__ENV.TRACKWAYPAY_PAYMENT_RATE || 25);
const duration = __ENV.TRACKWAYPAY_DURATION || '30s';
if (!token) throw new Error('Set TRACKWAYPAY_ACCESS_TOKEN to a short-lived demo merchant access token.');
if (!Number.isInteger(rate) || rate < 1) throw new Error('Rate must be a positive integer.');

const successful = new Counter('captured_payments');
const captureFailed = new Rate('payment_flow_failed');
const endToEnd = new Trend('authorize_capture_duration', true);

export const options = {
  scenarios: {
    authorize_capture: { executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration,
      preAllocatedVUs: 20, maxVUs: 80 },
  },
  thresholds: { dropped_iterations: ['count==0'], payment_flow_failed: ['rate<0.01'] },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

function headers(key) {
  return { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json', 'Idempotency-Key': key };
}

export default function () {
  const id = 'k6-' + run + '-' + exec.scenario.iterationInTest;
  const start = Date.now();
  const authorized = http.post(base + '/api/payments',
    JSON.stringify({ orderReference: id, amountPaise: 100000 }),
    { headers: headers(id + '-authorize'), tags: { operation: 'authorize' } });
  let complete = false;
  if (check(authorized, { 'authorization created': response => response.status === 201 })) {
    const captured = http.post(base + '/api/payments/' + authorized.json('id') + '/capture', null,
      { headers: headers(id + '-capture'), tags: { operation: 'capture' } });
    complete = check(captured, { 'capture accepted': response => response.status === 200 });
  }
  if (complete) {
    successful.add(1);
    endToEnd.add(Date.now() - start);
  }
  captureFailed.add(!complete);
}

export function handleSummary(data) {
  const m = data.metrics;
  const summary = {
    configuredPaymentsPerSecond: rate,
    duration,
    capturedPayments: m.captured_payments?.values.count ?? 0,
    capturedPaymentsPerSecond: m.captured_payments?.values.rate ?? 0,
    requestsPerSecond: m.http_reqs?.values.rate ?? 0,
    httpP95Ms: m.http_req_duration?.values['p(95)'] ?? null,
    httpP99Ms: m.http_req_duration?.values['p(99)'] ?? null,
    authorizeCaptureP99Ms: m.authorize_capture_duration?.values['p(99)'] ?? null,
    httpErrorRate: m.http_req_failed?.values.rate ?? null,
    failedPaymentFlowRate: m.payment_flow_failed?.values.rate ?? null,
    droppedIterations: m.dropped_iterations?.values.count ?? 0,
  };
  return { stdout: JSON.stringify(summary, null, 2) + '\n' };
}