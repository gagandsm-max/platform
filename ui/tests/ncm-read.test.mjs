import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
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
  resolveNcmDeviceConfiguration,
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

const deviceUuid = (index) => `33333333-3333-4333-8333-${String(index).padStart(12, '0')}`;

const make51DevicesFetcher = ({ failEntityId = '', failStatus = 404 } = {}) => {
  const page1 = Array.from({ length: 50 }, (_, idx) => ({
    entityId: deviceUuid(idx + 1),
    displayName: `dev-${String(idx + 1).padStart(2, '0')}`,
    status: 'CURRENT',
    lastSuccessAt: '2026-12-30T00:00:00Z',
    versionCount: 2,
  }));
  const page2 = [
    {
      entityId: deviceUuid(51),
      displayName: 'dev-51',
      status: 'CURRENT',
      lastSuccessAt: '2026-12-30T02:00:00Z',
      versionCount: 2,
    },
  ];
  return async (path) => {
    const url = String(path);
    if (url.startsWith('/api/v1/tenants?')) {
      return json({
        items: [{ tenantId, name: 'default', mode: 'SINGLE', status: 'ACTIVE', timezone: 'UTC' }],
        page: 1,
        limit: 50,
        total: 1,
        hasMore: false,
      });
    }
    if (url === `/api/v1/tenants/${tenantId}/ncm/devices?page=1&limit=50`) {
      return json({ items: page1, page: 1, limit: 50, total: 51, hasMore: true });
    }
    if (url === `/api/v1/tenants/${tenantId}/ncm/devices?page=2&limit=50`) {
      return json({ items: page2, page: 2, limit: 50, total: 51, hasMore: false });
    }
    const versionsMatch = url.match(new RegExp(`^/api/v1/tenants/${tenantId}/entities/([^/]+)/configs$`));
    if (versionsMatch) {
      const targetEntity = versionsMatch[1];
      if (targetEntity === failEntityId) return json({ code: 'RESOURCE_NOT_FOUND' }, failStatus);
      return json([
        {
          configVersionId: versionId,
          entityId: targetEntity,
          scope: 'RUNNING',
          sizeBytes: 120,
          previousVersionId: olderId,
          capturedAt: '2026-12-30T02:00:00Z',
        },
        {
          configVersionId: olderId,
          entityId: targetEntity,
          scope: 'RUNNING',
          sizeBytes: 110,
          previousVersionId: null,
          capturedAt: '2026-12-30T01:00:00Z',
        },
      ]);
    }
    const contentMatch = url.match(new RegExp(`^/api/v1/tenants/${tenantId}/entities/([^/]+)/configs/([^/]+)$`));
    if (contentMatch) {
      const targetEntity = contentMatch[1];
      const targetVer = contentMatch[2];
      if (targetEntity === failEntityId) return json({ code: 'RESOURCE_NOT_FOUND' }, failStatus);
      return json({
        version: {
          configVersionId: targetVer,
          entityId: targetEntity,
          scope: 'RUNNING',
          sizeBytes: 120,
          previousVersionId: targetVer === versionId ? olderId : null,
          capturedAt: targetVer === versionId ? '2026-12-30T02:00:00Z' : '2026-12-30T01:00:00Z',
        },
        redactedContent: `hostname ${targetEntity === deviceUuid(51) ? 'dev-51' : 'dev-01'} version=${targetVer === versionId ? 'newest' : 'older'}\n`,
      });
    }
    throw new Error(`unexpected path: ${url}`);
  };
};

test('opens device beyond first 50 on its real page without substituting device 1', async () => {
  const state = await resolveNcmDeviceConfiguration(
    {
      tenantId,
      entityId: deviceUuid(51),
      devicePage: 1,
      viewVersionId: '',
      fromVersionId: '',
      toVersionId: '',
      tabPlan: ncmDeviceTabPlan('Current Configuration'),
    },
    new AbortController().signal,
    make51DevicesFetcher(),
  );
  assert.equal(state.kind, 'ready');
  if (state.kind === 'ready') {
    assert.equal(state.entityId, deviceUuid(51));
    assert.equal(state.devicePage, 2);
    assert.equal(state.devices[0].displayName, 'dev-51');
    assert.match(state.redactedContent ?? '', /hostname dev-51 version=newest/);
  }
});

test('never substitutes another device when the requested device cannot be read', async () => {
  const missingEntity = deviceUuid(999);
  const state = await resolveNcmDeviceConfiguration(
    {
      tenantId,
      entityId: missingEntity,
      devicePage: 1,
      viewVersionId: '',
      fromVersionId: '',
      toVersionId: '',
      tabPlan: ncmDeviceTabPlan('Current Configuration'),
    },
    new AbortController().signal,
    make51DevicesFetcher({ failEntityId: missingEntity, failStatus: 404 }),
  );
  assert.equal(state.kind, 'failed');
  if (state.kind === 'failed') {
    assert.equal(state.failure, 'refused');
    assert.equal(state.message, NCM_REFUSED);
    assert.equal(state.entityId, missingEntity);
  }
});

test('device list pagination exposes devices past page 1', async () => {
  const state = await resolveNcmDeviceConfiguration(
    {
      tenantId,
      entityId: '',
      devicePage: 2,
      viewVersionId: '',
      fromVersionId: '',
      toVersionId: '',
      tabPlan: ncmDeviceTabPlan('Current Configuration'),
    },
    new AbortController().signal,
    make51DevicesFetcher(),
  );
  assert.equal(state.kind, 'ready');
  if (state.kind === 'ready') {
    assert.equal(state.devicePage, 2);
    assert.equal(state.entityId, deviceUuid(51));
    assert.equal(state.devices[0].displayName, 'dev-51');
  }
});

test('Current Configuration always shows the newest version with capturedAt even after viewing an old version', async () => {
  const fetcher = make51DevicesFetcher();
  const versionsTabState = await resolveNcmDeviceConfiguration(
    {
      tenantId,
      entityId: deviceUuid(51),
      devicePage: 2,
      viewVersionId: olderId,
      fromVersionId: '',
      toVersionId: '',
      tabPlan: ncmDeviceTabPlan('Versions'),
    },
    new AbortController().signal,
    fetcher,
  );
  assert.equal(versionsTabState.kind, 'ready');
  if (versionsTabState.kind === 'ready') {
    assert.equal(versionsTabState.displayedVersion?.configVersionId, olderId);
    assert.equal(versionsTabState.displayedVersion?.capturedAt, '2026-12-30T01:00:00Z');
    assert.match(versionsTabState.redactedContent ?? '', /version=older/);
  }

  const currentTabState = await resolveNcmDeviceConfiguration(
    {
      tenantId,
      entityId: deviceUuid(51),
      devicePage: 2,
      viewVersionId: olderId,
      fromVersionId: '',
      toVersionId: '',
      tabPlan: ncmDeviceTabPlan('Current Configuration'),
    },
    new AbortController().signal,
    fetcher,
  );
  assert.equal(currentTabState.kind, 'ready');
  if (currentTabState.kind === 'ready') {
    assert.equal(currentTabState.displayedVersion?.configVersionId, versionId);
    assert.equal(currentTabState.displayedVersion?.capturedAt, '2026-12-30T02:00:00Z');
    assert.match(currentTabState.redactedContent ?? '', /version=newest/);
  }

  const componentSrc = fs.readFileSync(new URL('../src/components/DeviceConfiguration.tsx', import.meta.url), 'utf8');
  assert.match(componentSrc, /resolveNcmDeviceConfiguration/);
  assert.match(componentSrc, /state\.displayedVersion\.capturedAt/);
  assert.match(componentSrc, /Previous devices/);
  assert.match(componentSrc, /Next devices/);
});
