/**
 * Read-only recurring execution admission for a Sensor.
 * Matches RecurringExecutionAdmissionController + SensorPollExecutionService.admissionStatus
 * at Codex successor d94ccb9f (additive custody observations on 62e93ac base).
 *
 * The controller always forces executionAdmissionAuthorized=false. Live lease/custody
 * counters and heldLeaseRecords are evidence only — never claim scheduled collection
 * is running. executionOutcome is NOT_ESTABLISHED_BY_LEASE_RECORDS when present.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  NO_STALE_CODES,
  asRecord,
  getInit,
  invalidInput,
  malformed,
  readParsed,
  reqBoolean,
  reqInteger,
  reqString,
  reqUuid,
  tenantRoot,
} from './core-api-http.js';
import { SENSOR_ID_PATTERN } from './recurring-assignment-client.js';

export const EXECUTION_OUTCOMES = ['NOT_ESTABLISHED_BY_LEASE_RECORDS'] as const;
export type ExecutionOutcome = (typeof EXECUTION_OUTCOMES)[number];

/** Browser-safe held lease row — never includes owner, token or grant material. */
export interface HeldLeaseObservation {
  readonly leaseId: string;
  readonly entityId: string;
  readonly monitorId: string;
  readonly protocol: string;
  readonly fence: number;
  readonly slotDue: string;
  readonly expiresAt: string;
  readonly status: string;
}

export interface ExecutionAdmissionRecord {
  readonly sensorId: string;
  readonly state: string;
  readonly provider: string;
  readonly unexpiredLeaseRecords: number;
  readonly unresolvedPriorExecutionCustody: number;
  /** Always false on current Core; retained so a future true cannot be ignored silently. */
  readonly executionAdmissionAuthorized: boolean;
  /** PostgreSQL clock_timestamp at observation time when Core supplies it. */
  readonly observedAt: string | null;
  /** Redacted held rows (max 100); empty when Core omitted the additive field. */
  readonly heldLeaseRecords: readonly HeldLeaseObservation[];
  readonly heldLeaseRecordsTruncated: boolean;
  /** Present on d94ccb9f; null when older Core omitted it. */
  readonly executionOutcome: ExecutionOutcome | null;
}

export type ExecutionAdmissionResult =
  | { readonly kind: 'ok'; readonly admission: ExecutionAdmissionRecord }
  | CoreFailure;

export function executionAdmissionPath(tenantId: string, sensorId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  if (!SENSOR_ID_PATTERN.test(sensorId)) throw new Error('sensorId shape rejected');
  return `${tenantRoot(tenantId)}/sensors/${encodeURIComponent(sensorId)}/recurring-assignments/execution-admission`;
}

function parseHeldLeaseObservation(raw: unknown): HeldLeaseObservation {
  const body = asRecord(raw, 'held lease observation');
  const monitorId = reqString(body, 'monitorId');
  const protocol = reqString(body, 'protocol');
  const status = reqString(body, 'status');
  const slotDue = reqString(body, 'slotDue');
  const expiresAt = reqString(body, 'expiresAt');
  return {
    leaseId: reqUuid(body, 'leaseId'),
    entityId: reqUuid(body, 'entityId'),
    monitorId,
    protocol,
    fence: reqInteger(body, 'fence', 0),
    slotDue,
    expiresAt,
    status,
  };
}

function parseHeldLeaseRecords(body: Record<string, unknown>): readonly HeldLeaseObservation[] {
  const value = body.heldLeaseRecords;
  if (value === undefined || value === null) {
    return [];
  }
  if (!Array.isArray(value)) {
    malformed('heldLeaseRecords must be an array');
  }
  if (value.length > 100) {
    malformed('heldLeaseRecords must contain at most 100 observations');
  }
  return value.map(parseHeldLeaseObservation);
}

function parseExecutionOutcome(body: Record<string, unknown>): ExecutionOutcome | null {
  const value = body.executionOutcome;
  if (value === undefined || value === null) {
    return null;
  }
  if (typeof value !== 'string' || !(EXECUTION_OUTCOMES as readonly string[]).includes(value)) {
    malformed('executionOutcome is not a recognised value');
  }
  return value as ExecutionOutcome;
}

function parseObservedAt(body: Record<string, unknown>): string | null {
  const value = body.observedAt;
  if (value === undefined || value === null) {
    return null;
  }
  if (typeof value !== 'string' || value.length === 0) {
    malformed('observedAt must be a non-empty string when present');
  }
  return value;
}

function parseTruncated(body: Record<string, unknown>): boolean {
  const value = body.heldLeaseRecordsTruncated;
  if (value === undefined || value === null) {
    return false;
  }
  if (typeof value !== 'boolean') {
    malformed('heldLeaseRecordsTruncated must be boolean');
  }
  return value;
}

function parseAdmission(raw: unknown, sensorId: string): ExecutionAdmissionRecord {
  const body = asRecord(raw, 'execution admission');
  const authorized = reqBoolean(body, 'executionAdmissionAuthorized');
  if (authorized !== false) {
    // Current Core contract always returns false. A true would be a material change —
    // surface it as malformed rather than silently treating collection as enabled.
    malformed('executionAdmissionAuthorized must be false until Core selects an exclusive execution owner');
  }
  const heldLeaseRecords = parseHeldLeaseRecords(body);
  const heldLeaseRecordsTruncated = parseTruncated(body);
  if (heldLeaseRecordsTruncated && heldLeaseRecords.length < 100) {
    malformed('heldLeaseRecordsTruncated requires a full 100-row observation page');
  }
  return {
    sensorId,
    state: reqString(body, 'state'),
    provider: reqString(body, 'provider'),
    unexpiredLeaseRecords: reqInteger(body, 'unexpiredLeaseRecords', 0),
    unresolvedPriorExecutionCustody: reqInteger(body, 'unresolvedPriorExecutionCustody', 0),
    executionAdmissionAuthorized: false,
    observedAt: parseObservedAt(body),
    heldLeaseRecords,
    heldLeaseRecordsTruncated,
    executionOutcome: parseExecutionOutcome(body),
  };
}

export async function getExecutionAdmission(
  session: CoreApiSession,
  tenantId: string,
  sensorId: string,
  signal?: AbortSignal,
): Promise<ExecutionAdmissionResult> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  if (!SENSOR_ID_PATTERN.test(sensorId)) return invalidInput(['sensorId shape rejected']);
  const outcome = await readParsed(
    session,
    executionAdmissionPath(tenantId, sensorId),
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => parseAdmission(raw, sensorId),
  );
  return outcome.state === 'ok' ? { kind: 'ok', admission: outcome.value } : outcome.failure;
}
