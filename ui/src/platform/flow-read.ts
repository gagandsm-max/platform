/**
 * Bounded Core Top Talkers reads for UI-017.
 * Uses the tenant flow read contract. Does not invent rows or estimated totals.
 * A failed read is not an empty traffic window.
 * Observed counters stay decimal strings so the full UInt64 range is preserved.
 */

import {
  getJson,
  isUuid,
  type ReadFailureKind,
  type ReadResult,
} from './entity-read.js';

export const FLOW_EMPTY_STATE =
  'No observed flow rows for this tenant and window. Core returned an authorized empty Top Talkers result. This is not a device-down state, and no traffic totals were invented.';

export const FLOW_ACCESS_DENIED =
  'Access denied. Your account does not have permission to view top talkers for this tenant, or the tenant was not found. Ask an administrator for flow read access.';

export const FLOW_SOURCE_VIEW = 'platform.flow_record';
export const FLOW_COUNTER_CLASS = 'observed';
export const FLOW_DEFAULT_LIMIT = 20;
export const FLOW_MAX_WINDOW_HOURS = 24;

export type FlowDimension = 'source' | 'destination' | 'conversation' | 'port_protocol';
export type FlowMetric = 'bytes' | 'packets';
export type FlowWindowHours = 1 | 24;

export interface FlowTalkerRow {
  readonly key: string;
  readonly srcIp: string | null;
  readonly dstIp: string | null;
  readonly srcPort: number | null;
  readonly dstPort: number | null;
  readonly proto: number | null;
  readonly observedBytes: string;
  readonly observedPackets: string;
  readonly flowCount: string;
}

export interface FlowTalkerPage {
  readonly tenantId: string;
  readonly from: string;
  readonly to: string;
  readonly dimension: string;
  readonly metric: string;
  readonly limit: number;
  readonly sourceView: string;
  readonly counterClass: string;
  readonly truncated: boolean;
  readonly items: readonly FlowTalkerRow[];
}

export interface FlowTalkerQuery {
  readonly from: string;
  readonly to: string;
  readonly dimension: FlowDimension;
  readonly metric: FlowMetric;
  readonly limit: number;
}

export type FlowTabPlan =
  | { readonly kind: 'query'; readonly dimension: FlowDimension }
  | { readonly kind: 'unavailable'; readonly message: string };

const COUNTER = /^(0|[1-9][0-9]*)$/;

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const readString = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;

const readNullableString = (value: unknown): string | null | undefined => {
  if (value == null) return null;
  if (typeof value === 'string' && value.trim() !== '') return value;
  return undefined;
};

const readNullablePort = (value: unknown): number | null | undefined => {
  if (value == null) return null;
  if (typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= 65535) return value;
  return undefined;
};

const readCounter = (value: unknown): string | null =>
  typeof value === 'string' && COUNTER.test(value) ? value : null;

/**
 * Workspace tabs map only to dimensions the Top Talkers API accepts.
 * Overview shows top sources. Sites, interfaces, ASN and traffic matrix stay unavailable.
 */
export const flowTabPlan = (tab: string): FlowTabPlan => {
  if (tab === '' || tab === 'Sources' || tab === 'Overview') {
    return { kind: 'query', dimension: 'source' };
  }
  if (tab === 'Destinations') return { kind: 'query', dimension: 'destination' };
  if (tab === 'Conversations') return { kind: 'query', dimension: 'conversation' };
  if (tab === 'Protocols') return { kind: 'query', dimension: 'port_protocol' };
  return {
    kind: 'unavailable',
    message: `The ${tab || 'requested'} view is unavailable. The Top Talkers read accepts sources, destinations, conversations, or ports and protocols only.`,
  };
};

export const flowWindow = (
  hours: FlowWindowHours,
  nowMs: number = Date.now(),
): { readonly from: string; readonly to: string } => {
  const to = new Date(nowMs);
  const from = new Date(nowMs - hours * 60 * 60 * 1000);
  return { from: from.toISOString(), to: to.toISOString() };
};

export const flowFailureMessage = (kind: ReadFailureKind): string => {
  switch (kind) {
    case 'unauthorized':
      return 'Core rejected the Top Talkers read because the browser session is not authenticated.';
    case 'not-found':
      return FLOW_ACCESS_DENIED;
    case 'invalid':
      return 'Core returned a flow payload that does not match the Top Talkers read contract.';
    default:
      return 'The Top Talkers list could not be read from Core. No flow rows are shown.';
  }
};

const parseRow = (value: unknown): FlowTalkerRow | null => {
  if (!isRecord(value)) return null;
  const key = readString(value.key);
  const srcIp = readNullableString(value.srcIp);
  const dstIp = readNullableString(value.dstIp);
  const srcPort = readNullablePort(value.srcPort);
  const dstPort = readNullablePort(value.dstPort);
  const proto = readNullablePort(value.proto);
  const observedBytes = readCounter(value.observedBytes);
  const observedPackets = readCounter(value.observedPackets);
  const flowCount = readCounter(value.flowCount);
  if (!key || srcIp === undefined || dstIp === undefined || srcPort === undefined || dstPort === undefined || proto === undefined) {
    return null;
  }
  if (!observedBytes || !observedPackets || !flowCount) return null;
  return { key, srcIp, dstIp, srcPort, dstPort, proto, observedBytes, observedPackets, flowCount };
};

export const parseFlowTalkerPage = (payload: unknown, tenantId: string): FlowTalkerPage | null => {
  if (!isRecord(payload) || !Array.isArray(payload.items)) return null;
  const responseTenant = readString(payload.tenantId);
  const from = readString(payload.from);
  const to = readString(payload.to);
  const dimension = readString(payload.dimension);
  const metric = readString(payload.metric);
  const sourceView = readString(payload.sourceView);
  const counterClass = readString(payload.counterClass);
  if (!responseTenant || responseTenant !== tenantId) return null;
  if (!from || !to || !dimension || !metric) return null;
  if (Number.isNaN(Date.parse(from)) || Number.isNaN(Date.parse(to))) return null;
  if (sourceView !== FLOW_SOURCE_VIEW || counterClass !== FLOW_COUNTER_CLASS) return null;
  if (typeof payload.limit !== 'number' || typeof payload.truncated !== 'boolean') return null;
  const items: FlowTalkerRow[] = [];
  for (const item of payload.items) {
    const parsed = parseRow(item);
    if (!parsed) return null;
    items.push(parsed);
  }
  return {
    tenantId: responseTenant,
    from,
    to,
    dimension,
    metric,
    limit: payload.limit,
    sourceView,
    counterClass,
    truncated: payload.truncated,
    items,
  };
};

export const flowTalkerPath = (tenantId: string, query: FlowTalkerQuery): string => {
  const params = new URLSearchParams();
  params.set('from', query.from);
  params.set('to', query.to);
  params.set('dimension', query.dimension);
  params.set('metric', query.metric);
  params.set('limit', String(query.limit));
  return `/api/v1/tenants/${tenantId}/flows/top-talkers?${params.toString()}`;
};

export const loadTopTalkers = async (
  tenantId: string,
  query: FlowTalkerQuery,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<FlowTalkerPage>> => {
  if (!isUuid(tenantId)) {
    return { ok: false, kind: 'invalid', message: flowFailureMessage('invalid') };
  }
  const result = await getJson(flowTalkerPath(tenantId, query), signal, fetcher);
  if (result.ok !== true) {
    const kind = result.ok === false ? result.kind : 'invalid';
    // Core answers 404 when flow.read is missing. It stays a failure, never an empty window.
    return { ok: false, kind, message: flowFailureMessage(kind) };
  }
  const page = parseFlowTalkerPage(result.ok === true ? result.value : null, tenantId);
  if (
    !page ||
    page.dimension.toLowerCase() !== query.dimension ||
    page.metric.toLowerCase() !== query.metric ||
    page.items.length > query.limit ||
    !page.items.every((row) => flowRowMatches(row, query.dimension))
  ) {
    return { ok: false, kind: 'invalid', message: flowFailureMessage('invalid') };
  }
  return { ok: true, value: page };
};

const flowRowMatches = (row: FlowTalkerRow, dimension: FlowDimension): boolean => {
  const ports = row.srcPort !== null && row.dstPort !== null && row.proto !== null;
  switch (dimension) {
    case 'source':
      return row.srcIp !== null;
    case 'destination':
      return row.dstIp !== null;
    case 'conversation':
      return row.srcIp !== null && row.dstIp !== null && ports;
    case 'port_protocol':
      return ports;
  }
};

export const FLOW_DIMENSION_LABEL: Readonly<Record<FlowDimension, string>> = {
  source: 'Top sources',
  destination: 'Top destinations',
  conversation: 'Top conversations',
  port_protocol: 'Top protocols and ports',
};

const PROTOCOLS: Readonly<Record<number, string>> = { 1: 'ICMP', 6: 'TCP', 17: 'UDP', 47: 'GRE', 50: 'ESP', 58: 'ICMPv6', 132: 'SCTP' };

export const flowProtocolLabel = (proto: number): string => PROTOCOLS[proto] ?? `IP protocol ${proto}`;

/** Exact digit grouping; counters never pass through a floating-point number. */
export const flowCount = (counter: string): string => counter.replace(/\B(?=(\d{3})+(?!\d))/g, ',');

/** Readable size for display. The exact counter stays available beside it. */
export const flowBytes = (counter: string): string => {
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB', 'EiB'];
  let value = Number(counter);
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return unit === 0 ? `${counter} B` : `${value.toFixed(1)} ${units[unit]}`;
};

export const flowTime = (iso: string): string =>
  `${new Date(iso).toISOString().slice(0, 16).replace('T', ' ')} UTC`;
