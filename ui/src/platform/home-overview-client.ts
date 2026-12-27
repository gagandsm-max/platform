/**
 * Home overview composed only from existing authorized Core reads: entity inventory total,
 * current alerts and the health summary. Each source resolves independently; an unavailable
 * source is reported as unavailable and is never rendered as zero.
 */

import { loadAlertConsoleBinding } from './alert-console-live-client.js';
import {
  buildEntityListPath,
  parseEntityPage,
  type EvidenceClass,
  type MonitoringSession,
} from './entity-monitoring.js';
import { healthSummaryPath } from './health-overview-query-contract.js';
import { isDeviceDownFabrication } from './health-overview/types.js';

export const HOME_ALERT_SAMPLE_LIMIT = 200;

/** Lifecycle states that are no longer open; everything else counts as an open alert. */
const CLOSED_LIFECYCLE_STATES = new Set(['RESOLVED', 'CLOSED']);

/**
 * Alert coverage values that mean the alert store was actually evaluated. Core currently reports only
 * NONE or UNEVALUATED, so no value qualifies yet; unknown values fail closed.
 */
const EVALUATED_ALERT_COVERAGE: ReadonlySet<string> = new Set<string>();

export type HomeSourceUnavailable = { readonly state: 'unavailable'; readonly reason: string };

export interface HomeOverview {
  readonly evidenceClass: EvidenceClass;
  readonly tenantId: string | null;
  readonly tenantCount: number;
  readonly inventory: { readonly state: 'ready'; readonly total: number } | HomeSourceUnavailable;
  readonly alerts:
    | {
        readonly state: 'ready';
        /** Open (not resolved/closed) alerts in the returned page. */
        readonly count: number;
        readonly more: boolean;
        readonly bySeverity: Readonly<Record<string, number>>;
        readonly coverage: string | null;
        readonly reason: string | null;
        /** False when Core reports the alert store as unevaluated storage, not evaluation coverage. */
        readonly evaluated: boolean;
      }
    | HomeSourceUnavailable;
  readonly health:
    | {
        readonly state: 'ready';
        readonly semanticState: string;
        readonly coverage: string;
        readonly reason: string | null;
        readonly freshness: string | null;
      }
    | HomeSourceUnavailable;
}

function asRecord(value: unknown): Record<string, unknown> | null {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null;
}

async function readJson(response: Response): Promise<unknown> {
  if (!(response.headers.get('content-type') ?? '').includes('application/json')) {
    return null;
  }
  try {
    return await response.json();
  } catch {
    return null;
  }
}

export async function readTenantScopes(session: MonitoringSession): Promise<readonly string[]> {
  try {
    const response = await session.transport('/api/v1/me', { method: 'GET' });
    if (!response.ok) {
      return [];
    }
    const body = asRecord(await readJson(response));
    if (!body || body.authenticated !== true || !Array.isArray(body.tenantScopes)) {
      return [];
    }
    return body.tenantScopes.filter((scope): scope is string => typeof scope === 'string' && scope.length > 0);
  } catch {
    return [];
  }
}

function unavailableReason(source: string, status: number): string {
  if (status === 401) return 'Your session has expired. Sign in again to see this.';
  if (status === 403) return `Your role does not include access to ${source.toLowerCase()}.`;
  if (status === 404) return `${source} is not available to your account, or could not be found.`;
  return `${source} could not be reached. Try again shortly.`;
}

async function readInventory(session: MonitoringSession, tenantId: string): Promise<HomeOverview['inventory']> {
  try {
    const response = await session.transport(
      buildEntityListPath(tenantId, 1, 1, { lifecycleState: 'ACTIVE' }),
      { method: 'GET' },
    );
    if (!response.ok) {
      return { state: 'unavailable', reason: unavailableReason('Inventory', response.status) };
    }
    const page = parseEntityPage(await readJson(response), tenantId, 1, 1);
    return { state: 'ready', total: page.total };
  } catch {
    return { state: 'unavailable', reason: 'Inventory could not be read.' };
  }
}

async function readAlerts(session: MonitoringSession, tenantId: string): Promise<HomeOverview['alerts']> {
  const { model } = await loadAlertConsoleBinding(
    session,
    { limit: HOME_ALERT_SAMPLE_LIMIT },
    { resolveEntityNames: false, tenantId },
  );
  if (!model.dataBound || !model.storeAvailable) {
    return { state: 'unavailable', reason: model.evidenceLabel };
  }
  const open = model.rows.filter((row) => !CLOSED_LIFECYCLE_STATES.has(row.lifecycleState));
  const bySeverity: Record<string, number> = {};
  for (const row of open) {
    bySeverity[row.severity] = (bySeverity[row.severity] ?? 0) + 1;
  }
  const coverage = model.coverage;
  return {
    state: 'ready',
    count: open.length,
    more: model.hasMore || model.discardedMalformedCount > 0,
    bySeverity,
    coverage,
    reason: model.qualityReason,
    evaluated: coverage !== null && EVALUATED_ALERT_COVERAGE.has(coverage),
  };
}

async function readHealth(session: MonitoringSession, tenantId: string): Promise<HomeOverview['health']> {
  try {
    const response = await session.transport(healthSummaryPath(tenantId), { method: 'GET' });
    if (!response.ok) {
      return { state: 'unavailable', reason: unavailableReason('Health evidence', response.status) };
    }
    const body = asRecord(await readJson(response));
    const quality = asRecord(body?.dataQuality);
    if (!body || typeof body.semanticState !== 'string') {
      return { state: 'unavailable', reason: 'Health summary response was not usable.' };
    }
    if (isDeviceDownFabrication(body.semanticState)) {
      // Fabricated DEVICE_DOWN / HOST_DOWN only — Core DOWN remains usable.
      return { state: 'unavailable', reason: 'Health summary response was not usable.' };
    }
    return {
      state: 'ready',
      semanticState: body.semanticState,
      coverage: typeof quality?.coverage === 'string' ? quality.coverage : 'NONE',
      reason: typeof quality?.reason === 'string' ? quality.reason : null,
      freshness: typeof quality?.freshness === 'string' ? quality.freshness : null,
    };
  } catch {
    return { state: 'unavailable', reason: 'Health summary could not be read.' };
  }
}

export async function loadHomeOverview(session: MonitoringSession): Promise<HomeOverview> {
  const scopes = await readTenantScopes(session);
  const tenantId = scopes[0] ?? null;
  if (!tenantId) {
    const none: HomeSourceUnavailable = { state: 'unavailable', reason: 'Your account has no authorized tenant.' };
    return { evidenceClass: session.evidenceClass, tenantId: null, tenantCount: 0, inventory: none, alerts: none, health: none };
  }
  const [inventory, alerts, health] = await Promise.all([
    readInventory(session, tenantId),
    readAlerts(session, tenantId),
    readHealth(session, tenantId),
  ]);
  return { evidenceClass: session.evidenceClass, tenantId, tenantCount: scopes.length, inventory, alerts, health };
}
