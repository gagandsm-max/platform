import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  emptyNotifySettings,
  loadNotifySettings,
  notifySettingsPath,
  notifyTestPath,
  parseNotifySettings,
  parseNotifyTest,
  saveNotifySettings,
  sendNotifyTest,
} from '../.test-dist/platform/alert-notify-settings.js';
import { demoSignedInPath } from '../.test-dist/platform/demo-mode.js';

const tenantId = '11111111-1111-4111-8111-111111111111';

const settings = {
  emailEnabled: true,
  smtpHost: 'smtp.example.test',
  smtpPort: 587,
  smtpStartTls: true,
  smtpUsername: 'mailer',
  mailLoginSet: true,
  mailFrom: 'alerts@example.test',
  mailTo: 'noc@example.test',
  webhookEnabled: false,
  webhookUrl: null,
};

test('notification settings paths stay on the tenant route', () => {
  assert.equal(notifySettingsPath(tenantId), `/api/v1/tenants/${tenantId}/alert-notifications`);
  assert.equal(notifyTestPath(tenantId), `/api/v1/tenants/${tenantId}/alert-notifications/test`);
});

test('settings parse refuses a returned mail login', () => {
  assert.equal(parseNotifySettings({ ...settings, smtpPassword: 'secret-login' }), null);
  assert.equal(parseNotifySettings({ ...settings, password: 'secret-login' }), null);
  const parsed = parseNotifySettings(settings);
  assert.equal(parsed?.mailLoginSet, true);
  assert.equal(parsed?.smtpUsername, 'mailer');
  assert.equal('smtpPassword' in (parsed ?? {}), false);
});

test('test result parse keeps the safe message', () => {
  assert.deepEqual(parseNotifyTest({ ok: false, message: 'The test email could not be sent.' }), {
    ok: false,
    message: 'The test email could not be sent.',
  });
  assert.equal(parseNotifyTest({ ok: true, message: 'sent', smtpPassword: 'secret-login' }), null);
});

test('settings reads treat refused and signed-out as failures', async () => {
  const refused = await loadNotifySettings(tenantId, new AbortController().signal, async () =>
    new Response('{}', { status: 404, headers: { 'content-type': 'application/json' } }),
  );
  assert.equal(refused.ok, false);
  if (!refused.ok) assert.equal(refused.kind, 'refused');

  const signedOut = await loadNotifySettings(tenantId, new AbortController().signal, async () =>
    new Response('{}', { status: 401, headers: { 'content-type': 'application/json' } }),
  );
  assert.equal(signedOut.ok, false);
  if (!signedOut.ok) assert.equal(signedOut.kind, 'signed-out');
});

test('save sends the mail login and the read-back omits it', async () => {
  let sent = '';
  const saved = await saveNotifySettings(
    tenantId,
    {
      ...emptyNotifySettings(),
      emailEnabled: true,
      smtpHost: 'smtp.example.test',
      smtpPort: '587',
      smtpUsername: 'mailer',
      smtpPassword: 'secret-login',
      mailFrom: 'alerts@example.test',
      mailTo: 'noc@example.test',
    },
    new AbortController().signal,
    async (_path, init) => {
      sent = String(init?.body ?? '');
      return new Response(JSON.stringify(settings), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      });
    },
  );
  assert.equal(saved.ok, true);
  assert.match(sent, /secret-login/);
  if (saved.ok) {
    assert.equal(saved.value.mailLoginSet, true);
    assert.equal(JSON.stringify(saved.value).includes('secret-login'), false);
  }
});

test('send test reports a rate limit in plain words', async () => {
  const limited = await sendNotifyTest(tenantId, new AbortController().signal, async () =>
    new Response('{}', { status: 429, headers: { 'content-type': 'application/json' } }),
  );
  assert.equal(limited.ok, false);
  if (!limited.ok) {
    assert.equal(limited.kind, 'limited');
    assert.equal(limited.message, 'Wait before sending another test.');
  }
});

test('save reports missing Core secret key clearly on HTTP 503', async () => {
  const blocked = await saveNotifySettings(
    tenantId,
    {
      emailEnabled: true,
      smtpHost: 'smtp.example.test',
      smtpPort: '587',
      smtpStartTls: true,
      smtpUsername: 'mailer',
      smtpPassword: 'secret-login',
      mailFrom: 'alerts@example.test',
      mailTo: 'noc@example.test',
      webhookEnabled: false,
      webhookUrl: '',
    },
    new AbortController().signal,
    async () =>
      new Response(
        JSON.stringify({ code: 'NCM_SECRET_KEY_UNAVAILABLE', message: 'No secret key is configured' }),
        { status: 503, headers: { 'content-type': 'application/json' } },
      ),
  );
  assert.equal(blocked.ok, false);
  if (!blocked.ok) {
    assert.equal(blocked.kind, 'unavailable');
    assert.match(blocked.message, /secret key is not configured/i);
  }
});

test('administration screen uses plain words and stays available in demo mode', () => {
  const screen = readFileSync(new URL('../src/components/AlertNotificationSettings.tsx', import.meta.url), 'utf8');
  const app = readFileSync(new URL('../src/App.tsx', import.meta.url), 'utf8');
  assert.match(screen, /Alert notifications/);
  assert.match(screen, /Send an email/);
  assert.match(screen, /Send a webhook/);
  assert.match(screen, /Save settings/);
  assert.match(screen, /Send a test/);
  assert.match(screen, /never shown/);
  assert.match(screen, /type="password"/);
  assert.doesNotMatch(screen, /settings\.smtpPassword/);
  assert.match(app, /destination\.id === 'administration'/);
  assert.match(app, /<AlertNotificationSettings \/>/);
  assert.equal(demoSignedInPath('/administration', true), '/administration');
  assert.equal(demoSignedInPath('/administration', false), '/administration');
});
