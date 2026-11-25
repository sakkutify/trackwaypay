import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';

function publicOrigin(value, label) {
  const url = new URL(value);
  assert.equal(url.protocol, 'https:', label + ' must use HTTPS');
  assert.equal(url.href, url.origin + '/', label + ' must be an origin');
  return url.origin;
}

const [, , dashboardArg, authArg] = process.argv;
if (!dashboardArg || !authArg) {
  console.error('Usage: node scripts/check-hosted.mjs https://pay.example.com https://auth.example.com');
  process.exit(1);
}

const dashboard = publicOrigin(dashboardArg, 'Dashboard');
const auth = publicOrigin(authArg, 'Auth');
const issuer = auth + '/realms/trackwaypay';
const read = url => fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(15_000) });

const [landing, merchant, unauthenticated, webhook, discovery, admin, keys] = await Promise.all([
  read(dashboard + '/'),
  read(dashboard + '/dashboard'),
  read(dashboard + '/api/payments'),
  read(dashboard + '/api/demo-store/webhooks'),
  read(issuer + '/.well-known/openid-configuration'),
  read(auth + '/admin/'),
  read(issuer + '/protocol/openid-connect/certs'),
]);

assert.equal(landing.status, 200, 'Landing page');
assert.match(await landing.text(), /<div id="root"><\/div>/, 'Landing app shell');
assert.equal(merchant.status, 200, 'Dashboard page');
assert.match(await merchant.text(), /<div id="root"><\/div>/, 'Dashboard app shell');
assert.equal(unauthenticated.status, 401, 'Payment API authentication');
assert.equal(webhook.status, 404, 'Private webhook route');
assert.equal(admin.status, 404, 'Private Keycloak administration');
assert.equal(discovery.status, 200, 'Keycloak discovery');
assert.equal(keys.status, 200, 'Public signing keys');
assert.ok((await keys.json()).keys?.length, 'Keycloak signing keys must be available');

const metadata = await discovery.json();
assert.equal(metadata.issuer, issuer, 'Public OIDC issuer');
assert.equal(metadata.authorization_endpoint, issuer + '/protocol/openid-connect/auth');
const authorization = new URL(metadata.authorization_endpoint);
authorization.search = new URLSearchParams({
  client_id: 'trackwaypay-dashboard',
  redirect_uri: dashboard + '/dashboard',
  response_type: 'code',
  scope: 'openid',
  code_challenge_method: 'S256',
  code_challenge: createHash('sha256').update(randomBytes(32)).digest('base64url'),
});
const login = await read(authorization);
assert.equal(login.status, 200, 'Keycloak authorization');
assert.match(await login.text(), /id="kc-form-login"/, 'Hosted redirect must reach the Keycloak login form');

console.log('Hosted HTTPS, dashboard route, API authentication, and Keycloak login entry checks passed.');
