/**
 * CUR-UI-INTEGRATION-CLOSURE-08 provider gate.
 * Supplied panel values are admitted only with an explicit evidence class.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { readHealthOverviewBinding } from '../.test-dist/platform/health-overview-binding.js';

const panel = {
  id: 'devices',
  title: 'Network devices',
  purpose: 'Estate device count for the authorized scope.',
  valueLabel: '12',
  evidenceNote: 'TEST FIXTURE count — not live inventory.',
};

const row = {
  id: 'fixture-net-1',
  primaryLabel: 'fixture-edge-router',
  secondaryLabel: 'TEST FIXTURE — not a customer device',
  siteLabel: 'fixture-site-a',
  status: 'PARTIAL',
  statusExplanation: 'Fixture partial SNMP evidence; not live telemetry.',
  freshness: 'stale',
  collector: 'degraded',
  lastUpdateLabel: 'fixture-stale',
  cells: { availability: 'UNKNOWN', alerts: '—' },
};

test('health binding stays absent without an explicit provider', () => {
  delete globalThis.__platformHealthOverviewBinding;
  assert.equal(readHealthOverviewBinding(), null);
});

test('health binding rejects undeclared evidence and keeps supplied numbers exact', () => {
  globalThis.__platformHealthOverviewBinding = { panels: [panel], rows: [row] };
  assert.equal(readHealthOverviewBinding(), null);
  globalThis.__platformHealthOverviewBinding = {
    evidenceClass: 'CONTROLLED_FIXTURE',
    dataState: 'partial',
    panels: [panel],
    rows: [row],
  };
  const binding = readHealthOverviewBinding();
  assert.equal(binding.evidenceClass, 'CONTROLLED_FIXTURE');
  assert.match(binding.evidenceLabel, /not live product telemetry/);
  assert.equal(binding.panels[0].valueLabel, '12');
  assert.equal(binding.rows[0].siteLabel, 'fixture-site-a');
  delete globalThis.__platformHealthOverviewBinding;
});
