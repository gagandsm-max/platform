/**
 * Operational Intelligence pipeline status, value-summary and governed run-now
 * (AG / Codex OperationalIntelligenceController).
 * Permissions: health.read (status / value-summary), policy.manage (run).
 * Browser allowlist: status/run on product heads since d94ccb9f; value-summary on
 * OI composition / OperationalApiPaths (e.g. f017a9c3). Concealed 404 → unavailable.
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

/** Cohort duration distribution — Core omits computed status/formattedMean methods over JSON. */
export interface ValueDurationDistribution {
  readonly sampleCount: number;
  readonly eligiblePopulationCount: number;
  readonly meanSeconds: number | null;
  readonly p50Seconds: number | null;
  readonly p75Seconds: number | null;
  readonly p90Seconds: number | null;
}

export interface OperationalValueSnapshot {
  readonly rawSignalOccurrences: number;
  readonly qualifiedAlertCount: number;
  readonly correlatedIncidentCount: number;
  readonly expectedStateAlertCount: number;
  readonly signalToAlertCompression: string;
  readonly alertToIncidentCompression: string;
  readonly alertMtta: ValueDurationDistribution;
  readonly alertMttr: ValueDurationDistribution;
  readonly incidentMtta: ValueDurationDistribution;
  readonly incidentMttr: ValueDurationDistribution;
  readonly timeToRootCandidate: ValueDurationDistribution;
  readonly reopenedIncidentCount: number;
  readonly reopenRate: string;
  readonly rcaConcludedCount: number;
  readonly rcaInconclusiveCount: number;
  readonly rcaFeedbackAcceptedCount: number;
  readonly rcaFeedbackRejectedCount: number;
  readonly rcaFeedbackPartialCount: number;
}

export interface OperationalValueSummary {
  readonly tenantId: string;
  readonly state: 'COMPLETE' | 'PARTIAL';
  readonly truncated: boolean;
  readonly truncationReasons: readonly string[];
  readonly methodology: string;
  readonly value: OperationalValueSnapshot;
}

function optNullableInteger(raw: Record<string, unknown>, field: string): number | null {
  if (!(field in raw) || raw[field] === null || raw[field] === undefined) return null;
  return reqInteger(raw, field);
}

function parseDurationDistribution(raw: unknown, label: string): ValueDurationDistribution {
  const r = asRecord(raw, label);
  return {
    sampleCount: reqInteger(r, 'sampleCount', 0),
    eligiblePopulationCount: reqInteger(r, 'eligiblePopulationCount', 0),
    meanSeconds: optNullableInteger(r, 'meanSeconds'),
    p50Seconds: optNullableInteger(r, 'p50Seconds'),
    p75Seconds: optNullableInteger(r, 'p75Seconds'),
    p90Seconds: optNullableInteger(r, 'p90Seconds'),
  };
}

export function formattedMeanSeconds(dist: ValueDurationDistribution): string {
  if (dist.sampleCount === 0 || dist.meanSeconds === null) return 'Not evaluated';
  return `${dist.meanSeconds}s`;
}

/** Cohort-aware duration label — sample/eligible counts are mandatory beside means (Platform_19 §3.10). */
export function formatDurationWithCohort(dist: ValueDurationDistribution, label: string): string {
  const mean = formattedMeanSeconds(dist);
  const cohort = `${dist.sampleCount} sample${dist.sampleCount === 1 ? '' : 's'} / ${dist.eligiblePopulationCount} eligible`;
  if (dist.sampleCount === 0) {
    return `${label}: ${mean} (${cohort}; insufficient cohort)`;
  }
  if (dist.sampleCount < dist.eligiblePopulationCount) {
    return `${label}: ${mean} (${cohort}; partial cohort)`;
  }
  return `${label}: ${mean} (${cohort})`;
}

export function parseOperationalValueSummary(raw: unknown, expectedTenantId: string): OperationalValueSummary {
  const r = asRecord(raw, 'operational-intelligence value-summary');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const state = reqString(r, 'state');
  if (state !== 'COMPLETE' && state !== 'PARTIAL') malformed('state must be COMPLETE or PARTIAL');
  const reasonsRaw = r.truncationReasons;
  if (!Array.isArray(reasonsRaw)) malformed('truncationReasons must be an array');
  const truncationReasons = reasonsRaw.map((item, index) => {
    if (typeof item !== 'string') malformed(`truncationReasons[${index}] must be a string`);
    return item;
  });
  const valueRaw = asRecord(r.value, 'value');
  return {
    tenantId,
    state,
    truncated: reqBoolean(r, 'truncated'),
    truncationReasons,
    methodology: reqString(r, 'methodology'),
    value: {
      rawSignalOccurrences: reqInteger(valueRaw, 'rawSignalOccurrences', 0),
      qualifiedAlertCount: reqInteger(valueRaw, 'qualifiedAlertCount', 0),
      correlatedIncidentCount: reqInteger(valueRaw, 'correlatedIncidentCount', 0),
      expectedStateAlertCount: reqInteger(valueRaw, 'expectedStateAlertCount', 0),
      signalToAlertCompression: reqString(valueRaw, 'signalToAlertCompression'),
      alertToIncidentCompression: reqString(valueRaw, 'alertToIncidentCompression'),
      alertMtta: parseDurationDistribution(valueRaw.alertMtta, 'alertMtta'),
      alertMttr: parseDurationDistribution(valueRaw.alertMttr, 'alertMttr'),
      incidentMtta: parseDurationDistribution(valueRaw.incidentMtta, 'incidentMtta'),
      incidentMttr: parseDurationDistribution(valueRaw.incidentMttr, 'incidentMttr'),
      timeToRootCandidate: parseDurationDistribution(valueRaw.timeToRootCandidate, 'timeToRootCandidate'),
      reopenedIncidentCount: reqInteger(valueRaw, 'reopenedIncidentCount', 0),
      reopenRate: reqString(valueRaw, 'reopenRate'),
      rcaConcludedCount: reqInteger(valueRaw, 'rcaConcludedCount', 0),
      rcaInconclusiveCount: reqInteger(valueRaw, 'rcaInconclusiveCount', 0),
      rcaFeedbackAcceptedCount: reqInteger(valueRaw, 'rcaFeedbackAcceptedCount', 0),
      rcaFeedbackRejectedCount: reqInteger(valueRaw, 'rcaFeedbackRejectedCount', 0),
      rcaFeedbackPartialCount: reqInteger(valueRaw, 'rcaFeedbackPartialCount', 0),
    },
  };
}

function valueSummaryPath(tenantId: string, from?: string | null, to?: string | null): string {
  const query = new URLSearchParams();
  if (from) query.set('from', from);
  if (to) query.set('to', to);
  const suffix = query.toString();
  return `${tenantRoot(tenantId)}/operational-intelligence/value-summary${suffix ? `?${suffix}` : ''}`;
}

/**
 * GET …/operational-intelligence/value-summary (health.read).
 * Present on OI composition allowlists; product heads without it return concealed 404 → unavailable.
 */
export async function getOperationalValueSummary(
  session: CoreApiSession,
  tenantId: string,
  window?: { readonly from?: string | null; readonly to?: string | null },
  signal?: AbortSignal,
): Promise<OiResult<OperationalValueSummary>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const outcome = await readParsed(
    session,
    valueSummaryPath(tenantId, window?.from ?? null, window?.to ?? null),
    getInit(signal),
    200,
    STALE_CODES,
    (raw) => parseOperationalValueSummary(raw, tenantId),
  );
  if (outcome.state !== 'ok') return outcome.failure;
  return { kind: 'ok', value: outcome.value };
}
