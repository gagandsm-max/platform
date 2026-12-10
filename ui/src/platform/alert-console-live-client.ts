/**
 * Binds UI-055 to OP-ALERT-LIST / OP-ALERT-GET. Never fabricates alert rows or incident correlation.
 * Missing/malformed quality metadata never implies storeAvailable or authoritative zero.
 * Loaders resolve to explicit states and never reject on transport failure.
 */

import type { MonitoringSession } from './entity-monitoring.js';
import {
  buildEntityDetailPath,
  evidenceLabel,
  parseEntityRecord,
  type EvidenceClass,
} from './entity-monitoring.js';
import {
  alertDetailPath,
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
  overlayFlags?: unknown;
}

interface AlertListBody {
  items?: unknown;
  nextCursor?: unknown;
  truncated?: unknown;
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
    overlayFlags: Array.isArray(item.overlayFlags)
      ? item.overlayFlags.filter((flag): flag is string => typeof flag === 'string')
      : [],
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

export type AlertConsoleLoadOptions = {
  /** Look up entity display names for listed alerts (default true). */
  readonly resolveEntityNames?: boolean;
  /** Tenant already resolved by the caller from the same principal read. */
  readonly tenantId?: string;
};

export async function loadAlertConsoleBinding(
  session: MonitoringSession,
  filters: AlertListFilters = {},
  options: AlertConsoleLoadOptions = {},
): Promise<AlertConsoleBindingResult> {
  try {
    return await readAlertConsole(session, filters, options);
  } catch {
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        dataBound: false,
        presentationState: 'source-unavailable',
        evidenceLabel: `${evidenceLabel(session.evidenceClass)}. The alert service could not be reached.`,
        filters: { state: filters.state ?? '', severity: filters.severity ?? '', overlay: filters.overlay ?? '' },
      }),
    };
  }
}

const READINESS_MESSAGE = {
  'session-expired': 'Your session has expired; sign in again to see alerts.',
  'permission-restricted': 'Your role does not allow viewing alerts for this tenant.',
  'source-unavailable': 'The alert service did not answer, so alerts cannot be shown. This is not an empty alert list.',
} as const;

async function readAlertConsole(
  session: MonitoringSession,
  filters: AlertListFilters,
  options: AlertConsoleLoadOptions,
): Promise<AlertConsoleBindingResult> {
  const classLabel = `${evidenceLabel(session.evidenceClass)}.`;
  const tenantId = options.tenantId ?? await resolveTenantId(session);
  if (!tenantId) {
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        bindingOnly: true,
        dataBound: false,
        presentationState: 'error',
        evidenceLabel: `${classLabel} Your account has no authorized tenant for alerts.`,
        filters: { state: filters.state ?? '', severity: filters.severity ?? '', overlay: filters.overlay ?? '' },
      }),
    };
  }
  const readiness = await probeAlertQueryReadiness(
    (path, init) => session.transport(path, init ?? { method: 'GET' }),
    tenantId,
  );
  if (readiness.status !== 'ready') {
    const presentation = readiness.status === 'unauthorized'
      ? 'session-expired'
      : readiness.status === 'forbidden'
        ? 'permission-restricted'
        : 'source-unavailable';
    return {
      evidenceClass: session.evidenceClass,
      model: buildAlertConsoleVm({
        capabilityStatus: 'INTEGRATED',
        bindingOnly: true,
        dataBound: false,
        presentationState: presentation,
        evidenceLabel: `${classLabel} ${READINESS_MESSAGE[presentation]}`,
        filters: { state: filters.state ?? '', severity: filters.severity ?? '', overlay: filters.overlay ?? '' },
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
        presentationState: response.status === 401
          ? 'session-expired'
          : response.status === 403 ? 'permission-restricted' : 'source-unavailable',
        evidenceLabel: `${classLabel} ${READINESS_MESSAGE[
          response.status === 401 ? 'session-expired' : response.status === 403 ? 'permission-restricted' : 'source-unavailable'
        ]}`,
        filters: { state: filters.state ?? '', severity: filters.severity ?? '', overlay: filters.overlay ?? '' },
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
        evidenceLabel: `${classLabel} The alert list response was malformed; alert store availability is not confirmed.`,
        filters: { state: filters.state ?? '', severity: filters.severity ?? '', overlay: filters.overlay ?? '' },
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
        evidenceLabel: `${classLabel} The response did not state alert store availability, so an empty list is not treated as authoritative.`,
        filters: { state: filters.state ?? '', severity: filters.severity ?? '', overlay: filters.overlay ?? '' },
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

  const entityNames = options.resolveEntityNames === false
    ? new Map<string, string>()
    : await resolveEntityNames(session, tenantId, rows);
  const namedRows = rows.map((row) => ({ ...row, entityName: entityNames.get(row.entityId) ?? null }));
  const hasMore = body.truncated === true
    || (typeof body.nextCursor === 'string' && body.nextCursor.length > 0);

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
      rows: namedRows,
      discardedMalformedCount,
      tenantId,
      hasMore,
      filters: { state: filters.state ?? '', severity: filters.severity ?? '', overlay: filters.overlay ?? '' },
      evidenceLabel: storeAvailable
        ? `${classLabel} Alerts read from the alert store for your tenant.`
        : `${classLabel} The alert store reported itself unavailable.`,
    }),
  };
}

const ENTITY_NAME_LOOKUP_LIMIT = 50;
const ENTITY_NAME_CONCURRENCY = 4;

/** Best-effort display names; any failure or cross-tenant record leaves the id unresolved. */
async function resolveEntityNames(
  session: MonitoringSession,
  tenantId: string,
  rows: readonly AlertConsoleRow[],
): Promise<Map<string, string>> {
  const ids = [...new Set(rows.map((row) => row.entityId))].slice(0, ENTITY_NAME_LOOKUP_LIMIT);
  const names = new Map<string, string>();
  let next = 0;
  const worker = async () => {
    while (next < ids.length) {
      const entityId = ids[next];
      next += 1;
      try {
        const response = await session.transport(buildEntityDetailPath(tenantId, entityId), { method: 'GET' });
        if (!response.ok) {
          continue;
        }
        const record = parseEntityRecord(await readJson(response), tenantId);
        if (record.entityId === entityId) {
          names.set(entityId, record.displayName);
        }
      } catch {
        // Unresolved names fall back to the entity id.
      }
    }
  };
  await Promise.all(Array.from({ length: Math.min(ENTITY_NAME_CONCURRENCY, ids.length) }, worker));
  return names;
}

export type AlertDetail = AlertConsoleRow & {
  readonly policyId: string | null;
  readonly assigneeRef: string | null;
  readonly overlayFlags: readonly string[];
  readonly evidenceRef: string | null;
};

export type AlertDetailResult =
  | { readonly state: 'ready'; readonly alert: AlertDetail }
  | { readonly state: 'not-found' | 'unauthenticated' | 'forbidden' | 'unavailable' };

export async function loadAlertDetail(
  session: MonitoringSession,
  tenantId: string,
  alertId: string,
): Promise<AlertDetailResult> {
  try {
    const response = await session.transport(alertDetailPath(tenantId, alertId), { method: 'GET' });
    if (response.status === 404) {
      return { state: 'not-found' };
    }
    if (response.status === 401) {
      return { state: 'unauthenticated' };
    }
    if (response.status === 403) {
      return { state: 'forbidden' };
    }
    if (!response.ok) {
      return { state: 'unavailable' };
    }
    const raw = asRecord(await readJson(response));
    const row = mapRow(raw);
    if (!raw || !row || row.alertId !== alertId) {
      return { state: 'unavailable' };
    }
    const overlayFlags = Array.isArray(raw.overlayFlags)
      ? raw.overlayFlags.filter((flag): flag is string => typeof flag === 'string')
      : [];
    return {
      state: 'ready',
      alert: {
        ...row,
        policyId: typeof raw.policyId === 'string' ? raw.policyId : null,
        assigneeRef: typeof raw.assigneeRef === 'string' ? raw.assigneeRef : null,
        overlayFlags,
        evidenceRef: typeof raw.evidenceRef === 'string' ? raw.evidenceRef : null,
      },
    };
  } catch {
    return { state: 'unavailable' };
  }
}
