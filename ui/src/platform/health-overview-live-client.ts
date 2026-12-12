/**
 * Binds UI-009 / UI-029 to OP-DAF-HLT-SUMMARY / OP-DAF-HLT-GRID.
 * Never fabricates DEVICE_DOWN or numeric healthy counters from missing evidence.
 */

import type { MonitoringSession } from './entity-monitoring.js';
import { evidenceLabel, type EvidenceClass } from './entity-monitoring.js';
import type { HealthOverviewBinding } from './health-overview-binding.js';
import type {
  EntityEvidenceStatus,
  HealthOverviewPanelDescriptor,
  HealthOverviewRowPlaceholder,
} from './health-overview/types.js';
import { isDeviceDownFabrication } from './health-overview/types.js';
import {
  healthGridPath,
  healthSummaryPath,
  type HealthQueryScope,
} from './health-overview-query-contract.js';
import type { HealthBindingDataState } from './health-overview/types.js';
import { classifyDataState } from './data-state-semantics.js';

interface MeBody {
  authenticated?: unknown;
  subjectId?: unknown;
  tenantScopes?: unknown;
}

interface SummaryBody {
  scopeId?: unknown;
  semanticState?: unknown;
  countsByState?: unknown;
  topRisks?: unknown;
  dataQuality?: {
    coverage?: unknown;
    reason?: unknown;
    evaluatedAt?: unknown;
    freshness?: unknown;
  };
}

interface GridItemBody {
  id?: unknown;
  name?: unknown;
  semanticState?: unknown;
  openAlerts?: unknown;
  openIncidents?: unknown;
  collectorHealth?: unknown;
  freshness?: unknown;
}

interface GridBody {
  items?: unknown;
  dataQuality?: { coverage?: unknown; reason?: unknown };
}

const SEMANTIC_TO_STATUS: Readonly<Record<string, EntityEvidenceStatus>> = {
  NO_DATA: 'NO_MONITORING_DATA',
  UNKNOWN: 'UNKNOWN',
  STALE: 'STALE',
  UP: 'UP',
  DEGRADED: 'DEGRADED',
  MONITORING_DEGRADED: 'MONITORING_DEGRADED',
  SLA_DEGRADED: 'SLA_DEGRADED',
  REDUNDANCY_LOST: 'REDUNDANCY_LOST',
  DOWN: 'DOWN',
  EXPECTED_STATE: 'EXPECTED_STATE',
};

function asRecord(value: unknown): Record<string, unknown> | null {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null;
}

function mapSemantic(value: unknown): EntityEvidenceStatus {
  if (typeof value !== 'string') {
    return 'UNKNOWN';
  }
  const key = value.trim().toUpperCase().replace(/[\s-]+/g, '_');
  if (isDeviceDownFabrication(key)) {
    // Refuse fabricated DEVICE_DOWN / HOST_DOWN labels — never invent them client-side.
    return 'UNKNOWN';
  }
  return SEMANTIC_TO_STATUS[key] ?? 'UNKNOWN';
}

function mapCollector(value: unknown): HealthOverviewRowPlaceholder['collector'] {
  if (typeof value !== 'string') {
    return 'unknown';
  }
  const normalized = value.toLowerCase();
  if (normalized === 'healthy') {
    return 'healthy';
  }
  if (normalized === 'degraded') {
    return 'degraded';
  }
  if (normalized === 'unavailable') {
    return 'unavailable';
  }
  if (normalized === 'unknown') {
    return 'unknown';
  }
  return 'not-connected';
}

function mapFreshness(value: unknown): HealthOverviewRowPlaceholder['freshness'] {
  if (typeof value !== 'string') {
    return 'unknown';
  }
  const normalized = value.toLowerCase();
  if (normalized === 'fresh') {
    return 'fresh';
  }
  if (normalized === 'stale') {
    return 'stale';
  }
  if (normalized === 'missing') {
    return 'missing';
  }
  return 'unknown';
}

async function readJson(response: Response): Promise<unknown> {
  const contentType = response.headers.get('content-type') ?? '';
  if (!contentType.includes('application/json')) {
    return null;
  }
  return response.json();
}

async function resolveTenantId(session: MonitoringSession): Promise<string | null> {
  const response = await session.transport('/api/v1/me', { method: 'GET' });
  if (response.status === 401) {
    return null;
  }
  if (!response.ok) {
    return null;
  }
  const body = await readJson(response) as MeBody | null;
  if (!body || body.authenticated !== true || !Array.isArray(body.tenantScopes)) {
    return null;
  }
  const first = body.tenantScopes.find((scope) => typeof scope === 'string' && scope.length > 0);
  return typeof first === 'string' ? first : null;
}

function panelsFromSummary(summary: SummaryBody, domainLabel: string): readonly HealthOverviewPanelDescriptor[] {
  const coverage = typeof summary.dataQuality?.coverage === 'string'
    ? summary.dataQuality.coverage
    : 'NONE';
  const reason = typeof summary.dataQuality?.reason === 'string'
    ? summary.dataQuality.reason
    : 'ALERT_EVIDENCE_UNAVAILABLE';
  const semantic = typeof summary.semanticState === 'string' ? summary.semanticState : 'NO_DATA';
  return [
    {
      id: 'scope-state',
      title: `${domainLabel} scope state`,
      purpose: 'Authoritative semantic state for the authorized health scope.',
      valueLabel: semantic,
      evidenceNote: `Evidence coverage ${coverage} (${reason}). No data is not the same as device down.`,
    },
    {
      id: 'counts',
      title: 'Counts by state',
      purpose: 'Evidence-derived semantic counts only.',
      valueLabel: summary.countsByState && typeof summary.countsByState === 'object'
        && !Array.isArray(summary.countsByState)
        && Object.keys(summary.countsByState as object).length > 0
        ? `${Object.keys(summary.countsByState as object).length} state bucket(s)`
        : 'No measured counts',
      evidenceNote: 'No counts means no qualifying evidence yet — not a healthy zero.',
    },
    {
      id: 'top-risks',
      title: 'Top risks',
      purpose: 'Server-ordered risk candidates when qualification evidence exists.',
      valueLabel: Array.isArray(summary.topRisks) && summary.topRisks.length > 0
        ? `${summary.topRisks.length} risk(s)`
        : 'None reported',
      evidenceNote: 'Only server-evaluated risks are listed.',
    },
    {
      id: 'collector',
      title: 'Evidence coverage',
      purpose: 'Collector and telemetry coverage, reported separately from device state.',
      valueLabel: coverage,
      evidenceNote: reason,
    },
  ];
}

function rowsFromGrid(grid: GridBody): readonly HealthOverviewRowPlaceholder[] {
  if (!Array.isArray(grid.items)) {
    return [];
  }
  const rows: HealthOverviewRowPlaceholder[] = [];
  for (const raw of grid.items) {
    const item = asRecord(raw) as GridItemBody | null;
    if (!item || typeof item.id !== 'string' || typeof item.name !== 'string') {
      continue;
    }
    const status = mapSemantic(item.semanticState);
    const freshness = mapFreshness(item.freshness);
    const collector = mapCollector(item.collectorHealth);
    const alerts = item.openAlerts == null ? 'Unevidenced' : String(item.openAlerts);
    const incidents = item.openIncidents == null ? 'Unevidenced' : String(item.openIncidents);
    rows.push({
      id: item.id,
      primaryLabel: item.name,
      secondaryLabel: item.id,
      siteLabel: 'Not reported',
      status,
      statusExplanation: status === 'NO_MONITORING_DATA'
        ? 'No monitoring evidence for this entity yet (no data is not device down).'
        : `Semantic state ${String(item.semanticState)}`,
      freshness,
      collector,
      lastUpdateLabel: typeof item.freshness === 'string' ? item.freshness : 'MISSING',
      cells: {
        entity: item.name,
        identifier: item.id,
        site: 'Not reported',
        vendorModel: '—',
        status,
        availability: 'Unevidenced',
        primaryKpi: 'Unevidenced',
        sensor: collector,
        alerts: `${alerts} / incidents ${incidents}`,
        lastUpdate: typeof item.freshness === 'string' ? item.freshness : 'MISSING',
      },
    });
  }
  return rows;
}

function dataStateFor(summary: SummaryBody, rowCount: number): HealthBindingDataState {
  const coverage = typeof summary.dataQuality?.coverage === 'string'
    ? summary.dataQuality.coverage
    : 'NONE';
  if (coverage === 'NONE' && rowCount > 0) {
    return 'partial';
  }
  const state = classifyDataState({
    bound: true,
    outcome: 'ok',
    itemCount: rowCount,
    coverage,
    freshness: typeof summary.dataQuality?.freshness === 'string' ? summary.dataQuality.freshness : null,
  });
  return state === 'normal' || state === 'empty' || state === 'no-data' || state === 'stale' || state === 'partial'
    ? state
    : 'partial';
}

async function readGrid(session: MonitoringSession, path: string): Promise<GridBody | null> {
  try {
    const response = await session.transport(path, { method: 'GET' });
    if (!response.ok) {
      return null;
    }
    const body = asRecord(await readJson(response));
    return body && Array.isArray(body.items) ? body as GridBody : null;
  } catch {
    return null;
  }
}

export async function loadHealthOverviewBinding(
  session: MonitoringSession,
  domain: 'network' | 'infra',
  scope: HealthQueryScope = { kind: 'tenant' },
): Promise<HealthOverviewBinding | null> {
  const tenantId = await resolveTenantId(session);
  if (!tenantId) {
    return null;
  }
  const summaryResponse = await session.transport(healthSummaryPath(tenantId, scope), { method: 'GET' });
  if (summaryResponse.status === 401 || summaryResponse.status === 403 || summaryResponse.status === 404) {
    return null;
  }
  if (!summaryResponse.ok) {
    return null;
  }
  const summary = await readJson(summaryResponse) as SummaryBody | null;
  if (!summary || typeof summary.semanticState !== 'string') {
    return null;
  }
  if (isDeviceDownFabrication(summary.semanticState)) {
    // Refuse fabricated DEVICE_DOWN / HOST_DOWN only — Core DOWN remains bindable.
    return null;
  }

  const grid = await readGrid(session, healthGridPath(tenantId, domain, 50, scope));
  const rows = grid ? rowsFromGrid(grid) : [];
  const evidenceClass: EvidenceClass = session.evidenceClass;
  const coverage = typeof summary.dataQuality?.coverage === 'string'
    ? summary.dataQuality.coverage
    : 'NONE';
  const summaryReason = typeof summary.dataQuality?.reason === 'string'
    ? summary.dataQuality.reason
    : 'ALERT_EVIDENCE_UNAVAILABLE';
  // A failed grid read must never be presented as an empty (or healthy) estate.
  const qualityReason = grid ? summaryReason : 'HEALTH_GRID_UNAVAILABLE';
  const freshness = typeof summary.dataQuality?.freshness === 'string'
    ? summary.dataQuality.freshness
    : 'MISSING';
  return {
    evidenceClass,
    evidenceLabel: evidenceLabel(evidenceClass),
    dataState: grid ? dataStateFor(summary, rows.length) : 'error',
    panels: panelsFromSummary(summary, domain === 'network' ? 'Network' : 'Infrastructure'),
    rows,
    qualityReason,
    coverage,
    freshness,
    semanticState: summary.semanticState,
  };
}
