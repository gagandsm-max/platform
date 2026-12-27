import test from 'node:test';
import assert from 'node:assert/strict';
import { loadMetricSeries, parseMetricSeries } from '../.test-dist/platform/metric-read.js';

const tenantId = '11111111-1111-4111-8111-111111111111';
const entityId = '22222222-2222-4222-8222-222222222222';

test('metric parser keeps numeric Core points and rejects a missing value', () => {
  const series = parseMetricSeries({
    metricId: 'system.cpu.utilization',
    valueKind: 'NUMERIC',
    observationState: 'OK',
    freshness: 'FRESH',
    qualityNote: null,
    truncated: false,
    observations: [{ timestamp: '2026-12-27T10:00:00Z', value: 12.5 }],
  }, 'system.cpu.utilization');
  assert.equal(series?.points[0].value, 12.5);
  assert.equal(parseMetricSeries({
    metricId: 'system.cpu.utilization',
    valueKind: 'NUMERIC',
    observationState: 'OK',
    freshness: 'FRESH',
    truncated: false,
    observations: [{ timestamp: '2026-12-27T10:00:00Z' }],
  }, 'system.cpu.utilization'), null);
});

test('metric read calls the allowlisted CPU observation route', async () => {
  const seen = [];
  const result = await loadMetricSeries(
    tenantId,
    entityId,
    'system.cpu.utilization',
    '2026-12-27T09:00:00.000Z',
    '2026-12-27T10:00:00.000Z',
    new AbortController().signal,
    async (path) => {
      seen.push(String(path));
      return new Response(JSON.stringify({
        metricId: 'system.cpu.utilization',
        valueKind: 'NUMERIC',
        observationState: 'NO_DATA',
        freshness: 'MISSING',
        qualityNote: null,
        truncated: false,
        observations: [],
      }), { status: 200, headers: { 'Content-Type': 'application/json' } });
    },
  );
  assert.match(seen[0], /metricId=system\.cpu\.utilization/);
  assert.match(seen[0], /valueKind=NUMERIC/);
  assert.equal(result.ok, true);
  if (result.ok) assert.equal(result.value.points.length, 0);
});

test('an interface counter id is not requested by the CPU chart client', async () => {
  const result = await loadMetricSeries(
    tenantId,
    entityId,
    '.1.3.6.1.2.1.31.1.1.1.6.1',
    '2026-12-27T09:00:00.000Z',
    '2026-12-27T10:00:00.000Z',
    new AbortController().signal,
    async () => new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } }),
  );
  assert.equal(result.ok, false);
});
