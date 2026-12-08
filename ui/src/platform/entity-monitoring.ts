/**
 * Read-only tenant, entity and metric-observation workflow contracts.
 * Core remains the authorization boundary. This module does not create sessions,
 * tokens or tenant grants, and it never treats FOUNDATION_ACCESS as authority.
 */

import {
  AGENT_METRIC_SELECTORS,
  MetricObservationClientError,
  MetricValueKind,
  isUuid,
  uuidIdentityEquals,
} from './metric-observations.js';

export const ENTITY_INVENTORY_DEFAULT_LIMIT = 50;
export const ENTITY_INVENTORY_MAX_LIMIT = 200;

export const EVIDENCE_CLASSES = ['CONTROLLED_FIXTURE', 'LIVE_AUTHORIZED_CORE'] as const;
export type EvidenceClass = (typeof EVIDENCE_CLASSES)[number];

export const UNSUPPORTED_MONITORING_CAPABILITIES = [
  'Device-down asserted from missing observations',
  'Alert totals',
  'Aggregate utilization',
  'Fabricated availability',
] as const;

export interface MonitoringSession {
  transport: (
    path: string,
    init: { method?: string; signal?: AbortSignal; headers?: Record<string, string>; body?: string },
  ) => Promise<Response>;
  evidenceClass: EvidenceClass;
}

export interface TenantRecord {
  tenantId: string;
  name: string;
  mode: string;
  status: string;
  timezone: string;
}

export interface EntityRecord {
  entityId: string;
  tenantId: string;
  entityType: string;
  displayName: string;
  description: string | null;
  lifecycleState: string;
  siteId: string | null;
  criticality: string | null;
}

/** Bounded inventory list filters for UI-010 / BUILD-066–067 list reads. */
export interface EntityListFilters {
  readonly q?: string;
  readonly lifecycleState?: string;
  readonly siteId?: string;
}

export interface InventoryPage<T> {
  items: readonly T[];
  page: number;
  limit: number;
  total: number;
  hasMore: boolean;
}

export interface MetricQueryDraft {
  metricId: string;
  valueKind: MetricValueKind;
  from: string;
  to: string;
  limit: number;
}

/** Bounded default window: last hour ending “now” at module load (UI also offers Last 15m/1h/24h). */
function defaultMetricWindow(): { readonly from: string; readonly to: string } {
  const to = new Date();
  const from = new Date(to.getTime() - 60 * 60 * 1000);
  return { from: from.toISOString(), to: to.toISOString() };
}

export const DEFAULT_METRIC_DRAFT: MetricQueryDraft = {
  metricId: AGENT_METRIC_SELECTORS.CPU_UTILIZATION.metricId,
  valueKind: 'NUMERIC',
  ...defaultMetricWindow(),
  limit: 100,
};

export function evidenceLabel(evidenceClass: EvidenceClass): string {
  if (evidenceClass === 'LIVE_AUTHORIZED_CORE') {
    return 'Live data from the server, authorized for your tenant';
  }
  return 'Controlled fixture — not live product telemetry';
}

export function assertInventoryWindow(page: number, limit: number): void {
  if (!Number.isInteger(page) || page < 1) {
    throw new MetricObservationClientError('VALIDATION', 'page must be an integer >= 1');
  }
  if (!Number.isInteger(limit) || limit < 1 || limit > ENTITY_INVENTORY_MAX_LIMIT) {
    throw new MetricObservationClientError(
      'VALIDATION',
      `limit must be an integer from 1 to ${ENTITY_INVENTORY_MAX_LIMIT}`,
    );
  }
}

export function buildTenantListPath(page: number, limit: number): string {
  assertInventoryWindow(page, limit);
  return `/api/v1/tenants?page=${page}&limit=${limit}`;
}

export const ENTITY_LIST_Q_MAX = 128;

export function assertEntityListFilters(filters: EntityListFilters = {}): void {
  if (filters.q != null) {
    if (typeof filters.q !== 'string') {
      throw new MetricObservationClientError('VALIDATION', 'q must be a string');
    }
    if (filters.q.length > ENTITY_LIST_Q_MAX) {
      throw new MetricObservationClientError('VALIDATION', `q must be <= ${ENTITY_LIST_Q_MAX} characters`);
    }
  }
  if (filters.lifecycleState != null && filters.lifecycleState.length === 0) {
    throw new MetricObservationClientError('VALIDATION', 'lifecycleState must not be empty when provided');
  }
  if (filters.siteId != null && !isUuid(filters.siteId)) {
    throw new MetricObservationClientError('VALIDATION', 'siteId must be a canonical UUID');
  }
}

export function buildEntityListPath(
  tenantId: string,
  page: number,
  limit: number,
  filters: EntityListFilters = {},
): string {
  if (!isUuid(tenantId)) {
    throw new MetricObservationClientError('VALIDATION', 'tenantId must be a canonical UUID');
  }
  assertInventoryWindow(page, limit);
  assertEntityListFilters(filters);
  const params = new URLSearchParams();
  params.set('page', String(page));
  params.set('limit', String(limit));
  if (filters.q != null && filters.q.trim().length > 0) {
    params.set('q', filters.q.trim());
  }
  if (filters.lifecycleState != null && filters.lifecycleState.length > 0) {
    params.set('lifecycleState', filters.lifecycleState);
  }
  if (filters.siteId != null) {
    params.set('siteId', filters.siteId);
  }
  return `/api/v1/tenants/${encodeURIComponent(tenantId)}/entities?${params.toString()}`;
}

export function buildEntityDetailPath(tenantId: string, entityId: string): string {
  if (!isUuid(tenantId) || !isUuid(entityId)) {
    throw new MetricObservationClientError('VALIDATION', 'tenantId and entityId must be canonical UUIDs');
  }
  return `/api/v1/tenants/${encodeURIComponent(tenantId)}/entities/${encodeURIComponent(entityId)}`;
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function requiredString(raw: Record<string, unknown>, field: string): string {
  const value = raw[field];
  if (typeof value !== 'string' || value.length === 0) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', `${field} must be a non-empty string`);
  }
  return value;
}

function optionalString(raw: Record<string, unknown>, field: string): string | null {
  const value = raw[field];
  if (value == null) {
    return null;
  }
  if (typeof value !== 'string') {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', `${field} must be a string or null`);
  }
  return value;
}

export function parseTenantRecord(raw: unknown): TenantRecord {
  if (!isObject(raw)) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'tenant record is not an object');
  }
  const tenantId = requiredString(raw, 'tenantId');
  if (!isUuid(tenantId)) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'tenantId is not a canonical UUID');
  }
  return {
    tenantId,
    name: requiredString(raw, 'name'),
    mode: requiredString(raw, 'mode'),
    status: requiredString(raw, 'status'),
    timezone: requiredString(raw, 'timezone'),
  };
}

export function parseEntityRecord(raw: unknown, expectedTenantId: string): EntityRecord {
  if (!isObject(raw)) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'entity record is not an object');
  }
  const entityId = requiredString(raw, 'entityId');
  const tenantId = requiredString(raw, 'tenantId');
  if (!isUuid(entityId) || !isUuid(tenantId)) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'entity identity is not a canonical UUID');
  }
  if (!uuidIdentityEquals(tenantId, expectedTenantId)) {
    throw new MetricObservationClientError(
      'CONTEXT_MISMATCH',
      'entity response tenant does not match the selected tenant',
    );
  }
  return {
    entityId,
    tenantId,
    entityType: requiredString(raw, 'entityType'),
    displayName: requiredString(raw, 'displayName'),
    description: optionalString(raw, 'description'),
    lifecycleState: requiredString(raw, 'lifecycleState'),
    siteId: optionalString(raw, 'siteId'),
    criticality: optionalString(raw, 'criticality'),
  };
}

function parsePageEnvelope(raw: unknown, requestedPage: number, requestedLimit: number): {
  items: unknown[];
  page: number;
  limit: number;
  total: number;
  hasMore: boolean;
} {
  if (!isObject(raw) || !Array.isArray(raw.items)) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'inventory page is missing items');
  }
  if (raw.page !== requestedPage || raw.limit !== requestedLimit) {
    throw new MetricObservationClientError(
      'CONTEXT_MISMATCH',
      'inventory page does not match the requested page window',
    );
  }
  if (typeof raw.total !== 'number' || !Number.isFinite(raw.total) || raw.total < 0) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'inventory total is not a non-negative number');
  }
  if (typeof raw.hasMore !== 'boolean') {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'inventory hasMore must be boolean');
  }
  return {
    items: raw.items,
    page: raw.page,
    limit: raw.limit,
    total: raw.total,
    hasMore: raw.hasMore,
  };
}

export function parseTenantPage(
  raw: unknown,
  requestedPage: number,
  requestedLimit: number,
): InventoryPage<TenantRecord> {
  const envelope = parsePageEnvelope(raw, requestedPage, requestedLimit);
  return {
    ...envelope,
    items: envelope.items.map((item) => parseTenantRecord(item)),
  };
}

export function parseEntityPage(
  raw: unknown,
  expectedTenantId: string,
  requestedPage: number,
  requestedLimit: number,
): InventoryPage<EntityRecord> {
  const envelope = parsePageEnvelope(raw, requestedPage, requestedLimit);
  return {
    ...envelope,
    items: envelope.items.map((item) => parseEntityRecord(item, expectedTenantId)),
  };
}
