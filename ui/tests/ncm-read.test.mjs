import test from 'node:test';
import assert from 'node:assert/strict';
import {
  NCM_EMPTY_DEVICES,
  NCM_EMPTY_VERSIONS,
  NCM_REFUSED,
  NCM_SIGNED_OUT,
  classifyNcmStatus,
  lastBackupLabel,
  loadNcmDevices,
  loadNcmDiff,
  loadNcmVersionContent,
  loadNcmVersions,
  ncmDeviceTabPlan,
  ncmDevicesPath,
  ncmDiffPath,
  ncmOverviewTabPlan,
  ncmVersionPath,
  ncmVersionsPath,
  parseNcmDevicePage,
  parseNcmDiff,
  parseNcmVersionContent,
  parseNcmVersions,
} from '../.test-dist/platform/ncm-read.js';

const tenantId = '11111111-1111-4111-8111-111111111111';
const entityId = '33333333-3333-4333-8333-333333333333';
const versionId = '44444444-4444-4444-8444-444444444444';
const olderId = '55555555-5555-4555-8555-555555555555';

const device = {
  entityId,
  displayName: 'edge-1',
  status: 'CURRENT',
  lastSuccessAt: '2026-12-30T00:00:00Z',
  versionCount: 2,
};

const version = {
  configVersionId: versionId,
  entityId,
  scope: 'RUNNING',
  sizeBytes: 120,
  previousVersionId: olderId,
  capturedAt: '2026-12-30T00:00:00Z',
};

const json = (body, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

test('device page keeps backup status and last success separate', () => {
  const page = parseNcmDevicePage({ items: [device], page: 1, limit: 50, total: 1, hasMore: false });
  assert.equal(page?.items[0].status, 'CURRENT');
  assert.equal(page?.items[0].lastSuccessAt, '2026-12-30T00:00:00Z');
  assert.equal(parseNcmDevicePage({ items: [{ entityId }], page: 1, limit: 50, total: 1, hasMore: false }), null);
  assert.equal(lastBackupLabel(null), 'No successful backup');
});

test('read paths stay on the existing GET routes', () => {
  assert.equal(ncmDevicesPath(tenantId, 1), `/api/v1/tenants/${tenantId}/ncm/devices?page=1&limit=50`);
  assert.equal(ncmVersionsPath(tenantId, entityId), `/api/v1/tenants/${tenantId}/entities/${entityId}/configs`);
  assert.equal(
    ncmVersionPath(tenantId, entityId, versionId),
    `/api/v1/tenants/${tenantId}/entities/${entityId}/configs/${versionId}`,
  );
  assert.equal(
    ncmDiffPath(tenantId, olderId, versionId),
    `/api/v1/tenants/${tenantId}/ncm/diffs?from=${olderId}&to=${versionId}`,
  );
  for (const path of [
    ncmDevicesPath(tenantId, 1),
    ncmVersionsPath(tenantId, entityId),
    ncmVersionPath(tenantId, entityId, versionId),
    ncmDiffPath(tenantId, olderId, versionId),
  ]) {
    assert.equal(path.includes('/ncm/jobs'), false);
    assert.equal(path.includes('credential'), false);
  }
});

test('version content accepts only the redacted field', () => {
  const parsed = parseNcmVersionContent(
    { version, redactedContent: 'hostname edge-1\n<redacted:abcd1234>\n' },
    entityId,
    versionId,
  );
  assert.equal(parsed?.redactedContent, 'hostname edge-1\n<redacted:abcd1234>\n');
  assert.equal(
    parseNcmVersionContent({ version, content: 'enable secret leaked' }, entityId, versionId),
    null,
  );
  assert.equal(
    parseNcmVersionContent(
      { version, redactedContent: 'ok', content: 'enable secret leaked' },
      entityId,
      versionId,
    ),
    null,
  );
});

test('diff parser keeps the redacted unified diff and rejects a mismatched pair', () => {
  const parsed = parseNcmDiff(
    { from: olderId, to: versionId, unifiedDiff: '--- a\n+++ b\n-<redacted:1111aaaa>\n+<redacted:2222bbbb>\n' },
    olderId,
    versionId,
  );
  assert.match(parsed?.unifiedDiff ?? '', /<redacted:1111aaaa>/);
  assert.equal(parseNcmDiff({ from: versionId, to: olderId, unifiedDiff: 'x' }, olderId, versionId), null);
});

test('version list parser rejects a version from another device', () => {
  assert.equal(parseNcmVersions([version], entityId)?.length, 1);
  assert.equal(parseNcmVersions([{ ...version, entityId: tenantId }], entityId), null);
});

test('signed-out, refused, and error reads are not an empty backup estate', async () => {
  const signedOut = await loadNcmDevices(tenantId, 1, new AbortController().signal, async () => json({ code: 'AUTH_REQUIRED' }, 401));
  assert.equal(signedOut.ok, false);
  if (!signedOut.ok) {
    assert.equal(signedOut.kind, 'signed-out');
    assert.equal(signedOut.message, NCM_SIGNED_OUT);
  }
  const refused = await loadNcmVersions(tenantId, entityId, new AbortController().signal, async () => json({ code: 'RESOURCE_NOT_FOUND' }, 404));
  assert.equal(refused.ok, false);
  if (!refused.ok) {
    assert.equal(refused.kind, 'refused');
    assert.equal(refused.message, NCM_REFUSED);
  }
  const forbidden = await loadNcmVersionContent(
    tenantId,
    entityId,
    versionId,
    new AbortController().signal,
    async () => json({ code: 'denied' }, 403),
  );
  assert.equal(forbidden.ok, false);
  if (!forbidden.ok) assert.equal(forbidden.kind, 'refused');
  const failed = await loadNcmDiff(tenantId, olderId, versionId, new AbortController().signal, async () => new Response('no', { status: 503 }));
  assert.equal(failed.ok, false);
  if (!failed.ok) assert.equal(failed.kind, 'unavailable');
  assert.equal(classifyNcmStatus(401), 'signed-out');
  assert.equal(classifyNcmStatus(404), 'refused');
});

test('an authorized empty device or version read is a normal empty state', async () => {
  const devices = await loadNcmDevices(tenantId, 1, new AbortController().signal, async () =>
    json({ items: [], page: 1, limit: 50, total: 0, hasMore: false }),
  );
  assert.equal(devices.ok, true);
  if (devices.ok) assert.equal(devices.value.items.length, 0);
  const versions = await loadNcmVersions(tenantId, entityId, new AbortController().signal, async () => json([]));
  assert.equal(versions.ok, true);
  if (versions.ok) assert.equal(versions.value.length, 0);
  assert.match(NCM_EMPTY_DEVICES, /normal state/);
  assert.match(NCM_EMPTY_VERSIONS, /normal state/);
  assert.doesNotMatch(NCM_EMPTY_DEVICES, /refused|signed out|failed/i);
});

test('a successful content read returns redacted text and does not call a write route', async () => {
  const seen = [];
  const result = await loadNcmVersionContent(
    tenantId,
    entityId,
    versionId,
    new AbortController().signal,
    async (path, init) => {
      seen.push({ path, method: init?.method });
      return json({ version, redactedContent: '<redacted:abcd1234>\n' });
    },
  );
  assert.equal(result.ok, true);
  if (result.ok) assert.equal(result.value.redactedContent, '<redacted:abcd1234>\n');
  assert.deepEqual(seen, [{ path: ncmVersionPath(tenantId, entityId, versionId), method: 'GET' }]);
});

test('unsupported NCM tabs stay unavailable', () => {
  assert.deepEqual(ncmOverviewTabPlan('Devices'), { kind: 'devices' });
  assert.equal(ncmOverviewTabPlan('Compliance').kind, 'unavailable');
  assert.deepEqual(ncmDeviceTabPlan('Diff'), { kind: 'diff' });
  assert.equal(ncmDeviceTabPlan('Jobs').kind, 'unavailable');
});
