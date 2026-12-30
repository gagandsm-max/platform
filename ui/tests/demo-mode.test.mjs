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
  demoInitialTab,
  demoLandingPath,
  demoLandingTab,
  demoMenuWorkspaces,
  demoModeEnabled,
  demoSearchableWorkspaces,
  demoSignedInPath,
  demoVisibleTabs,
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
