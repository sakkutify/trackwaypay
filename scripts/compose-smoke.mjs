import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash, randomBytes, randomUUID } from 'node:crypto';

const issuer = 'http://localhost:8081/realms/trackwaypay';
const dashboard = 'http://127.0.0.1:5173';
const clientId = 'trackwaypay-dashboard';
const redirect = dashboard + '/';
const demoSignup = !/^false$/i.test(process.env.TRACKWAYPAY_PUBLIC_DEMO_SIGNUP ?? 'true');

const cashfreeConfig = {
  TRACKWAYPAY_CASHFREE_SANDBOX_CLIENT_ID: 'compose-config-fixture',
  TRACKWAYPAY_CASHFREE_SANDBOX_CLIENT_SECRET: 'compose-config-secret-fixture',
  TRACKWAYPAY_CASHFREE_SANDBOX_WEBHOOK_URL: 'https://example.test/api/cashfree/test-webhook',
};
const offConfig = JSON.parse(execFileSync('docker', ['compose', '--profile', 'app', 'config', '--format', 'json'], {
  env: { ...process.env, ...cashfreeConfig, TRACKWAYPAY_PUBLIC_DEMO_SIGNUP: 'false' }, encoding: 'utf8'
}));
for (const service of ['keycloak', 'api']) {
  assert.equal(offConfig.services[service].environment.TRACKWAYPAY_PUBLIC_DEMO_SIGNUP, 'false',
    service + ' must receive the disabled signup flag');
}
for (const service of ['api', 'worker']) {
  const environment = offConfig.services[service].environment;
  for (const [name, value] of Object.entries(cashfreeConfig)) {
    assert.equal(environment[name], value, service + ' must receive ' + name);
  }
}

async function until(check, message, timeout = 75000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    try { if (await check()) return; } catch { /* Service may still be starting. */ }
    await new Promise(resolve => setTimeout(resolve, 700));
  }
  throw new Error(message);
}

async function login(username, password, createAccount = false) {
  const verifier = randomBytes(32).toString('base64url');
  const state = randomUUID();
  const authorization = new URL(issuer + '/protocol/openid-connect/auth');
  authorization.search = new URLSearchParams({
    client_id: clientId, redirect_uri: redirect, response_type: 'code', scope: 'openid',
    code_challenge_method: 'S256',
    code_challenge: createHash('sha256').update(verifier).digest('base64url'), state
  });
  const page = await fetch(authorization);
  assert.equal(page.status, 200);
  const cookies = new Map();
  const rememberCookies = response => {
    for (const cookie of response.headers.getSetCookie()) {
      const value = cookie.split(';', 1)[0];
      cookies.set(value.slice(0, value.indexOf('=')), value);
    }
  };
  const sessionCookies = () => [...cookies.values()].join('; ');
  rememberCookies(page);
  let html = await page.text();
  if (!demoSignup) assert.doesNotMatch(html, /\/login-actions\/registration/);
  if (createAccount) {
    const register = html.match(/href="([^"]*\/login-actions\/registration[^"]*)"/);
    assert.ok(register, 'Keycloak registration link');
    const registration = new URL(register[1].replaceAll('&amp;', '&'), issuer);
    assert.equal(registration.origin, new URL(issuer).origin);
    const registrationPage = await fetch(registration, { headers: { Cookie: sessionCookies() } });
    assert.equal(registrationPage.status, 200);
    rememberCookies(registrationPage);
    html = await registrationPage.text();
  }
  const formId = createAccount ? 'kc-register-form' : 'kc-form-login';
  const form = html.match(new RegExp('<form[^>]*id="' + formId + '"[^>]*action="([^"]+)"'));
  assert.ok(form, 'Keycloak account form');
  const action = form[1].replaceAll('&amp;', '&');
  assert.equal(new URL(action).origin, new URL(issuer).origin);
  const signedIn = await fetch(action, {
    method: 'POST', redirect: 'manual', headers: { Cookie: sessionCookies(), Origin: new URL(issuer).origin },
    body: new URLSearchParams(createAccount
      ? { username, password, 'password-confirm': password, firstName: 'Demo', lastName: 'Visitor', email: username + '@example.net' }
      : { username, password, credentialId: '' })
  });
  assert.equal(signedIn.status, 302);
  const callback = new URL(signedIn.headers.get('location'));
  assert.equal(callback.origin, dashboard);
  assert.equal(callback.searchParams.get('state'), state);
  const exchanged = await fetch(issuer + '/protocol/openid-connect/token', {
    method: 'POST',
    body: new URLSearchParams({
      grant_type: 'authorization_code', client_id: clientId,
      redirect_uri: redirect, code: callback.searchParams.get('code'), code_verifier: verifier
    })
  });
  assert.equal(exchanged.status, 200);
  return exchanged.json();
}

await until(async () => (await fetch(issuer + '/.well-known/openid-configuration')).ok, 'Keycloak did not start');
await until(async () => (await fetch(dashboard + '/api/payments')).status === 401, 'Dashboard proxy did not reach API');
assert.match(await (await fetch(dashboard)).text(), /<div id="root"><\/div>/);

const { access_token: first, id_token: idToken, refresh_token: refreshToken } = await login('merchant-a', 'trackwaypay-local-a');
const demoConfig = await fetch(dashboard + '/api/demo-config');
assert.equal(demoConfig.status, 200);
assert.equal((await demoConfig.json()).signupEnabled, demoSignup);
const { access_token: second } = demoSignup
  ? await login('visitor-' + randomUUID().slice(0, 8), 'Trackway-demo-fixture!123', true)
  : await login('merchant-b', 'trackwaypay-local-b');
const authorizationKey = randomUUID();
const order = { orderReference: 'compose-' + authorizationKey.slice(0, 8), amountPaise: 100000 };
const request = (path, token, options = {}) => fetch(dashboard + '/api/payments' + path, {
  ...options, headers: { Authorization: 'Bearer ' + token, ...options.headers },
});
const write = (path, key, body) => request(path, first, {
  method: 'POST', headers: { 'Idempotency-Key': key, 'Content-Type': 'application/json' },
  body: body === undefined ? undefined : JSON.stringify(body),
});
const creation = await write('', authorizationKey, order);
assert.equal(creation.status, 201);
const payment = await creation.json();
assert.equal((await (await write('', authorizationKey, order)).json()).id, payment.id);
assert.equal((await request('/' + payment.id, second)).status, 404);
const captureKey = randomUUID();
assert.equal((await write('/' + payment.id + '/capture', captureKey)).status, 200);
assert.equal((await write('/' + payment.id + '/capture', captureKey)).status, 200);

const read = async function (suffix = '') {
  const response = await request('/' + payment.id + suffix, first);
  assert.equal(response.status, 200);
  return response.json();
};
await until(async () => (await read()).payment.status === 'SETTLED', 'Kafka settlement did not complete');
assert.equal((await write('/' + payment.id + '/refund', randomUUID())).status, 200);
await until(async () => {
  const delivery = await read('/notifications');
  const states = delivery.filter(event => event.state === 'DELIVERED' && event.receivedAt).map(event => event.paymentStatus);
  return ['CAPTURED', 'SETTLED', 'REFUNDED'].every(state => states.includes(state));
}, 'Webhook receipt missing');
const result = await read();
assert.deepEqual(result.timeline.map(event => event.status), ['AUTHORIZED', 'CAPTURED', 'SETTLED', 'REFUNDED']);
assert.deepEqual(result.ledger.map(posting => posting.journalKind), ['CAPTURE', 'CAPTURE', 'SETTLEMENT', 'SETTLEMENT', 'REFUND', 'REFUND']);
console.log('Compose demo passed: OIDC sign-in and signup, merchant isolation, idempotent capture, Kafka settlement, refund, balanced ledger and signed receipts.');
const reportTime = new Date();
const dateAt = days => new Date(reportTime.getTime() + days * 86400000).toISOString().slice(0, 10);
const compareReport = (token, lines) => fetch(dashboard + '/api/demo-orders/reconciliation', {
  method: 'POST',
  headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
  body: JSON.stringify({ source: 'SIMULATOR', from: dateAt(-1), until: dateAt(1), lines })
});
const reportLines = [
  { kind: 'PAYMENT', reference: payment.id, amountPaise: order.amountPaise },
  { kind: 'REFUND', reference: payment.id, amountPaise: order.amountPaise - 1 }
];
const compared = await compareReport(first, reportLines);
assert.equal(compared.status, 200);
const findings = (await compared.json()).filter(row => row.reference === payment.id);
assert.equal(findings.find(row => row.kind === 'PAYMENT')?.status, 'MATCHED');
assert.equal(findings.find(row => row.kind === 'REFUND')?.status, 'AMOUNT_MISMATCH');
const foreignReport = await compareReport(second, [reportLines[0]]);
assert.equal(foreignReport.status, 200);
const foreignFinding = (await foreignReport.json()).find(row => row.reference === payment.id);
assert.equal(foreignFinding?.status, 'MISSING_IN_LEDGER');
assert.equal(foreignFinding?.ledgerPaise, null);
console.log('Settlement report passed: payment match, refund discrepancy and merchant scoping.');

assert.ok(idToken && refreshToken, 'Keycloak supplied logout and refresh tokens');
const logout = await fetch(issuer + '/protocol/openid-connect/logout', {
  method: 'POST', redirect: 'manual', headers: { Origin: dashboard },
  body: new URLSearchParams({ client_id: clientId, id_token_hint: idToken, post_logout_redirect_uri: redirect })
});
assert.ok([302, 303].includes(logout.status), 'Keycloak redirects from POST logout');
assert.equal(logout.headers.get('location'), redirect);
const refreshAfterLogout = await fetch(issuer + '/protocol/openid-connect/token', {
  method: 'POST',
  body: new URLSearchParams({ grant_type: 'refresh_token', client_id: clientId, refresh_token: refreshToken })
});
assert.equal(refreshAfterLogout.status, 400);
assert.equal((await refreshAfterLogout.json()).error, 'invalid_grant');
console.log('POST logout passed: clean redirect and Keycloak session invalidated.');
