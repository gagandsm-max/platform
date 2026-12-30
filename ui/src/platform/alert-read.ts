/**
 * Bounded Core alert reads for the Stage 1 Alert Console.
 * Uses the tenant alert list contract. Does not invent rows.
 * A failed read is not an empty alert estate.
 * An authorized empty page means no alerts yet. That is a normal state.
 */

export const ALERT_EMPTY_STATE =
  'No alerts yet. Core returned an authorized empty alert list for this tenant and filter. This is a normal state, not an all-clear.';

import {
  getJson,
  isUuid,
  type PageSlice,
  type ReadFailureKind,
  type ReadResult,
} from './entity-read.js';

export interface AlertRow {
  readonly alertId: string;
  readonly entityId: string;
  readonly lifecycleState: string;
  readonly severity: string;
  readonly semanticState: string;
  readonly confidence: string;
  readonly lastEvaluatedAt: string;
}

export interface AlertQuery {
  readonly state?: string;
  readonly severity?: string;
}

export type AlertTabPlan =
  | { readonly kind: 'query'; readonly state?: string }
  | { readonly kind: 'unavailable'; readonly message: string };

/**
 * Workspace tabs map only to filters the alert list API accepts.
 * The API filters lifecycle state and severity. It has no acknowledgement,
 * suppression, or maintenance filter.
 */
export const alertTabPlan = (tab: string): AlertTabPlan => {
  if (tab === '' || tab === 'All') return { kind: 'query' };
  if (tab === 'Assigned') return { kind: 'query', state: 'ASSIGNED' };
  if (tab === 'Unacknowledged' || tab === 'Suppressed' || tab === 'Maintenance') {
    return {
      kind: 'unavailable',
      message: `The ${tab} tab is unavailable. The alert read accepts a lifecycle state and a severity token only.`,
    };
  }
  return {
    kind: 'unavailable',
    message: 'This alert tab is unavailable. The alert read accepts a lifecycle state and a severity token only.',
  };
};

const PAGE_LIMIT = 50;

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const readString = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;

const readUuid = (value: unknown): string | null => {
  const text = readString(value);
  return text && isUuid(text) ? text : null;
};

export const alertFailureMessage = (kind: ReadFailureKind): string => {
  switch (kind) {
    case 'unauthorized':
      return 'Core rejected the alert read because the browser session is not authenticated.';
    case 'not-found':
      return 'Core did not return this alert list. The tenant may be outside the authorized scope.';
    case 'invalid':
      return 'Core returned an alert payload that does not match the alert read contract.';
    default:
      return 'The alert list could not be read from Core. No alert rows are shown.';
  }
};

export const parseAlertPage = (payload: unknown): PageSlice<AlertRow> | null => {
  if (!isRecord(payload) || !Array.isArray(payload.items)) return null;
  if (typeof payload.page !== 'number' || typeof payload.limit !== 'number') return null;
  if (typeof payload.total !== 'number' || typeof payload.hasMore !== 'boolean') return null;
  const items: AlertRow[] = [];
  for (const item of payload.items) {
    if (!isRecord(item)) return null;
    const alertId = readUuid(item.alertId);
    const entityId = readUuid(item.entityId);
    const lifecycleState = readString(item.lifecycleState);
    const severity = readString(item.severity);
    const semanticState = readString(item.semanticState);
    const confidence = readString(item.confidence);
    const lastEvaluatedAt = readString(item.lastEvaluatedAt);
    if (!alertId || !entityId || !lifecycleState || !severity || !semanticState || !confidence || !lastEvaluatedAt) {
      return null;
    }
    items.push({ alertId, entityId, lifecycleState, severity, semanticState, confidence, lastEvaluatedAt });
  }
  return {
    items,
    page: payload.page,
    limit: payload.limit,
    total: payload.total,
    hasMore: payload.hasMore,
  };
};

export const alertListPath = (tenantId: string, query: AlertQuery): string => {
  const params = new URLSearchParams();
  params.set('page', '1');
  params.set('limit', String(PAGE_LIMIT));
  if (query.state) params.set('state', query.state);
  if (query.severity) params.set('severity', query.severity);
  return `/api/v1/tenants/${tenantId}/alerts?${params.toString()}`;
};

export const loadAlerts = async (
  tenantId: string,
  query: AlertQuery,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<PageSlice<AlertRow>>> => {
  if (!isUuid(tenantId)) {
    return { ok: false, kind: 'invalid', message: alertFailureMessage('invalid') };
  }
  const result = await getJson(alertListPath(tenantId, query), signal, fetcher);
  if (result.ok !== true) {
    const kind = result.ok === false ? result.kind : 'invalid';
    // A missing alert route is unavailable, not an authorized empty console.
    if (kind === 'not-found') {
      return { ok: false, kind: 'unavailable', message: alertFailureMessage('unavailable') };
    }
    return { ok: false, kind, message: alertFailureMessage(kind) };
  }
  const page = parseAlertPage(result.ok === true ? result.value : null);
  if (!page) return { ok: false, kind: 'invalid', message: alertFailureMessage('invalid') };
  return { ok: true, value: page };
};
