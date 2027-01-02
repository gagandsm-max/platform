import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { build as viteBuild } from 'vite';
import react from '@vitejs/plugin-react';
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
  demoAlertEmptyState,
  demoAlertGenerationNotice,
  demoDeviceDetailPath,
  demoFailureText,
  demoHidesUnboundOverviewChrome,
  demoInitialTab,
  demoInterfaceTruncationNotice,
  demoLandingPath,
  demoLandingTab,
  demoMenuPrimaryDestinations,
  demoMenuWorkspaces,
  demoModeEnabled,
  demoNcmDeviceNotice,
  demoNcmOverviewNotice,
  demoObservationStatusText,
  demoPrimaryLabel,
  demoSearchablePrimaryDestinations,
  demoSearchableWorkspaces,
  demoShellHidesPlaceholderActions,
  demoShouldHideEmptyMetricChart,
  demoShouldShowNoHourlyData,
  demoSignedInPath,
  demoSignedInStatusNotice,
  demoSignedOutStatusNotice,
  demoTenantTruncationNotice,
  demoVisibleTabs,
  readDemoDeviceSelection,
  readDemoModeFlag,
} from '../.test-dist/platform/demo-mode.js';
import { ALERT_EMPTY_STATE } from '../.test-dist/platform/alert-read.js';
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

test('demo mode on limits menu and command search to the seven live screens including incidents, Top Talkers and NCM', () => {
  const menu = demoMenuWorkspaces(access.workspacePermissions).map((entry) => entry.label);
  assert.deepEqual(menu, [
    'Network Health Overview',
    'Network Device Detail',
    'Alert Console',
    'Incident Console',
    'Network Flow / Traffic Analytics',
    'NCM Overview',
    'Device Configuration',
  ]);
  const search = demoSearchableWorkspaces(access.workspacePermissions, '').map((entry) => entry.id);
  assert.deepEqual(search, ['ui-009', 'ui-010', 'ui-055', 'ui-056', 'ui-017', 'ui-062', 'ui-063']);
  assert.deepEqual(
    demoSearchableWorkspaces(access.workspacePermissions, 'alert').map((entry) => entry.id),
    ['ui-055', 'ui-056'],
  );
  assert.deepEqual(
    demoSearchableWorkspaces(access.workspacePermissions, 'ncm overview').map((entry) => entry.id),
    ['ui-062'],
  );
  assert.deepEqual(
    demoSearchableWorkspaces(access.workspacePermissions, 'device configuration').map((entry) => entry.id),
    ['ui-063'],
  );
  assert.deepEqual(
    demoSearchableWorkspaces(access.workspacePermissions, 'backup').map((entry) => entry.id),
    ['ui-062'],
  );
  const primaryDemo = demoMenuPrimaryDestinations(access.primaryNavPermissions);
  assert.deepEqual(primaryDemo.map((entry) => entry.id), ['administration']);
  assert.deepEqual(primaryDemo.map((entry) => demoPrimaryLabel(entry)), ['Alert notifications']);
  assert.deepEqual(
    demoSearchablePrimaryDestinations(access.primaryNavPermissions, 'alert notifications').map((e) => e.id),
    ['administration'],
  );
  assert.equal(demoSearchablePrimaryDestinations(access.primaryNavPermissions, 'backup').length, 0);
  assert.equal(demoSearchableWorkspaces(access.workspacePermissions, 'UI-009').length, 0);
  assert.equal(demoSearchableWorkspaces(access.workspacePermissions, 'UI-062').length, 0);
  assert.equal(demoSearchableWorkspaces(access.workspacePermissions, 'UI-063').length, 0);
});

test('demo mode on hides tabs that have no live read and lands on Devices', () => {
  assert.deepEqual(demoVisibleTabs('ui-009', workspace('ui-009').tabs), ['Devices']);
  assert.deepEqual(demoVisibleTabs('ui-010', workspace('ui-010').tabs), [
    'Overview',
    'Interfaces',
    'Hardware',
  ]);
  assert.deepEqual(demoVisibleTabs('ui-055', workspace('ui-055').tabs), ['All', 'Assigned']);
  assert.deepEqual(
    demoSearchableWorkspaces(access.workspacePermissions, 'top talkers').map((entry) => entry.id),
    ['ui-017'],
  );
  assert.deepEqual(demoVisibleTabs('ui-017', workspace('ui-017').tabs), [
    'Conversations',
    'Sources',
    'Destinations',
    'Protocols',
  ]);
  assert.deepEqual(demoVisibleTabs('ui-056', workspace('ui-056').tabs), ['Open', 'Resolved']);
  assert.deepEqual(demoVisibleTabs('ui-062', workspace('ui-062').tabs), ['Overview']);
  assert.deepEqual(demoVisibleTabs('ui-063', workspace('ui-063').tabs), [
    'Current Configuration',
    'Versions',
    'Diff',
  ]);
  assert.equal(demoInitialTab('ui-009', workspace('ui-009').tabs), demoLandingTab());
  assert.equal(demoLandingTab(), 'Devices');
  assert.equal(demoLandingPath(), '/network-health-overview');
  assert.equal(demoSignedInPath('/', true), '/network-health-overview');
  assert.equal(demoLandingPath(), '/network-health-overview');
  assert.equal(findWorkspaceByPath('/ncm-overview')?.id, 'ui-062');
  assert.equal(findWorkspaceByPath('/device-configuration')?.id, 'ui-063');
  assert.equal(resolveAppRoute('/ncm-overview', access).kind, 'workspace');
  assert.equal(resolveAppRoute('/device-configuration', access).kind, 'workspace');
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
  assert.match(charts, /No data in the last hour\./);

  const demoCss = readFileSync(new URL('../src/demo-mode.css', import.meta.url), 'utf8');
  assert.doesNotMatch(demoCss, /health-overview__state-banner/);
});

test('demo mode replaces developer wording and qualityNote with plain state/truncation copy and keeps truncation warnings', () => {
  assert.equal(demoObservationStatusText('OK', 'FRESH', false), 'Data is up to date.');
  assert.equal(
    demoObservationStatusText('OK', 'FRESH', true),
    'Data is up to date. Showing the latest samples only (truncated).',
  );
  assert.equal(
    demoObservationStatusText('MONITORING_DEGRADED', 'FRESH', false),
    'Data quality is degraded.',
  );
  assert.equal(
    demoObservationStatusText('MONITORING_DEGRADED', 'STALE', true),
    'Data quality is degraded and outdated. Showing the latest samples only (truncated).',
  );
  assert.equal(demoObservationStatusText('UNKNOWN', 'FRESH', false), 'Data quality is unknown.');
  assert.equal(demoObservationStatusText('STALE', 'STALE', false), 'Data is outdated.');
  assert.equal(demoObservationStatusText('NO_DATA', 'MISSING', false), 'No data in the last hour.');

  assert.equal(
    demoFailureText('Core rejected the alert read.', 'unauthorized', 'alerts', false),
    'Core rejected the alert read.',
  );
  assert.equal(
    demoFailureText('Core rejected the alert read.', 'unauthorized', 'alerts', true),
    'Sign in to view alerts.',
  );
  assert.equal(
    demoFailureText('Core returned an invalid payload.', 'invalid', 'configuration', true),
    'Received unexpected configuration data.',
  );

  assert.equal(demoTenantTruncationNotice(false), 'Only the first page of authorized tenants is listed.');
  assert.equal(demoTenantTruncationNotice(true), 'Only the first page of tenants is shown.');
  assert.equal(demoInterfaceTruncationNotice(false), ' Core truncated the interface list.');
  assert.equal(demoInterfaceTruncationNotice(true), ' Only part of the interface list is shown (truncated).');

  assert.match(demoAlertGenerationNotice(false), /Core raises and clears/);
  assert.doesNotMatch(demoAlertGenerationNotice(true), /Core|qualified measurements|all-clear/);
  assert.equal(demoAlertEmptyState(false), ALERT_EMPTY_STATE);
  assert.doesNotMatch(demoAlertEmptyState(true), /Core|authorized/);

  assert.match(demoNcmOverviewNotice(false), /Core returns it redacted/);
  assert.doesNotMatch(demoNcmOverviewNotice(true), /Core/);
  assert.match(demoNcmOverviewNotice(true), /redacted/);

  assert.match(demoNcmDeviceNotice(false), /Core returned them/);
  assert.doesNotMatch(demoNcmDeviceNotice(true), /Core/);
  assert.match(demoNcmDeviceNotice(true), /redacted/);

  assert.equal(demoShouldShowNoHourlyData(false, true, 0, null, 0, null), false);
  assert.equal(demoShouldShowNoHourlyData(true, false, 0, null, 0, null), false);
  assert.equal(demoShouldShowNoHourlyData(true, true, 0, null, 0, null), true);
  assert.equal(demoShouldShowNoHourlyData(true, true, 3, null, 0, null), false);
  assert.equal(demoShouldShowNoHourlyData(true, true, 0, null, 2, null), false);
  assert.equal(demoShouldShowNoHourlyData(true, true, 0, 'error', 0, null), false);
});

const compileSsrEntry = async (entryRelative, flag, outName) => {
  const uiRoot = fileURLToPath(new URL('..', import.meta.url));
  const result = await viteBuild({
    root: uiRoot,
    configFile: false,
    logLevel: 'silent',
    plugins: [react()],
    define: {
      'import.meta.env.VITE_DEMO_MODE': JSON.stringify(flag),
    },
    build: {
      write: false,
      ssr: entryRelative,
      rollupOptions: {
        external: ['react', 'react-dom', 'react-dom/server', 'react/jsx-runtime'],
      },
    },
  });
  const chunk = Array.isArray(result) ? result[0].output[0] : result.output[0];
  const outPath = fileURLToPath(new URL(`../.test-dist/${outName}`, import.meta.url));
  writeFileSync(outPath, chunk.code, 'utf8');
  return import(pathToFileURL(outPath).href);
};

test('rendered screens honor demo mode on and preserve original behavior when demo mode is off', async () => {
  const [shellOnMod, shellOffMod, pageOnMod, pageOffMod, chartsOnMod, chartsOffMod] = await Promise.all([
    compileSsrEntry('src/components/AppShell.tsx', 'true', 'render-shell-on.mjs'),
    compileSsrEntry('src/components/AppShell.tsx', '', 'render-shell-off.mjs'),
    compileSsrEntry('src/components/WorkspacePage.tsx', 'true', 'render-page-on.mjs'),
    compileSsrEntry('src/components/WorkspacePage.tsx', '', 'render-page-off.mjs'),
    compileSsrEntry('src/components/DeviceCharts.tsx', 'true', 'render-charts-on.mjs'),
    compileSsrEntry('src/components/DeviceCharts.tsx', '', 'render-charts-off.mjs'),
  ]);

  const shellProps = {
    access,
    activeWorkspace: workspace('ui-062'),
    onNavigatePrimary: () => {},
    onNavigateWorkspace: () => {},
    theme: 'system',
    onThemeChange: () => {},
    density: 'comfortable',
    onDensityChange: () => {},
    sessionLabel: 'Signed in',
    sessionAction: 'sign-out',
    onSessionAction: () => {},
  };

  const shellOnHtml = renderToStaticMarkup(
    createElement(shellOnMod.AppShell, shellProps, createElement('div', null, 'Body')),
  );
  for (const label of [
    'Network Health Overview',
    'Network Device Detail',
    'Alert Console',
    'Incident Console',
    'Network Flow / Traffic Analytics',
    'NCM Overview',
    'Device Configuration',
    'Alert notifications',
    'Govern',
    'Platform',
  ]) {
    assert.ok(shellOnHtml.includes(label), `demo shell includes ${label}`);
  }
  for (const hidden of [
    'Notifications',
    'Help',
    'Time range',
    'Timezone',
    'Compare',
    'Auto-refresh',
    'Favorites / Recent',
    'Quick actions',
    'UI-062',
  ]) {
    assert.equal(shellOnHtml.includes(hidden), false, `demo shell hides ${hidden}`);
  }

  const shellOffHtml = renderToStaticMarkup(
    createElement(shellOffMod.AppShell, shellProps, createElement('div', null, 'Body')),
  );
  assert.ok(shellOffHtml.includes('Platform'));
  assert.ok(shellOffHtml.includes('Home'));
  assert.ok(shellOffHtml.includes('Notifications'));
  assert.ok(shellOffHtml.includes('Quick actions'));

  const visibleText = (html) => html.replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ');

  const renderWorkspace = (mod, id) =>
    renderToStaticMarkup(
      createElement(mod.WorkspacePage, {
        workspace: workspace(id),
        access,
        locationSearch: '',
        onNavigate: () => {},
        onNavigatePath: () => {},
      }),
    );

  // Alert Console (ui-055): demo on removes Core wording and hides unavailable tabs; demo off preserves them.
  const alertOnHtml = renderWorkspace(pageOnMod, 'ui-055');
  const alertOnText = visibleText(alertOnHtml);
  assert.ok(alertOnHtml.includes('data-demo-screen="true"'));
  assert.ok(alertOnText.includes('Threshold alerts are evaluated automatically'));
  assert.ok(alertOnText.includes('Loading alerts...'));
  assert.ok(alertOnText.includes('Assigned'));
  assert.equal(alertOnText.includes('Unacknowledged'), false);
  assert.equal(alertOnText.includes('Core'), false);
  assert.equal(alertOnText.includes('UI-055'), false);
  assert.equal(alertOnText.includes('Capability pending'), false);

  const alertOffHtml = renderWorkspace(pageOffMod, 'ui-055');
  const alertOffText = visibleText(alertOffHtml);
  assert.ok(alertOffText.includes('UI-055'));
  assert.ok(alertOffText.includes('Capability pending'));
  assert.ok(alertOffText.includes('Core raises and clears threshold alerts'));
  assert.ok(alertOffText.includes('Reading the authorized alert list from Core.'));
  assert.ok(alertOffText.includes('Unacknowledged'));

  const flowOnHtml = renderWorkspace(pageOnMod, 'ui-017');
  const flowOnText = visibleText(flowOnHtml);
  assert.ok(flowOnHtml.includes('data-demo-screen="true"'));
  assert.ok(flowOnHtml.includes('data-flow-talkers-state="loading"'));
  assert.ok(flowOnText.includes('Loading top talkers...'));
  assert.equal(flowOnText.includes('Traffic Matrix'), false);
  assert.equal(flowOnText.includes('UI-017'), false);
  assert.equal(flowOnText.includes('Core'), false);
  const flowOffHtml = renderWorkspace(pageOffMod, 'ui-017');
  assert.ok(flowOffHtml.includes('data-flow-talkers-state="loading"'));
  assert.ok(visibleText(flowOffHtml).includes('Traffic Matrix'));

  // NCM Overview (ui-062) & Device Configuration (ui-063): demo on uses same wording/button rules.
  const ncmOverviewOnHtml = renderWorkspace(pageOnMod, 'ui-062');
  const ncmOverviewOnText = visibleText(ncmOverviewOnHtml);
  assert.ok(ncmOverviewOnHtml.includes('data-demo-screen="true"'));
  assert.ok(ncmOverviewOnText.includes('Read-only backup status. Configuration text is shown redacted.'));
  assert.ok(ncmOverviewOnText.includes('Loading backup devices...'));
  assert.equal(ncmOverviewOnText.includes('Compliance'), false);
  assert.equal(ncmOverviewOnText.includes('UI-062'), false);
  assert.equal(ncmOverviewOnText.includes('Capability pending'), false);
  assert.equal(ncmOverviewOnText.includes('Core'), false);

  const ncmOverviewOffText = visibleText(renderWorkspace(pageOffMod, 'ui-062'));
  assert.ok(ncmOverviewOffText.includes('UI-062'));
  assert.ok(ncmOverviewOffText.includes('Capability pending'));
  assert.ok(ncmOverviewOffText.includes('Core returns it redacted'));

  const ncmDeviceOnHtml = renderWorkspace(pageOnMod, 'ui-063');
  const ncmDeviceOnText = visibleText(ncmDeviceOnHtml);
  assert.ok(ncmDeviceOnHtml.includes('data-demo-screen="true"'));
  assert.ok(ncmDeviceOnText.includes('Current Configuration'));
  assert.ok(ncmDeviceOnText.includes('Versions'));
  assert.ok(ncmDeviceOnText.includes('Diff'));
  assert.ok(ncmDeviceOnText.includes('Read-only redacted configuration versions and diffs.'));
  assert.equal(ncmDeviceOnText.includes('Compliance'), false);
  assert.equal(ncmDeviceOnText.includes('UI-063'), false);
  assert.equal(ncmDeviceOnText.includes('Capability pending'), false);
  assert.equal(ncmDeviceOnText.includes('Core'), false);

  const ncmDeviceOffText = visibleText(renderWorkspace(pageOffMod, 'ui-063'));
  assert.ok(ncmDeviceOffText.includes('UI-063'));
  assert.ok(ncmDeviceOffText.includes('Capability pending'));
  assert.ok(ncmDeviceOffText.includes('Core returned them'));

  // Network Health Overview (ui-009) & Network Device Detail (ui-010)
  const overviewOnHtml = renderWorkspace(pageOnMod, 'ui-009');
  const overviewOnText = visibleText(overviewOnHtml);
  assert.ok(overviewOnHtml.includes('data-demo-screen="true"'));
  assert.ok(overviewOnText.includes('Devices'));
  assert.equal(overviewOnText.includes('Evidence safeguards'), false);
  assert.equal(overviewOnText.includes('UI-009'), false);
  assert.equal(overviewOnText.includes('Core'), false);

  const detailOnHtml = renderWorkspace(pageOnMod, 'ui-010');
  const detailOnText = visibleText(detailOnHtml);
  assert.ok(detailOnHtml.includes('data-demo-screen="true"'));
  assert.ok(detailOnText.includes('Loading device telemetry...'));
  assert.equal(detailOnText.includes('UI-010'), false);
  assert.equal(detailOnText.includes('Core'), false);

  // SeriesChart: demo on replaces internal qualityNote with plain state/truncated text; demo off preserves it.
  const degradedSeries = {
    metricId: 'system.cpu.utilization',
    observationState: 'MONITORING_DEGRADED',
    freshness: 'STALE',
    qualityNote: 'Bounded observations returned from canonical view.',
    truncated: true,
    points: [{ timestamp: '2026-12-31T00:00:00Z', value: 42 }],
  };
  const seriesOnHtml = renderToStaticMarkup(
    createElement(chartsOnMod.SeriesChart, {
      title: 'CPU utilization',
      series: degradedSeries,
      error: null,
      demoMode: true,
    }),
  );
  assert.ok(seriesOnHtml.includes('Data quality is degraded and outdated. Showing the latest samples only (truncated).'));
  assert.equal(seriesOnHtml.includes('Bounded observations returned from canonical view.'), false);
  assert.equal(seriesOnHtml.includes('MONITORING_DEGRADED'), false);
  assert.equal(seriesOnHtml.includes('Core'), false);

  const seriesOffHtml = renderToStaticMarkup(
    createElement(chartsOffMod.SeriesChart, {
      title: 'CPU utilization',
      series: degradedSeries,
      error: null,
      demoMode: false,
    }),
  );
  assert.ok(seriesOffHtml.includes('Observation state MONITORING_DEGRADED. Freshness STALE.'));
  assert.ok(seriesOffHtml.includes('Core truncated this window.'));
  assert.ok(seriesOffHtml.includes('Bounded observations returned from canonical view.'));
});
