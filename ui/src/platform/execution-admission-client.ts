/**
 * Read-only recurring execution admission for a Sensor.
 * Matches RecurringExecutionAdmissionController at Codex 62e93ac.
 *
 * The controller always forces executionAdmissionAuthorized=false. Live lease/custody
 * counters are evidence only — never claim scheduled collection is running.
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
  tenantRoot,
} from './core-api-http.js';
import { SENSOR_ID_PATTERN } from './recurring-assignment-client.js';

export interface ExecutionAdmissionRecord {
  readonly sensorId: string;
  readonly state: string;
  readonly provider: string;
  readonly unexpiredLeaseRecords: number;
  readonly unresolvedPriorExecutionCustody: number;
  /** Always false on current Core; retained so a future true cannot be ignored silently. */
  readonly executionAdmissionAuthorized: boolean;
}

export type ExecutionAdmissionResult =
  | { readonly kind: 'ok'; readonly admission: ExecutionAdmissionRecord }
  | CoreFailure;

export function executionAdmissionPath(tenantId: string, sensorId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  if (!SENSOR_ID_PATTERN.test(sensorId)) throw new Error('sensorId shape rejected');
  return `${tenantRoot(tenantId)}/sensors/${encodeURIComponent(sensorId)}/recurring-assignments/execution-admission`;
}

function parseAdmission(raw: unknown, sensorId: string): ExecutionAdmissionRecord {
  const body = asRecord(raw, 'execution admission');
  const authorized = reqBoolean(body, 'executionAdmissionAuthorized');
  if (authorized !== false) {
    // Current Core contract always returns false. A true would be a material change —
    // surface it as malformed rather than silently treating collection as enabled.
    malformed('executionAdmissionAuthorized must be false until Core selects an exclusive execution owner');
  }
  return {
    sensorId,
    state: reqString(body, 'state'),
    provider: reqString(body, 'provider'),
    unexpiredLeaseRecords: reqInteger(body, 'unexpiredLeaseRecords', 0),
    unresolvedPriorExecutionCustody: reqInteger(body, 'unresolvedPriorExecutionCustody', 0),
    executionAdmissionAuthorized: false,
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
