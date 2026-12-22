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
import { healthGridPath, healthSummaryPath } from './health-overview-query-contract.js';
import type { ScreenDataState } from './screen-state.js';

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
  MONITORING_DEGRADED: 'MONITORING_DEGRADED',
  EXPECTED_STATE: 'EXPECTED_STATE',
  DEGRADED: 'MONITORING_DEGRADED',
  // DOWN / UP are never synthesized into DEVICE_DOWN presentation here.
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
  if (isDeviceDownFabrication(value)) {
    // Evidence said DOWN but UI must not invent a device-down presentation without
    // a full Alert Evidence Contract path — keep UNKNOWN rather than DEVICE_DOWN.
    return 'UNKNOWN';
  }
  return SEMANTIC_TO_STATUS[value] ?? 'UNKNOWN';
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
      evidenceNote: `data_quality.coverage=${coverage}; reason=${reason}. No Data is not Device Down.`,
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
      evidenceNote: 'Empty counts mean unevidenced — not a healthy zero estate.',
    },
    {
      id: 'top-risks',
      title: 'Top risks',
      purpose: 'Server-ordered risk candidates when qualification evidence exists.',
      valueLabel: Array.isArray(summary.topRisks) && summary.topRisks.length > 0
        ? `${summary.topRisks.length} risk(s)`
        : 'None reported',
      evidenceNote: 'Risks are never invented client-side.',
    },
    {
      id: 'collector',
      title: 'Evidence coverage',
      purpose: 'Collector/quality coverage separate from target DOWN.',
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
      siteLabel: 'Authorized scope',
      status,
      statusExplanation: status === 'NO_MONITORING_DATA'
        ? 'No monitoring qualification evidence for this entity (No Data ≠ Device Down).'
        : `Semantic state ${String(item.semanticState)}`,
      freshness,
      collector,
      lastUpdateLabel: typeof item.freshness === 'string' ? item.freshness : 'MISSING',
      cells: {
        entity: item.name,
        identifier: item.id,
        site: 'Authorized scope',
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

function dataStateFor(summary: SummaryBody, rowCount: number): ScreenDataState {
  const coverage = typeof summary.dataQuality?.coverage === 'string'
    ? summary.dataQuality.coverage
    : 'NONE';
  if (coverage === 'NONE' && rowCount === 0) {
    return 'empty';
  }
  if (coverage === 'NONE') {
    return 'partial';
  }
  return 'normal';
}

export async function loadHealthOverviewBinding(
  session: MonitoringSession,
  domain: 'network' | 'infra',
): Promise<HealthOverviewBinding | null> {
  const tenantId = await resolveTenantId(session);
  if (!tenantId) {
    return null;
  }
  const summaryResponse = await session.transport(healthSummaryPath(tenantId), { method: 'GET' });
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
    // Refuse to bind a fabricated/collapsed DOWN summary into the overview.
    return null;
  }

  const gridResponse = await session.transport(healthGridPath(tenantId, domain, 50), { method: 'GET' });
  const grid = gridResponse.ok ? await readJson(gridResponse) as GridBody | null : { items: [] };
  const rows = rowsFromGrid(grid ?? { items: [] });
  const evidenceClass: EvidenceClass = session.evidenceClass;
  const coverage = typeof summary.dataQuality?.coverage === 'string'
    ? summary.dataQuality.coverage
    : 'NONE';
  const qualityReason = typeof summary.dataQuality?.reason === 'string'
    ? summary.dataQuality.reason
    : 'ALERT_EVIDENCE_UNAVAILABLE';
  const freshness = typeof summary.dataQuality?.freshness === 'string'
    ? summary.dataQuality.freshness
    : 'MISSING';
  return {
    evidenceClass,
    evidenceLabel: evidenceLabel(evidenceClass),
    dataState: dataStateFor(summary, rows.length),
    panels: panelsFromSummary(summary, domain === 'network' ? 'Network' : 'Infrastructure'),
    rows,
    qualityReason,
    coverage,
    freshness,
    semanticState: summary.semanticState,
  };
}
