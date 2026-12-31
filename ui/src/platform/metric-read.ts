/**
 * Bounded Core metric-observation reads for Stage 1 CPU and memory charts.
 * Interface counters need an ifIndex. This client does not invent one.
 */

import {
  failureMessage,
  getJson,
  isUuid,
  type ReadResult,
} from './entity-read.js';

export const CPU_METRIC_ID = 'system.cpu.utilization';
export const MEMORY_METRIC_ID = 'system.memory.utilization';

export interface MetricPoint {
  readonly timestamp: string;
  readonly value: number;
}

export interface MetricSeries {
  readonly metricId: string;
  readonly observationState: string;
  readonly freshness: string;
  readonly qualityNote: string | null;
  readonly truncated: boolean;
  readonly points: readonly MetricPoint[];
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const readString = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;

export const parseMetricSeries = (payload: unknown, expectedMetricId: string): MetricSeries | null => {
  if (!isRecord(payload)) return null;
  if (payload.metricId !== expectedMetricId || payload.valueKind !== 'NUMERIC') return null;
  const observationState = readString(payload.observationState);
  const freshness = readString(payload.freshness);
  if (!observationState || !freshness || !Array.isArray(payload.observations)) return null;
  if (typeof payload.truncated !== 'boolean') return null;
  const qualityNote = payload.qualityNote == null ? null : readString(payload.qualityNote);
  if (payload.qualityNote != null && qualityNote == null) return null;
  const points: MetricPoint[] = [];
  for (const item of payload.observations) {
    if (!isRecord(item)) return null;
    const timestamp = readString(item.timestamp);
    if (!timestamp) return null;
    if (typeof item.value !== 'number' || !Number.isFinite(item.value)) return null;
    points.push({ timestamp, value: item.value });
  }
  return {
    metricId: expectedMetricId,
    observationState,
    freshness,
    qualityNote,
    truncated: payload.truncated,
    points,
  };
};

export const loadMetricSeries = async (
  tenantId: string,
  entityId: string,
  metricId: string,
  fromIso: string,
  toIso: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<MetricSeries>> => {
  if (!isUuid(tenantId) || !isUuid(entityId)) {
    return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  }
  if (metricId !== CPU_METRIC_ID && metricId !== MEMORY_METRIC_ID) {
    return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  }
  const params = new URLSearchParams({
    metricId,
    valueKind: 'NUMERIC',
    from: fromIso,
    to: toIso,
    limit: '100',
  });
  const result = await getJson(
    `/api/v1/tenants/${tenantId}/entities/${entityId}/metric-observations?${params.toString()}`,
    signal,
    fetcher,
  );
  if (result.ok !== true) {
    return result.ok === false
      ? { ok: false, kind: result.kind, message: result.message }
      : { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  }
  const series = parseMetricSeries(result.value, metricId);
  if (!series) return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  return { ok: true, value: series };
};

export const CHART_WIDTH = 320;
export const CHART_HEIGHT = 80;

export interface ChartCoordinate {
  readonly x: number;
  readonly y: number;
  readonly timestamp: string;
  readonly value: number;
}

export interface UtilizationPlot {
  readonly min: number;
  readonly max: number;
  readonly coordinates: readonly ChartCoordinate[];
}

/** CPU and memory are reported by the Agent as percentages. */
export const utilizationPlot = (points: readonly MetricPoint[]): UtilizationPlot => {
  let min = 0;
  let max = 100;
  for (const point of points) {
    if (point.value < min) min = point.value;
    if (point.value > max) max = point.value;
  }
  const coordinates = points.map((point, index) => ({
    x: points.length === 1 ? CHART_WIDTH / 2 : (index / (points.length - 1)) * CHART_WIDTH,
    y: CHART_HEIGHT - ((point.value - min) / (max - min)) * CHART_HEIGHT,
    timestamp: point.timestamp,
    value: point.value,
  }));
  return { min, max, coordinates };
};
