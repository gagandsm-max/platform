/**
 * Home next-step journeys must resolve only from existing primary-nav / workspace registries.
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import {
  HOME_JOURNEY_SPECS,
  categoryLandingSupportsReports,
  normalizeJourneySearch,
  provisioningTabFromSearch,
  reportingTabFromSearch,
  resolveHomeJourneys,
} from '../.test-dist/platform/home-journeys.js';
import { PRIMARY_NAV_DESTINATIONS } from '../.test-dist/platform/primary-navigation.js';
import { WORKSPACES } from '../.test-dist/platform/workspace-registry.js';

const here = dirname(fileURLToPath(import.meta.url));
const homeOverviewSource = readFileSync(join(here, '../src/components/home/HomeOverview.tsx'), 'utf8');

test('home journeys resolve only existing primary-nav and workspace targets', () => {
  const journeys = resolveHomeJourneys();
  assert.equal(journeys.length, 15);
  for (const journey of journeys) {
    if (journey.targetKind === 'primary') {
      const destination = PRIMARY_NAV_DESTINATIONS.find((d) => d.id === journey.targetId);
      assert.ok(destination, `unknown primary ${journey.targetId}`);
      assert.ok(journey.path === destination.path || journey.path.startsWith(`${destination.path}?`));
    } else {
      const workspace = WORKSPACES.find((w) => w.id === journey.targetId);
      assert.ok(workspace, `unknown workspace ${journey.targetId}`);
      assert.ok(journey.path === workspace.path || journey.path.startsWith(`${workspace.path}?`));
    }
  }
});

test('home journeys cover discovery, monitoring, credentials, inventory, alerts, health and reports when supported', () => {
  const byId = Object.fromEntries(resolveHomeJourneys().map((journey) => [journey.id, journey]));
  assert.equal(byId['discovery-onboarding']?.targetId, 'provisioning');
  assert.equal(byId['discovery-onboarding']?.search, '?tab=discovery');
  assert.equal(byId['monitoring-configuration']?.targetId, 'provisioning');
  assert.equal(byId['monitoring-configuration']?.path, '/provisioning?tab=recurring');
  assert.equal(byId['credential-profiles']?.path, '/provisioning?tab=credentials');
  assert.equal(byId['device-inventory']?.targetId, 'inventory');
  assert.equal(byId['alert-console']?.targetId, 'ui-055');
  assert.equal(byId['incident-console']?.targetId, 'ui-056');
  assert.equal(byId['incident-console']?.path, '/incident-console');
  assert.equal(byId['business-service-health']?.targetId, 'ui-005');
  assert.equal(byId['business-service-health']?.path, '/business-service-health');
  assert.equal(byId['false-alert-policies']?.targetId, 'ui-059');
  assert.equal(byId['maintenance-suppression']?.targetId, 'ui-060');
  assert.equal(byId['maintenance-suppression']?.path, '/maintenance-suppression');
  assert.equal(byId['network-health']?.targetId, 'ui-009');
  assert.equal(byId['infrastructure-health']?.targetId, 'ui-029');
  assert.equal(categoryLandingSupportsReports(), true);
  assert.equal(byId.reports?.targetId, 'reports');
  assert.equal(byId.reports?.path, '/reports');
  assert.equal(byId['operational-intelligence']?.targetId, 'reports');
  assert.equal(byId['operational-intelligence']?.path, '/reports?tab=pipeline');
  assert.equal(byId['ncm-overview']?.targetId, 'ui-062');
  assert.equal(byId['ncm-overview']?.path, '/ncm-overview');
  assert.equal(byId['usage-licensing']?.targetId, 'ui-094');
  assert.equal(byId['usage-licensing']?.path, '/usage-licensing');
});

test('reports journey is omitted when CategoryLanding does not support /reports', () => {
  const withoutReports = PRIMARY_NAV_DESTINATIONS.filter((destination) => destination.id !== 'reports');
  assert.equal(categoryLandingSupportsReports(withoutReports), false);
  const journeys = resolveHomeJourneys({ destinations: withoutReports, includeReports: false });
  assert.equal(journeys.some((journey) => journey.id === 'reports'), false);
  assert.equal(journeys.some((journey) => journey.id === 'operational-intelligence'), false);
  assert.ok(journeys.some((journey) => journey.id === 'discovery-onboarding'));
});

test('home journey catalogue does not invent workspace or nav ids', () => {
  const primaryIds = new Set(PRIMARY_NAV_DESTINATIONS.map((destination) => destination.id));
  const workspaceIds = new Set(WORKSPACES.map((workspace) => workspace.id));
  for (const spec of HOME_JOURNEY_SPECS) {
    if (spec.targetKind === 'primary') {
      assert.ok(primaryIds.has(spec.targetId), `invented primary ${spec.targetId}`);
    } else {
      assert.ok(workspaceIds.has(spec.targetId), `invented workspace ${spec.targetId}`);
    }
  }
  assert.equal(new Set(HOME_JOURNEY_SPECS.map((spec) => spec.id)).size, HOME_JOURNEY_SPECS.length);
});

test('HomeOverview surfaces the resolved journeys nav, not only status cards', () => {
  assert.match(homeOverviewSource, /resolveHomeJourneys/);
  assert.match(homeOverviewSource, /home-overview__journeys/);
  assert.match(homeOverviewSource, /aria-labelledby="home-journeys-title"/);
  assert.match(homeOverviewSource, /Continue into/);
  assert.match(homeOverviewSource, /Estate status/);
});

test('provisioningTabFromSearch allowlists tabs and defaults unknown values', () => {
  assert.equal(provisioningTabFromSearch('?tab=recurring'), 'recurring');
  assert.equal(provisioningTabFromSearch('?tab=credentials'), 'credentials');
  assert.equal(provisioningTabFromSearch(''), null);
  assert.equal(provisioningTabFromSearch('?tab=evil'), null);
  assert.equal(normalizeJourneySearch('?tab=recurring'), '?tab=recurring');
  assert.throws(() => normalizeJourneySearch('tab=recurring'));
  assert.throws(() => normalizeJourneySearch('?tab=recurring#x'));
});

test('reportingTabFromSearch allowlists reporting tabs only', () => {
  assert.equal(reportingTabFromSearch('?tab=pipeline'), 'pipeline');
  assert.equal(reportingTabFromSearch('?tab=runs'), 'runs');
  assert.equal(reportingTabFromSearch('?tab=schedules'), 'schedules');
  assert.equal(reportingTabFromSearch('?tab=reports'), 'reports');
  assert.equal(reportingTabFromSearch(''), null);
  assert.equal(reportingTabFromSearch('?tab=recurring'), null);
  assert.equal(reportingTabFromSearch('?tab=evil'), null);
});
