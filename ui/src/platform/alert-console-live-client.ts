/**
 * Binds UI-055 to OP-ALERT-LIST. Never fabricates alert rows or incident correlation.
 * Missing/malformed quality metadata never implies storeAvailable or authoritative zero.
 */

import type { MonitoringSession } from './entity-monitoring.js';
import { evidenceLabel, type EvidenceClass } from './entity-monitoring.js';
import {
  alertListPath,
  probeAlertQueryReadiness,
  type AlertListFilters,
} from './alert-console-contract.js';
import {
  buildAlertConsoleVm,
  type AlertConsoleRow,
  type AlertConsoleVm,
} from './alert-console-vm.js';

interface AlertItemBody {
  alertId?: unknown;
  alertKey?: unknown;
  entityId?: unknown;
  severity?: unknown;
  confidence?: unknown;
  lifecycleState?: unknown;
  semanticState?: unknown;
  firstFiredAt?: unknown;
  lastEvaluatedAt?: unknown;
  incidentId?: unknown;
  sourceKind?: unknown;
  version?: unknown;
}

interface AlertListBody {
  items?: unknown;
  collectionRevision?: unknown;
  dataQuality?: {
    coverage?: unknown;
    reason?: unknown;
    freshness?: unknown;
    correlationAvailable?: unknown;
    sourceEventStoreAvailable?: unknown;
    storeAvailable?: unknown;
  };
}

function asRecord(value: unknown): Record<string, unknown> | null {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null;
}

async function readJson(response: Response): Promise<unknown> {
  const contentType = response.headers.get('content-type') ?? '';
  if (!contentType.includes('application/json')) {
    return null;
  }
  try {
    return await response.json();
  } catch {
    return null;
  }
}

function requiredString(item: AlertItemBody, field: keyof AlertItemBody): string | null {
  const value = item[field];
  return typeof value === 'string' && value.length > 0 ? value : null;
}

function mapRow(raw: unknown): AlertConsoleRow | null {
  const item = asRecord(raw) as AlertItemBody | null;
  if (!item) {
    return null;
  }
  const alertId = requiredString(item, 'alertId');
  const alertKey = requiredString(item, 'alertKey');
  const entityId = requiredString(item, 'entityId');
  const severity = requiredString(item, 'severity');
  const confidence = requiredString(item, 'confidence');
  const lifecycleState = requiredString(item, 'lifecycleState');
  const semanticState = requiredString(item, 'semanticState');
  const sourceKind = requiredString(item, 'sourceKind');
  if (!alertId || !alertKey || !entityId || !severity || !confidence || !lifecycleState || !semanticState) {
    return null;
  }
  if (sourceKind !== 'ALERT_CURRENT') {
    return null;
  }
  if (typeof item.version !== 'number' || !Number.isFinite(item.version) || item.version < 1) {
    return null;
  }
  return {
    alertId,
    alertKey,
    entityId,
    severity,
    confidence,
    lifecycleState,
    semanticState,
    firstFiredAt: typeof item.firstFiredAt === 'string' ? item.firstFiredAt : null,
    lastEvaluatedAt: typeof item.lastEvaluatedAt === 'string' ? item.lastEvaluatedAt : null,
    incidentId: typeof item.incidentId === 'string' ? item.incidentId : null,
    sourceKind,
    version: item.version,
  };
}

export type AlertConsoleBindingResult = {
  readonly model: AlertConsoleVm;
  readonly evidenceClass: EvidenceClass;
};

async function resolveTenantId(session: MonitoringSession): Promise<string | null> {
  const response = await session.transport('/api/v1/me', { method: 'GET' });
  if (!response.ok) {
    return null;
  }
  const body = asRecord(await readJson(response));
  if (!body || body.authenticated !== true || !Array.isArray(body.tenantScopes)) {
    return null;
  }
  const first = body.tenantScopes.find((scope) => typeof scope === 'string' && scope.length > 0);
  return typeof first === 'string' ? first : null;
}

export async function loadAlertConsoleBinding(
  session: MonitoringSession,
  filters: AlertListFilters = {},
): Promise<AlertConsoleBindingResult> {
  const classLabel = evidenceLabel(session.evidenceClass);
  const tenantId = await resolveTenantId(session);
  if (!tenantId) {
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        bindingOnly: true,
        dataBound: false,
        presentationState: 'error',
        evidenceLabel: `${classLabel} No authorized tenant scope for alert list.`,
        filters: { state: filters.state, severity: filters.severity },
      }),
    };
  }
  const readiness = await probeAlertQueryReadiness(
    (path, init) => session.transport(path, init ?? { method: 'GET' }),
    tenantId,
  );
  if (readiness.status !== 'ready') {
    const presentation = readiness.status === 'unauthorized' || readiness.status === 'forbidden'
      ? 'error'
      : 'source-unavailable';
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        bindingOnly: true,
        dataBound: false,
        presentationState: presentation,
        evidenceLabel: `${classLabel} Alert list readiness=${readiness.status}.`,
        filters: { state: filters.state, severity: filters.severity },
      }),
    };
  }

  const path = alertListPath(tenantId, filters);
  const response = await session.transport(path, { method: 'GET' });
  if (!response.ok) {
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        bindingOnly: true,
        dataBound: false,
        presentationState: response.status === 401 || response.status === 403 ? 'error' : 'source-unavailable',
        evidenceLabel: `${classLabel} Alert list HTTP ${response.status}.`,
        filters: { state: filters.state, severity: filters.severity },
      }),
    };
  }

  const body = asRecord(await readJson(response)) as AlertListBody | null;
  if (!body || !Array.isArray(body.items)) {
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        bindingOnly: true,
        dataBound: true,
        storeAvailable: false,
        presentationState: 'source-unavailable',
        qualityReason: 'MALFORMED_RESPONSE',
        evidenceLabel: `${classLabel} Alert list body missing items[]; store not proven.`,
        filters: { state: filters.state, severity: filters.severity },
      }),
    };
  }

  const qualityRecord = asRecord(body.dataQuality);
  if (!qualityRecord || typeof qualityRecord.storeAvailable !== 'boolean') {
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        bindingOnly: true,
        dataBound: true,
        storeAvailable: false,
        presentationState: 'source-unavailable',
        qualityReason: 'MALFORMED_QUALITY',
        discardedMalformedCount: 0,
        evidenceLabel: `${classLabel} dataQuality.storeAvailable missing; refusing authoritative empty.`,
        filters: { state: filters.state, severity: filters.severity },
      }),
    };
  }

  const rows: AlertConsoleRow[] = [];
  let discardedMalformedCount = 0;
  for (const item of body.items) {
    const mapped = mapRow(item);
    if (mapped) {
      rows.push(mapped);
    } else {
      discardedMalformedCount += 1;
    }
  }

  const reason = typeof qualityRecord.reason === 'string' ? qualityRecord.reason : null;
  const storeAvailable = qualityRecord.storeAvailable === true
    && reason !== 'ALERT_STORE_UNAVAILABLE'
    && reason !== 'ALERT_EVIDENCE_UNAVAILABLE';
  const correlationAvailable = qualityRecord.correlationAvailable === true;
  const sourceEventStoreAvailable = qualityRecord.sourceEventStoreAvailable === true;
  const coverage = typeof qualityRecord.coverage === 'string' ? qualityRecord.coverage : null;
  const collectionRevision = typeof body.collectionRevision === 'string' && body.collectionRevision.length > 0
    ? body.collectionRevision
    : null;

  return {
    evidenceClass: session.evidenceClass,
    model: buildAlertConsoleVm({
      capabilityStatus: 'INTEGRATED',
      bindingOnly: true,
      dataBound: true,
      storeAvailable,
      correlationAvailable,
      sourceEventStoreAvailable,
      qualityReason: reason,
      freshness: typeof qualityRecord.freshness === 'string' ? qualityRecord.freshness : null,
      coverage,
      collectionRevision,
      rows,
      discardedMalformedCount,
      filters: { state: filters.state, severity: filters.severity },
      evidenceLabel: `${classLabel} OP-ALERT-LIST bound (binding-only until live qualification); store=${storeAvailable}; discardedMalformed=${discardedMalformedCount}.`,
    }),
  };
}
