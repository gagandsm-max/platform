/**
 * Operational Intelligence pipeline status and governed run-now
 * (AG / Codex OperationalIntelligenceController).
 * Permissions: health.read (status), policy.manage (run).
 * Browser allowlist on Codex successor d94ccb9f: GET …/operational-intelligence/status
 * and POST …/operational-intelligence:run (CSRF). Concealed 404 on older tips → unavailable.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  asRecord,
  getInit,
  invalidInput,
  jsonMutationInit,
  malformed,
  readParsed,
  reqBoolean,
  reqInteger,
  reqString,
  requireSameTenant,
  tenantRoot,
} from './core-api-http.js';

const STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

/** Bounded pipeline self-observability counters (Inc6); null when Core omits them. */
export interface PipelineSelfObservability {
  readonly cyclesStarted: number | null;
  readonly cyclesSucceeded: number | null;
  readonly cyclesPartial: number | null;
  readonly cyclesFailed: number | null;
  readonly catchupDeferredCount: number | null;
  readonly prefetchDriftRetries: number | null;
  readonly droppedOverflowEvents: number | null;
  readonly overflowTelemetryTriggers: number | null;
  readonly lastCycleDurationMs: number | null;
}

export interface OperationalIntelligenceStatus {
  readonly tenantId: string;
  readonly lastStatus: string;
  readonly lastRunAt: string | null;
  readonly lastTelemetryAt: string | null;
  readonly lastErrorCode: string | null;
  readonly policiesEvaluated: number;
  readonly alertsTouched: number;
  readonly incidentsTouched: number;
  readonly rcaEvaluated: number;
  readonly reportsExecuted: number;
  readonly leaseActive: boolean;
  readonly pendingTelemetryTriggers: number;
  readonly selfObservability: PipelineSelfObservability;
}

export interface PipelineCycleResult {
  readonly tenantId: string;
  readonly status: string;
  readonly policiesEvaluated: number;
  readonly alertsTouched: number;
  readonly incidentsTouched: number;
  readonly rcaEvaluated: number;
  readonly reportsExecuted: number;
  readonly completedAt: string;
}

export type OiResult<T> = { readonly kind: 'ok'; readonly value: T } | CoreFailure;

export function isOiFailure<T>(result: OiResult<T>): result is CoreFailure {
  return (result as { kind: string }).kind !== 'ok';
}

/** Core serialises null timestamps/errors as empty strings. */
function coreEmptyString(raw: Record<string, unknown>, field: string): string | null {
  const value = raw[field];
  if (value === null || value === undefined) return null;
  if (typeof value !== 'string') malformed(`${field} must be a string`);
  return value.length === 0 ? null : value;
}

function optionalCounter(raw: Record<string, unknown>, field: string): number | null {
  if (!(field in raw) || raw[field] === null || raw[field] === undefined) return null;
  return reqInteger(raw, field, 0);
}

export function parseOperationalIntelligenceStatus(raw: unknown, expectedTenantId: string): OperationalIntelligenceStatus {
  const r = asRecord(raw, 'operational-intelligence status');
  const tenantId = requireSameTenant(r, expectedTenantId);
  return {
    tenantId,
    lastStatus: reqString(r, 'lastStatus'),
    lastRunAt: coreEmptyString(r, 'lastRunAt'),
    lastTelemetryAt: coreEmptyString(r, 'lastTelemetryAt'),
    lastErrorCode: coreEmptyString(r, 'lastErrorCode'),
    policiesEvaluated: reqInteger(r, 'policiesEvaluated', 0),
    alertsTouched: reqInteger(r, 'alertsTouched', 0),
    incidentsTouched: reqInteger(r, 'incidentsTouched', 0),
    rcaEvaluated: reqInteger(r, 'rcaEvaluated', 0),
    reportsExecuted: reqInteger(r, 'reportsExecuted', 0),
    leaseActive: reqBoolean(r, 'leaseActive'),
    pendingTelemetryTriggers: reqInteger(r, 'pendingTelemetryTriggers', 0),
    selfObservability: {
      cyclesStarted: optionalCounter(r, 'cyclesStarted'),
      cyclesSucceeded: optionalCounter(r, 'cyclesSucceeded'),
      cyclesPartial: optionalCounter(r, 'cyclesPartial'),
      cyclesFailed: optionalCounter(r, 'cyclesFailed'),
      catchupDeferredCount: optionalCounter(r, 'catchupDeferredCount'),
      prefetchDriftRetries: optionalCounter(r, 'prefetchDriftRetries'),
      droppedOverflowEvents: optionalCounter(r, 'droppedOverflowEvents'),
      overflowTelemetryTriggers: optionalCounter(r, 'overflowTelemetryTriggers'),
      lastCycleDurationMs: optionalCounter(r, 'lastCycleDurationMs'),
    },
  };
}

export function parsePipelineCycleResult(raw: unknown, expectedTenantId: string): PipelineCycleResult {
  const r = asRecord(raw, 'pipeline cycle result');
  const tenantId = requireSameTenant(r, expectedTenantId);
  return {
    tenantId,
    status: reqString(r, 'status'),
    policiesEvaluated: reqInteger(r, 'policiesEvaluated', 0),
    alertsTouched: reqInteger(r, 'alertsTouched', 0),
    incidentsTouched: reqInteger(r, 'incidentsTouched', 0),
    rcaEvaluated: reqInteger(r, 'rcaEvaluated', 0),
    reportsExecuted: reqInteger(r, 'reportsExecuted', 0),
    completedAt: reqString(r, 'completedAt'),
  };
}

function statusPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/operational-intelligence/status`;
}

/**
 * Browser write allowlist (`BrowserApiPaths.coreWrite`) rejects any non-empty query.
 * Core defaults bypassCadence=true when the query is absent — omit it for browser POSTs.
 */
function runPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/operational-intelligence:run`;
}

export async function getOperationalIntelligenceStatus(
  session: CoreApiSession,
  tenantId: string,
  signal?: AbortSignal,
): Promise<OiResult<OperationalIntelligenceStatus>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const outcome = await readParsed(session, statusPath(tenantId), getInit(signal), 200, STALE_CODES,
    (raw) => parseOperationalIntelligenceStatus(raw, tenantId));
  if (outcome.state !== 'ok') return outcome.failure;
  return { kind: 'ok', value: outcome.value };
}

/**
 * Triggers a lease-fenced tenant cycle. Core returns 409 STALE_VERSION when another node holds the lease.
 * Browser POSTs omit bypassCadence query (Core default true) — FE-OI-01 / BrowserApiPaths.coreWrite.
 */
export async function runOperationalIntelligenceNow(
  session: CoreApiSession,
  tenantId: string,
  bypassCadence = true,
  signal?: AbortSignal,
): Promise<OiResult<PipelineCycleResult>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  if (!bypassCadence) {
    return invalidInput([
      'bypassCadence=false is not browser-allowlisted; omit query (Core default true) or use a non-browser lane',
    ]);
  }
  const outcome = await readParsed(
    session,
    runPath(tenantId),
    jsonMutationInit('POST', undefined, {}, signal),
    200,
    STALE_CODES,
    (raw) => parsePipelineCycleResult(raw, tenantId),
  );
  if (outcome.state !== 'ok') return outcome.failure;
  return { kind: 'ok', value: outcome.value };
}
