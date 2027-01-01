import test from 'node:test';
import assert from 'node:assert/strict';
import {
  beginLogin,
  clearSessionMemory,
  completeLogin,
  currentAccessToken,
  parseOidcConfig,
  pkceChallenge,
  sessionView,
  signOut,
} from '../.test-dist/platform/oidc-session.js';
import { getJson } from '../.test-dist/platform/entity-read.js';

const config = parseOidcConfig({
  issuer: 'https://keycloak:8443/realms/poc-lab',
  audience: 'platform-core-api',
  clientId: 'poc-lab-ui',
  redirectUri: 'https://127.0.0.1:41300/oidc/callback',
  postLogoutRedirectUri: 'https://127.0.0.1:41300/',
  authorizationEndpoint: 'https://127.0.0.1:41300/idp/realms/poc-lab/protocol/openid-connect/auth',
  tokenEndpoint: 'https://127.0.0.1:41300/idp/realms/poc-lab/protocol/openid-connect/token',
  endSessionEndpoint: 'https://127.0.0.1:41300/idp/realms/poc-lab/protocol/openid-connect/logout',
});

const memoryStorage = () => {
  const data = new Map();
  return {
    getItem: (key) => (data.has(key) ? data.get(key) : null),
    setItem: (key, value) => { data.set(key, String(value)); },
    removeItem: (key) => { data.delete(key); },
  };
};

const jwt = (payload) => {
  const encode = (value) => Buffer.from(JSON.stringify(value)).toString('base64url');
  return `${encode({ alg: 'none' })}.${encode(payload)}.sig`;
};

test.beforeEach(() => {
  clearSessionMemory();
});

test('lab config rejects a redirect on another origin and keeps the Core issuer', () => {
  assert.equal(config?.issuer, 'https://keycloak:8443/realms/poc-lab');
  assert.equal(config?.audience, 'platform-core-api');
  assert.equal(parseOidcConfig({
    ...config,
    redirectUri: 'https://ui.example/oidc/callback',
  }), null);
});

test('installed config accepts one HTTPS origin and rejects mixed or cleartext endpoints', () => {
  const installed = {
    issuer: 'https://keycloak:8443/realms/platform',
    audience: 'platform-core-api',
    clientId: 'platform-ui',
    redirectUri: 'https://ui.example:443/oidc/callback',
    postLogoutRedirectUri: 'https://ui.example:443/',
    authorizationEndpoint: 'https://ui.example:443/idp/realms/platform/protocol/openid-connect/auth',
    tokenEndpoint: 'https://ui.example:443/idp/realms/platform/protocol/openid-connect/token',
    endSessionEndpoint: 'https://ui.example:443/idp/realms/platform/protocol/openid-connect/logout',
  };
  assert.equal(parseOidcConfig(installed)?.redirectUri, installed.redirectUri);
  assert.equal(parseOidcConfig({
    ...installed,
    tokenEndpoint: 'https://127.0.0.1:443/idp/realms/platform/protocol/openid-connect/token',
  }), null);
  assert.equal(parseOidcConfig({
    ...installed,
    redirectUri: 'http://ui.example:443/oidc/callback',
  }), null);
  assert.equal(parseOidcConfig({
    ...installed,
    redirectUri: 'https://user:secret@ui.example:443/oidc/callback',
  }), null);
});

test('signed-out reads send no bearer token', async () => {
  let authorization = 'missing';
  const result = await getJson('/api/v1/tenants?page=1&limit=50', new AbortController().signal, async (_path, init) => {
    authorization = init?.headers?.Authorization ?? null;
    return new Response('', { status: 401 });
  });
  assert.equal(authorization, null);
  assert.equal(result.ok, false);
  if (!result.ok) assert.equal(result.kind, 'unauthorized');
  assert.equal(sessionView(true).kind, 'signed-out');
});

test('signed-in reads send the in-memory bearer token', async () => {
  const storage = memoryStorage();
  const loginUrl = await beginLogin(config, storage, '/');
  const started = new URL(loginUrl);
  assert.equal(started.searchParams.get('code_challenge_method'), 'S256');
  assert.equal(started.searchParams.get('redirect_uri'), config.redirectUri);
  const transaction = JSON.parse(storage.getItem('platform.oidc.login'));
  assert.equal(started.searchParams.get('code_challenge'), await pkceChallenge(transaction.verifier));
  const access = jwt({
    iss: config.issuer,
    aud: config.audience,
    exp: Math.floor(Date.now() / 1000) + 300,
  });
  const id = jwt({
    iss: config.issuer,
    aud: config.clientId,
    nonce: transaction.nonce,
    exp: Math.floor(Date.now() / 1000) + 300,
  });
  const result = await completeLogin(
    config,
    storage,
    `?code=lab-code&state=${transaction.state}`,
    async (url, init) => {
      assert.equal(String(url), config.tokenEndpoint);
      assert.equal(String(init.body).includes('lab-code'), true);
      assert.equal(String(init.body).includes(transaction.verifier), true);
      assert.equal(String(init.body).includes('client_secret'), false);
      return new Response(JSON.stringify({
        token_type: 'Bearer',
        access_token: access,
        id_token: id,
      }), { status: 200, headers: { 'Content-Type': 'application/json' } });
    },
  );
  assert.equal(result.kind, 'signed-in');
  assert.equal(currentAccessToken(), access);
  let authorization = null;
  await getJson('/api/v1/tenants?page=1&limit=50', new AbortController().signal, async (_path, init) => {
    authorization = init?.headers?.Authorization ?? null;
    return new Response(JSON.stringify({ items: [], page: 1, limit: 50, total: 0, hasMore: false }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    });
  });
  assert.equal(authorization, `Bearer ${access}`);
  assert.equal(storage.getItem('platform.oidc.login'), null);
  assert.equal(storage.getItem(access), null);
});

test('an expired access token is cleared and is not sent', async () => {
  const storage = memoryStorage();
  await beginLogin(config, storage, '/alerts');
  const transaction = JSON.parse(storage.getItem('platform.oidc.login'));
  const expired = jwt({
    iss: config.issuer,
    aud: config.audience,
    exp: Math.floor(Date.now() / 1000) - 5,
  });
  const result = await completeLogin(
    config,
    storage,
    `?code=lab-code&state=${transaction.state}`,
    async () => new Response(JSON.stringify({ token_type: 'Bearer', access_token: expired }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }),
  );
  assert.equal(result.kind, 'signed-out');
  if (result.kind === 'signed-out') assert.equal(result.reason, 'expired');
  assert.equal(currentAccessToken(), null);
  assert.equal(sessionView(true).kind, 'signed-out');
});

test('a refused callback or wrong audience stores no token', async () => {
  const storage = memoryStorage();
  await beginLogin(config, storage, '/');
  const refused = await completeLogin(config, storage, '?error=access_denied&state=nope');
  assert.equal(refused.kind, 'signed-out');
  if (refused.kind === 'signed-out') assert.equal(refused.reason, 'refused');
  assert.equal(currentAccessToken(), null);

  await beginLogin(config, storage, '/');
  const transaction = JSON.parse(storage.getItem('platform.oidc.login'));
  const wrongAudience = jwt({
    iss: config.issuer,
    aud: 'other-api',
    exp: Math.floor(Date.now() / 1000) + 300,
  });
  const rejected = await completeLogin(
    config,
    storage,
    `?code=lab-code&state=${transaction.state}`,
    async () => new Response(JSON.stringify({
      token_type: 'Bearer',
      access_token: wrongAudience,
      id_token: jwt({
        iss: config.issuer,
        aud: config.clientId,
        nonce: transaction.nonce,
        exp: Math.floor(Date.now() / 1000) + 300,
      }),
    }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }),
  );
  assert.equal(rejected.kind, 'signed-out');
  assert.equal(currentAccessToken(), null);
  const logout = signOut(config);
  assert.equal(logout?.includes('client_secret'), false);
});

test('refuses missing state, wrong state, wrong nonce, wrong issuer, and wrong id token audience', async () => {
  const validAccess = (overrides = {}) => jwt({
    iss: config.issuer,
    aud: config.audience,
    exp: Math.floor(Date.now() / 1000) + 300,
    ...overrides,
  });
  const validId = (nonce, overrides = {}) => jwt({
    iss: config.issuer,
    aud: config.clientId,
    nonce,
    exp: Math.floor(Date.now() / 1000) + 300,
    ...overrides,
  });

  // Missing state
  {
    const storage = memoryStorage();
    await beginLogin(config, storage, '/');
    const res = await completeLogin(config, storage, '?code=lab-code');
    assert.deepEqual(res, { kind: 'signed-out', reason: 'refused', returnPath: '/' });
    assert.equal(currentAccessToken(), null);
  }

  // Wrong state without error parameter
  {
    const storage = memoryStorage();
    await beginLogin(config, storage, '/');
    const res = await completeLogin(config, storage, '?code=lab-code&state=wrong-state');
    assert.deepEqual(res, { kind: 'signed-out', reason: 'refused', returnPath: '/' });
    assert.equal(currentAccessToken(), null);
  }

  // Wrong nonce, wrong issuer (access/id), wrong/missing ID token audience
  for (const [label, makeTokens] of [
    ['wrong nonce', (nonce) => ({ access_token: validAccess(), id_token: validId(`${nonce}-other`) })],
    ['wrong access issuer', (nonce) => ({ access_token: validAccess({ iss: 'https://other:8443/realms/poc-lab' }), id_token: validId(nonce) })],
    ['wrong id issuer', (nonce) => ({ access_token: validAccess(), id_token: validId(nonce, { iss: 'https://other:8443/realms/poc-lab' }) })],
    ['wrong id audience', (nonce) => ({ access_token: validAccess(), id_token: validId(nonce, { aud: 'other-client' }) })],
    ['missing id audience', (nonce) => ({ access_token: validAccess(), id_token: jwt({ iss: config.issuer, nonce, exp: Math.floor(Date.now() / 1000) + 300 }) })],
  ]) {
    const storage = memoryStorage();
    await beginLogin(config, storage, '/');
    const tx = JSON.parse(storage.getItem('platform.oidc.login'));
    const tokens = makeTokens(tx.nonce);
    const res = await completeLogin(
      config,
      storage,
      `?code=lab-code&state=${tx.state}`,
      async () => new Response(JSON.stringify({ token_type: 'Bearer', ...tokens }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    assert.equal(res.kind, 'signed-out', label);
    assert.equal(res.reason, 'refused', label);
    assert.equal(currentAccessToken(), null, label);
  }
});
