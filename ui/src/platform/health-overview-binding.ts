/**
 * Optional bound health-overview provider.
 * Absent means UI-009/UI-029 stay unbound and non-numeric.
 * FOUNDATION_ACCESS is not consulted.
 */

import { evidenceLabel, type EvidenceClass } from './entity-monitoring.js';
import type {
  EntityEvidenceStatus,
  HealthOverviewPanelDescriptor,
  HealthOverviewRowPlaceholder,
  TelemetryFreshnessPresentation,
  CollectorHealthPresentation,
} from './health-overview/types.js';
import type { HealthBindingDataState } from './health-overview/types.js';

const STATUSES = new Set<EntityEvidenceStatus>([
  'UNKNOWN',
  'STALE',
  'MONITORING_DEGRADED',
  'PARTIAL',
  'SOURCE_UNAVAILABLE',
  'NO_MONITORING_DATA',
  'EXPECTED_STATE',
]);
const FRESHNESS = new Set<TelemetryFreshnessPresentation>([
  'unknown', 'fresh', 'stale', 'missing', 'not-connected',
]);
const COLLECTORS = new Set<CollectorHealthPresentation>([
  'unknown', 'healthy', 'degraded', 'unavailable', 'not-connected',
]);
const DATA_STATES = new Set<HealthBindingDataState>([
  'loading', 'empty', 'partial', 'stale', 'permission-restricted',
  'not-licensed', 'query-limited', 'error', 'monitoring-degraded', 'normal', 'no-data',
]);

export interface HealthOverviewBinding {
  evidenceClass: EvidenceClass;
  evidenceLabel: string;
  dataState: HealthBindingDataState;
  panels: readonly HealthOverviewPanelDescriptor[];
  rows: readonly HealthOverviewRowPlaceholder[];
  /** Authoritative OP-DAF-HLT data-quality reason when bound (e.g. ALERT_EVIDENCE_UNAVAILABLE). */
  qualityReason?: string;
  coverage?: string;
  freshness?: string;
  semanticState?: string;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function text(value: unknown): string | null {
  return typeof value === 'string' && value.length > 0 ? value : null;
}

function parsePanel(value: unknown): HealthOverviewPanelDescriptor | null {
  if (!isRecord(value)) {
    return null;
  }
  const id = text(value.id);
  const title = text(value.title);
  const purpose = text(value.purpose);
  const valueLabel = text(value.valueLabel);
  const evidenceNote = text(value.evidenceNote);
  if (!id || !title || !purpose || !valueLabel || !evidenceNote) {
    return null;
  }
  return { id, title, purpose, valueLabel, evidenceNote };
}

function parseCells(value: unknown): Readonly<Record<string, string>> | null {
  if (!isRecord(value)) {
    return null;
  }
  const cells: Record<string, string> = {};
  for (const [key, cell] of Object.entries(value)) {
    if (typeof cell !== 'string') {
      return null;
    }
    cells[key] = cell;
  }
  return cells;
}

function parseRow(value: unknown): HealthOverviewRowPlaceholder | null {
  if (!isRecord(value)) {
    return null;
  }
  const id = text(value.id);
  const primaryLabel = text(value.primaryLabel);
  const secondaryLabel = text(value.secondaryLabel);
  const siteLabel = text(value.siteLabel);
  const status = value.status;
  const statusExplanation = text(value.statusExplanation);
  const freshness = value.freshness;
  const collector = value.collector;
  const lastUpdateLabel = text(value.lastUpdateLabel);
  const cells = parseCells(value.cells);
  if (
    !id || !primaryLabel || !secondaryLabel || !siteLabel || !statusExplanation
    || !lastUpdateLabel || !cells
    || typeof status !== 'string' || !STATUSES.has(status as EntityEvidenceStatus)
    || typeof freshness !== 'string' || !FRESHNESS.has(freshness as TelemetryFreshnessPresentation)
    || typeof collector !== 'string' || !COLLECTORS.has(collector as CollectorHealthPresentation)
  ) {
    return null;
  }
  return {
    id,
    primaryLabel,
    secondaryLabel,
    siteLabel,
    status: status as EntityEvidenceStatus,
    statusExplanation,
    freshness: freshness as TelemetryFreshnessPresentation,
    collector: collector as CollectorHealthPresentation,
    lastUpdateLabel,
    cells,
  };
}

export function readHealthOverviewBinding(): HealthOverviewBinding | null {
  const holder = (globalThis as { __platformHealthOverviewBinding?: unknown }).__platformHealthOverviewBinding;
  if (!isRecord(holder)) {
    return null;
  }
  if (holder.evidenceClass !== 'CONTROLLED_FIXTURE' && holder.evidenceClass !== 'LIVE_AUTHORIZED_CORE') {
    return null;
  }
  if (!Array.isArray(holder.panels) || holder.panels.length === 0 || !Array.isArray(holder.rows)) {
    return null;
  }
  const panels = holder.panels.map(parsePanel);
  const rows = holder.rows.map(parseRow);
  if (panels.some((panel) => panel === null) || rows.some((row) => row === null)) {
    return null;
  }
  const dataState = DATA_STATES.has(holder.dataState as HealthBindingDataState)
    ? holder.dataState as HealthBindingDataState
    : 'partial';
  const evidenceClass = holder.evidenceClass;
  return {
    evidenceClass,
    evidenceLabel: evidenceLabel(evidenceClass),
    dataState,
    panels: panels as HealthOverviewPanelDescriptor[],
    rows: rows as HealthOverviewRowPlaceholder[],
  };
}
