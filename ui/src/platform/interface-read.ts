import { getJson, isUuid, type ReadFailureKind, type ReadResult } from './entity-read.js';

export interface InterfaceMetric {
  readonly metricId: string;
  readonly valueKind: 'NUMERIC' | 'COUNTER64';
}

export interface InterfaceIdentity {
  readonly source: 'SNMP' | 'AGENT';
  readonly ifIndex: number | null;
  readonly interfaceName: string | null;
  readonly lastObservedAt: string;
  readonly metrics: readonly InterfaceMetric[];
}

export interface InterfaceInventory {
  readonly from: string;
  readonly to: string;
  readonly truncated: boolean;
  readonly items: readonly InterfaceIdentity[];
}

export interface InterfacePoint {
  readonly timestamp: string;
  readonly value: string;
  readonly sensorId: string;
  readonly quality: number;
}

export interface InterfaceSeries {
  readonly points: readonly InterfacePoint[];
  readonly truncated: boolean;
  readonly observationState: string;
  readonly freshness: string;
  readonly qualityNote: string | null;
}

const isRecord = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' && v !== null && !Array.isArray(v);
const isText = (v: unknown): v is string => typeof v === 'string' && v.length > 0;
const isTime = (v: unknown): v is string => isText(v) && Number.isFinite(Date.parse(v));

const fail = <T>(kind: ReadFailureKind): ReadResult<T> => {
  const messages: Record<ReadFailureKind, string> = {
    unauthorized: 'Core rejected the interface read because the browser session is not authenticated.',
    'not-found': 'Core did not return these interfaces. The device may be outside the authorized scope.',
    unavailable: 'Interface data could not be read from Core.',
    invalid: 'Core returned interface data that does not match the read contract.',
  };
  return { ok: false, kind, message: messages[kind] };
};

export const interfaceKey = (item: InterfaceIdentity): string =>
  item.source === 'SNMP' ? `SNMP:${item.ifIndex}` : `AGENT:${item.interfaceName}`;

export const interfaceLabel = (item: InterfaceIdentity): string =>
  item.source === 'SNMP' ? `SNMP ifIndex ${item.ifIndex}` : `Agent ${item.interfaceName}`;

export const interfaceMetricLabel = (metric: InterfaceMetric): string => {
  if (metric.metricId.startsWith('.1.3.6.1.2.1.2.2.1.8.')) return 'Operational status';
  if (
    metric.metricId.startsWith('.1.3.6.1.2.1.31.1.1.1.6.') ||
    metric.metricId.startsWith('.1.3.6.1.2.1.2.2.1.10.') ||
    metric.metricId === 'system.network.rx.bytes'
  ) {
    return 'Received bytes (cumulative counter)';
  }
  return 'Transmitted bytes (cumulative counter)';
};

const expectedMetrics = (source: 'SNMP' | 'AGENT', ifIndex: number | null): InterfaceMetric[] =>
  source === 'SNMP'
    ? [
        { metricId: `.1.3.6.1.2.1.31.1.1.1.6.${ifIndex}`, valueKind: 'COUNTER64' },
        { metricId: `.1.3.6.1.2.1.31.1.1.1.10.${ifIndex}`, valueKind: 'COUNTER64' },
        { metricId: `.1.3.6.1.2.1.2.2.1.10.${ifIndex}`, valueKind: 'NUMERIC' },
        { metricId: `.1.3.6.1.2.1.2.2.1.16.${ifIndex}`, valueKind: 'NUMERIC' },
        { metricId: `.1.3.6.1.2.1.2.2.1.8.${ifIndex}`, valueKind: 'NUMERIC' },
      ]
    : [
        { metricId: 'system.network.rx.bytes', valueKind: 'COUNTER64' },
        { metricId: 'system.network.tx.bytes', valueKind: 'COUNTER64' },
      ];

export const parseInterfaceInventory = (
  payload: unknown,
  tenantId: string,
  entityId: string,
): InterfaceInventory | null => {
  if (!isRecord(payload) || payload.tenantId !== tenantId || payload.entityId !== entityId) return null;
  if (!isTime(payload.from) || !isTime(payload.to) || Date.parse(payload.to) <= Date.parse(payload.from)) return null;
  if (typeof payload.truncated !== 'boolean' || !Array.isArray(payload.items)) return null;
  if (payload.identityKind !== 'STORED_TELEMETRY_OBSERVATION') return null;
  const items: InterfaceIdentity[] = [];
  const keys = new Set<string>();
  for (const raw of payload.items) {
    if (!isRecord(raw) || !isTime(raw.lastObservedAt) || !Array.isArray(raw.metrics) || raw.metrics.length === 0) {
      return null;
    }
    let source: 'SNMP' | 'AGENT';
    let ifIndex: number | null = null;
    let interfaceName: string | null = null;
    if (raw.source === 'SNMP') {
      source = 'SNMP';
      if (typeof raw.ifIndex !== 'number' || !Number.isInteger(raw.ifIndex) || raw.ifIndex < 1 || raw.ifIndex > 2147483647) {
        return null;
      }
      ifIndex = raw.ifIndex;
    } else if (raw.source === 'AGENT') {
      source = 'AGENT';
      if (!isText(raw.interfaceName)) return null;
      interfaceName = raw.interfaceName;
    } else {
      return null;
    }
    const allowed = expectedMetrics(source, ifIndex);
    const metrics: InterfaceMetric[] = [];
    for (const metric of raw.metrics) {
      if (!isRecord(metric)) return null;
      const match = allowed.find((m) => m.metricId === metric.metricId && m.valueKind === metric.valueKind);
      if (!match || metrics.some((m) => m.metricId === match.metricId)) return null;
      metrics.push(match);
    }
    metrics.sort((a, b) => allowed.indexOf(a) - allowed.indexOf(b));
    const item: InterfaceIdentity = { source, ifIndex, interfaceName, lastObservedAt: raw.lastObservedAt, metrics };
    const key = interfaceKey(item);
    if (keys.has(key)) return null;
    keys.add(key);
    items.push(item);
  }
  return { from: payload.from, to: payload.to, truncated: payload.truncated, items };
};

export const loadInterfaceInventory = async (
  tenantId: string,
  entityId: string,
  from: string,
  to: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<InterfaceInventory>> => {
  if (!isUuid(tenantId) || !isUuid(entityId)) return fail('invalid');
  const params = new URLSearchParams({ from, to, limit: '500' });
  const result = await getJson(`/api/v1/tenants/${tenantId}/entities/${entityId}/interfaces?${params}`, signal, fetcher);
  if (result.ok === false) return fail(result.kind);
  const parsed = parseInterfaceInventory(result.value, tenantId, entityId);
  return parsed ? { ok: true, value: parsed } : fail('invalid');
};

const MAX_UINT64 = 18446744073709551615n;

export const parseInterfaceSeries = (
  payload: unknown,
  item: InterfaceIdentity,
  metric: InterfaceMetric,
  tenantId: string,
  entityId: string,
): InterfaceSeries | null => {
  if (!isRecord(payload) || payload.tenantId !== tenantId || payload.entityId !== entityId) return null;
  if (payload.metricId !== metric.metricId || payload.valueKind !== metric.valueKind) return null;
  if (!isText(payload.observationState) || !isText(payload.freshness)) return null;
  if (typeof payload.truncated !== 'boolean' || !Array.isArray(payload.observations)) return null;
  if (payload.qualityNote != null && typeof payload.qualityNote !== 'string') return null;
  const points: InterfacePoint[] = [];
  for (const raw of payload.observations) {
    if (!isRecord(raw) || !isTime(raw.timestamp)) return null;
    let value: string;
    if (metric.valueKind === 'COUNTER64') {
      if (typeof raw.counterValue !== 'string' || !/^(0|[1-9][0-9]*)$/.test(raw.counterValue)) return null;
      if (BigInt(raw.counterValue) > MAX_UINT64) return null;
      value = raw.counterValue;
    } else {
      if (typeof raw.value !== 'number' || !Number.isFinite(raw.value)) return null;
      value = String(raw.value);
    }
    if (typeof raw.quality !== 'number' || ![0, 1, 2].includes(raw.quality)) return null;
    if (raw.sensorId != null && typeof raw.sensorId !== 'string') return null;
    if (raw.labels != null && !isRecord(raw.labels)) return null;
    if (item.source === 'AGENT') {
      if (!isRecord(raw.labels) || raw.labels.interface !== item.interfaceName) continue;
    }
    points.push({
      timestamp: raw.timestamp,
      value,
      sensorId: typeof raw.sensorId === 'string' ? raw.sensorId : '',
      quality: raw.quality,
    });
  }
  return {
    points,
    truncated: payload.truncated,
    observationState: payload.observationState,
    freshness: payload.freshness,
    qualityNote: typeof payload.qualityNote === 'string' ? payload.qualityNote : null,
  };
};

export const loadInterfaceSeries = async (
  tenantId: string,
  entityId: string,
  item: InterfaceIdentity,
  metric: InterfaceMetric,
  inventory: InterfaceInventory,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<InterfaceSeries>> => {
  if (!isUuid(tenantId) || !isUuid(entityId)) return fail('invalid');
  const allowed = expectedMetrics(item.source, item.ifIndex).some(
    (m) => m.metricId === metric.metricId && m.valueKind === metric.valueKind,
  );
  if (!allowed) return fail('invalid');
  const params = new URLSearchParams({
    metricId: metric.metricId,
    valueKind: metric.valueKind,
    from: inventory.from,
    to: inventory.to,
    limit: '500',
  });
  const result = await getJson(
    `/api/v1/tenants/${tenantId}/entities/${entityId}/metric-observations?${params}`,
    signal,
    fetcher,
  );
  if (result.ok === false) return fail(result.kind);
  const parsed = parseInterfaceSeries(result.value, item, metric, tenantId, entityId);
  return parsed ? { ok: true, value: parsed } : fail('invalid');
};

/** Scale exact counters relative to their minimum before converting to plotting numbers. */
export const interfacePlot = (
  points: readonly InterfacePoint[],
  kind: InterfaceMetric['valueKind'],
  width: number,
  height: number,
): { min: string; max: string; coordinates: { x: number; y: number; point: InterfacePoint }[] } => {
  if (points.length === 0) return { min: '0', max: '0', coordinates: [] };
  let min: string;
  let max: string;
  let ratio: (value: string) => number;
  if (kind === 'COUNTER64') {
    let low = BigInt(points[0].value);
    let high = low;
    for (const point of points) {
      const value = BigInt(point.value);
      if (value < low) low = value;
      if (value > high) high = value;
    }
    min = low.toString();
    max = high.toString();
    ratio = (value) => {
      if (high === low) return 0.5;
      return Number(((BigInt(value) - low) * 1000000n) / (high - low)) / 1000000;
    };
  } else {
    const values = points.map((point) => Number(point.value));
    const low = Math.min(...values);
    const high = Math.max(...values);
    min = String(low);
    max = String(high);
    ratio = (value) => (high === low ? 0.5 : (Number(value) - low) / (high - low));
  }
  return {
    min,
    max,
    coordinates: points.map((point, index) => ({
      x: points.length === 1 ? width / 2 : (index / (points.length - 1)) * width,
      y: height - ratio(point.value) * height,
      point,
    })),
  };
};
