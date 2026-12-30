import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  ALL_PRIMARY_NAV_PRESENTATION_PERMISSIONS,
  ALL_WORKSPACE_PRESENTATION_PERMISSIONS,
  findWorkspaceByPath,
  primarySidebarDestinations,
  resolveAppRoute,
  searchablePrimaryNav,
  searchableWorkspaces,
} from '../.test-dist/platform/navigation.js';
import {
  demoDeviceDetailPath,
  demoHidesUnboundOverviewChrome,
  demoInitialTab,
  demoLandingPath,
  demoLandingTab,
  demoMenuWorkspaces,
  demoModeEnabled,
  demoSearchableWorkspaces,
  demoShellHidesPlaceholderActions,
  demoShouldHideEmptyMetricChart,
  demoSignedInPath,
  demoSignedInStatusNotice,
  demoSignedOutStatusNotice,
  demoVisibleTabs,
  readDemoDeviceSelection,
  readDemoModeFlag,
} from '../.test-dist/platform/demo-mode.js';
import { WORKSPACES } from '../.test-dist/platform/workspace-registry.js';

const access = {
  workspacePermissions: ALL_WORKSPACE_PRESENTATION_PERMISSIONS,
  primaryNavPermissions: ALL_PRIMARY_NAV_PRESENTATION_PERMISSIONS,
  multiTenant: false,
};

const workspace = (id) => {
  const found = WORKSPACES.find((entry) => entry.id === id);
  assert.ok(found, id);
  return found;
};

test('demo mode stays off unless the build flag is an explicit on value', () => {
  assert.equal(readDemoModeFlag(), undefined);
  assert.equal(demoModeEnabled(), false);
  assert.equal(demoModeEnabled(undefined), false);
  assert.equal(demoModeEnabled(''), false);
  assert.equal(demoModeEnabled('false'), false);
  assert.equal(demoModeEnabled('0'), false);
  assert.equal(demoModeEnabled('off'), false);
  assert.equal(demoModeEnabled('true'), true);
  assert.equal(demoModeEnabled('TRUE'), true);
  assert.equal(demoModeEnabled('1'), true);
  assert.equal(demoModeEnabled(' on '), true);
});

test('demo mode off leaves menu, search, routes and the post-sign-in path unchanged', () => {
  const sidebar = primarySidebarDestinations(access).map((destination) => destination.label);
  assert.ok(sidebar.includes('Home'));
  assert.ok(sidebar.length > 3);
  assert.equal(searchableWorkspaces(access, '').length, WORKSPACES.length);
  assert.ok(searchablePrimaryNav(access, '').length > 0);
  assert.equal(resolveAppRoute('/network-health-overview', access).kind, 'workspace');
  assert.equal(resolveAppRoute('/ncm-overview', access).kind, 'workspace');
  assert.equal(demoSignedInPath('/', false), '/');
  assert.equal(demoSignedInPath('/alert-console', false), '/alert-console');
  assert.deepEqual(workspace('ui-009').tabs[0], 'Overview');
});

test('demo mode on limits menu and command search to the three live screens', () => {
  const menu = demoMenuWorkspaces(access.workspacePermissions).map((entry) => entry.label);
  assert.deepEqual(menu, [
    'Network Health Overview',
    'Network Device Detail',
    'Alert Console',
  ]);
  const search = demoSearchableWorkspaces(access.workspacePermissions, '').map((entry) => entry.id);
  assert.deepEqual(search, ['ui-009', 'ui-010', 'ui-055']);
  assert.deepEqual(
    demoSearchableWorkspaces(access.workspacePermissions, 'alert').map((entry) => entry.id),
    ['ui-055'],
  );
  assert.equal(demoSearchableWorkspaces(access.workspacePermissions, 'ncm overview').length, 0);
  assert.equal(demoSearchableWorkspaces(access.workspacePermissions, 'UI-009').length, 0);
});

test('demo mode on hides tabs that have no live read and lands on Devices', () => {
  assert.deepEqual(demoVisibleTabs('ui-009', workspace('ui-009').tabs), ['Devices']);
  assert.deepEqual(demoVisibleTabs('ui-010', workspace('ui-010').tabs), [
    'Overview',
    'Interfaces',
    'Hardware',
  ]);
  assert.deepEqual(demoVisibleTabs('ui-055', workspace('ui-055').tabs), ['All', 'Assigned']);
  assert.equal(demoInitialTab('ui-009', workspace('ui-009').tabs), demoLandingTab());
  assert.equal(demoLandingTab(), 'Devices');
  assert.equal(demoLandingPath(), '/network-health-overview');
  assert.equal(demoSignedInPath('/', true), '/network-health-overview');
  assert.equal(demoLandingPath(), '/network-health-overview');
  assert.equal(findWorkspaceByPath('/ncm-overview')?.id, 'ui-062');
  assert.equal(resolveAppRoute('/ncm-overview', access).kind, 'workspace');
});

test('UI image build accepts VITE_DEMO_MODE and leaves it empty by default', () => {
  const dockerfile = readFileSync(new URL('../Dockerfile', import.meta.url), 'utf8');
  assert.match(dockerfile, /^ARG VITE_DEMO_MODE=$/m);
  assert.match(dockerfile, /^ENV VITE_DEMO_MODE=\$\{VITE_DEMO_MODE\}$/m);
  assert.match(dockerfile, /^RUN npm run build$/m);
  assert.doesNotMatch(dockerfile, /VITE_DEMO_MODE=true/);
  assert.doesNotMatch(dockerfile, /VITE_DEMO_MODE=1/);
});

test('demo mode on hides shell placeholder buttons and keeps them when off', () => {
  assert.equal(demoShellHidesPlaceholderActions(false), false);
  assert.equal(demoShellHidesPlaceholderActions(true), true);

  const shell = readFileSync(new URL('../src/components/AppShell.tsx', import.meta.url), 'utf8');
  assert.match(shell, /demoShellHidesPlaceholderActions\(demoMode\)/);
  for (const label of [
    'Notifications',
    'Help',
    'Time range',
    'Timezone',
    'Compare',
    'Auto-refresh',
    'Favorites / Recent',
    'Quick actions',
  ]) {
    assert.ok(shell.includes(label), `AppShell preserves ${label} when demo mode is off`);
  }
});

test('demo mode hides empty overview summary cards and links device rows when on', () => {
  assert.equal(demoHidesUnboundOverviewChrome(false, false), false);
  assert.equal(demoHidesUnboundOverviewChrome(false, true), false);
  assert.equal(demoHidesUnboundOverviewChrome(true, false), true);
  assert.equal(demoHidesUnboundOverviewChrome(true, true), false);

  const detailUrl = demoDeviceDetailPath('ent-42', 'ten-7', 2);
  assert.equal(detailUrl, '/network-device-detail?entityId=ent-42&tenantId=ten-7&page=2');
  assert.equal(resolveAppRoute(detailUrl, access).kind, 'workspace');
  assert.deepEqual(readDemoDeviceSelection('?entityId=ent-42&tenantId=ten-7&page=2'), {
    tenantId: 'ten-7',
    entityId: 'ent-42',
    page: 2,
  });
  assert.deepEqual(readDemoDeviceSelection(''), { tenantId: '', entityId: '', page: 1 });
  assert.deepEqual(readDemoDeviceSelection('?entityId=ent-1&page=bad'), {
    tenantId: '',
    entityId: 'ent-1',
    page: 1,
  });

  const layout = readFileSync(
    new URL('../src/components/health-overview/HealthOverviewLayout.tsx', import.meta.url),
    'utf8',
  );
  assert.match(layout, /demoHidesUnboundOverviewChrome\(demoModeEnabled\(\), model\.dataBound\)/);

  const demoHost = readFileSync(
    new URL('../src/components/DemoWorkspaceHost.tsx', import.meta.url),
    'utf8',
  );
  assert.match(demoHost, /onNavigatePath\(demoDeviceDetailPath\(device\.entityId, tenantId, page\)\)/);

  const deviceList = readFileSync(new URL('../src/components/DeviceList.tsx', import.meta.url), 'utf8');
  assert.match(deviceList, /className=\{onSelectDevice \? 'device-list__row--clickable' : undefined\}/);
});

test('demo mode hides empty CPU/memory charts and removes developer wording when on, preserves when off', () => {
  assert.equal(demoShouldHideEmptyMetricChart(false, 0, null), false);
  assert.equal(demoShouldHideEmptyMetricChart(false, 5, null), false);
  assert.equal(demoShouldHideEmptyMetricChart(true, 0, null), true);
  assert.equal(demoShouldHideEmptyMetricChart(true, 5, null), false);
  assert.equal(demoShouldHideEmptyMetricChart(true, 0, 'Telemetry unavailable'), false);

  assert.equal(
    demoSignedInStatusNotice(false),
    'Signed in. The tenant list comes from Core for this account.',
  );
  assert.equal(demoSignedInStatusNotice(true), null);
  assert.equal(
    demoSignedOutStatusNotice(false),
    'Signed out. Sign in to read tenant data. Core decides access.',
  );
  assert.equal(
    demoSignedOutStatusNotice(true),
    'Signed out. Sign in to view monitoring data.',
  );

  const charts = readFileSync(new URL('../src/components/DeviceCharts.tsx', import.meta.url), 'utf8');
  assert.match(charts, /demoShouldHideEmptyMetricChart\(demoMode, series\?\.points\.length \?\? 0, error\)/);
  assert.match(charts, /readDemoDeviceSelection\(locationSearch\)/);
});
