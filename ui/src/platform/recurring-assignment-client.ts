/**
 * Sensor recurring assignment desired-state read and full-replacement write.
 * Bounds mirror RecurringScheduleBounds, IcmpParams and SensorRecurringAssignmentService;
 * target-to-management-endpoint binding, entity scope and Sensor role are enforced by Core only.
 * Desired state is not collection: recurring execution remains blocked at the Sensor.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  asRecord,
  contextMismatch,
  getInit,
  invalidInput,
  jsonMutationInit,
  malformed,
  optString,
  readParsed,
  reqEnum,
  reqInteger,
  reqString,
  tenantRoot,
} from './core-api-http.js';

export const SENSOR_ID_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$/;

export const SCHEDULING_CLASSES = [
  'LIVENESS',
  'OPERATIONAL_CRITICAL',
  'OPERATIONAL_DETAIL',
  'STATE_TOPOLOGY',
  'INVENTORY',
  'LIFECYCLE',
  'EVENT_STREAM',
  'INVESTIGATION',
] as const;

export const EXECUTION_CLASSES = ['NETWORK_POLL', 'STREAMING', 'INFRA', 'DISCOVERY', 'NCM', 'SYNTHETIC'] as const;
export const RECURRING_PROTOCOLS = ['SNMP', 'ICMP'] as const;
export const RECURRING_SNMP_VERSIONS = ['1', '2c', '3'] as const;
export type RecurringProtocol = (typeof RECURRING_PROTOCOLS)[number];

export const RECURRING_BOUNDS = {
  maxAssignments: 512,
  maxStringLength: 256,
  maxIdLength: 128,
  maxCredentialRefLength: 256,
  maxOids: 128,
  minCadenceMs: 1_000,
  maxCadenceMs: 86_400_000,
  minFreshnessMs: 1,
  maxFreshnessMs: 86_400_000,
  minExecutionTimeoutMs: 1,
  maxExecutionTimeoutMs: 3_600_000,
  minSnmpTimeoutMs: 1,
  maxSnmpTimeoutMs: 60_000,
  minPort: 1,
  maxPort: 65_535,
  minPhaseVersion: 1,
  requiredExecutionClass: 'NETWORK_POLL',
  icmp: {
    maxTargetLength: 45,
    minSamples: 1,
    maxSamples: 8,
    minTimeoutMs: 1,
    maxTimeoutMs: 10_000,
    maxExecutionTimeoutMs: 10_000,
  },
} as const;

export const RECURRING_COLLECTION_EXECUTION = {
  status: 'BLOCKED',
  code: 'SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE',
} as const;

const STALE_CODES: ReadonlySet<string> = new Set(['RECURRING_SCHEDULE_SENSOR_GENERATION_CONFLICT']);

export interface IcmpParamsInput {
  readonly target: string;
  readonly ipVersion: number;
  readonly samples: number;
  readonly timeoutMs: number;
}

export interface SnmpLimitsInput {
  readonly maxOids: number;
  readonly maxWalkEntries: number;
  readonly maxBulkRepetitions: number;
  readonly maxResults: number;
  readonly maxResultBytes: number;
}

export interface SnmpParamsInput {
  readonly target: string;
  readonly port: number;
  readonly version: string;
  readonly operation: string;
  readonly oids: readonly string[];
  readonly timeoutMs: number;
  readonly limits: SnmpLimitsInput;
}

export interface AssignmentDraft {
  readonly assignmentId: string;
  readonly entityId: string;
  readonly monitorDefinitionId: string;
  readonly schedulingClass: string;
  readonly executionClass: string;
  readonly cadenceMs: number;
  readonly freshnessMs: number;
  readonly phaseVersion: number;
  readonly executionTimeoutMs: number;
  readonly protocol: string;
  readonly credentialProfileRef?: string | null;
  readonly snmp?: SnmpParamsInput | null;
  readonly icmp?: IcmpParamsInput | null;
}

export interface AssignmentRecord {
  readonly assignmentId: string;
  readonly entityId: string;
  readonly monitorDefinitionId: string;
  readonly schedulingClass: string;
  readonly executionClass: string;
  readonly cadenceMs: number;
  readonly freshnessMs: number;
  readonly phaseVersion: number;
  readonly executionTimeoutMs: number;
  readonly credentialProfileRef: string | null;
  readonly protocol: RecurringProtocol;
  readonly snmp: SnmpParamsInput | null;
  readonly icmp: IcmpParamsInput | null;
  readonly assignedBy: string | null;
  readonly assignedAt: string | null;
}

export interface AssignmentsResponseRecord {
  readonly sensorId: string;
  readonly desiredGeneration: number;
  readonly desiredChecksum: string | null;
  readonly appliedGeneration: number;
  readonly appliedChecksum: string | null;
  readonly appliedAt: string | null;
  readonly assignments: readonly AssignmentRecord[];
}

export type AssignmentSyncState = 'in-sync' | 'pending-apply' | 'never-applied';

export type RecurringReadResult = { readonly kind: 'ok'; readonly assignments: AssignmentsResponseRecord } | CoreFailure;
export type RecurringReplaceResult = { readonly kind: 'replaced'; readonly assignments: AssignmentsResponseRecord } | CoreFailure;

export function isValidSensorId(sensorId: string): boolean {
  return typeof sensorId === 'string' && SENSOR_ID_PATTERN.test(sensorId);
}

export function recurringAssignmentsPath(tenantId: string, sensorId: string): string {
  if (!isValidSensorId(sensorId)) {
    throw new Error('sensorId does not match the allowed Sensor identifier pattern');
  }
  return `${tenantRoot(tenantId)}/sensors/${encodeURIComponent(sensorId)}/recurring-assignments`;
}

function boundedId(value: unknown, max: number): boolean {
  return typeof value === 'string' && value.trim().length > 0 && value.length <= max;
}

function intIn(value: unknown, min: number, max: number): boolean {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= min && value <= max;
}

function icmpTargetMatchesVersion(target: string, ipVersion: number): boolean {
  if (/^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$/.test(target)) {
    return ipVersion === 4 && target.split('.').every((octet) => Number(octet) <= 255);
  }
  if (target.includes(':') && /^[0-9A-Fa-f:]+$/.test(target)) {
    return ipVersion === 6 && (target.match(/::/g) ?? []).length <= 1;
  }
  return false;
}

function icmpIssues(icmp: IcmpParamsInput | null | undefined, executionTimeoutMs: number): string[] {
  const b = RECURRING_BOUNDS.icmp;
  if (!icmp || typeof icmp !== 'object') {
    return ['ICMP assignments require icmp parameters'];
  }
  const issues: string[] = [];
  if (typeof icmp.target !== 'string' || icmp.target.length > b.maxTargetLength
    || (icmp.ipVersion !== 4 && icmp.ipVersion !== 6) || !icmpTargetMatchesVersion(icmp.target, icmp.ipVersion)) {
    issues.push('icmp.target must be a literal IP address matching icmp.ipVersion');
  }
  if (!intIn(icmp.samples, b.minSamples, b.maxSamples)) {
    issues.push(`icmp.samples must be ${b.minSamples}..${b.maxSamples}`);
  }
  if (!intIn(icmp.timeoutMs, b.minTimeoutMs, b.maxTimeoutMs)) {
    issues.push(`icmp.timeoutMs must be ${b.minTimeoutMs}..${b.maxTimeoutMs}`);
  }
  if (executionTimeoutMs > b.maxExecutionTimeoutMs) {
    issues.push(`ICMP executionTimeoutMs must be at most ${b.maxExecutionTimeoutMs}`);
  }
  if (issues.length === 0 && executionTimeoutMs < icmp.samples * icmp.timeoutMs) {
    issues.push('ICMP executionTimeoutMs must cover samples x timeoutMs');
  }
  return issues;
}

function snmpIssues(snmp: SnmpParamsInput | null | undefined): string[] {
  const b = RECURRING_BOUNDS;
  if (!snmp || typeof snmp !== 'object') {
    return ['SNMP assignments require snmp parameters'];
  }
  const issues: string[] = [];
  if (!boundedId(snmp.target, b.maxStringLength)) issues.push('snmp.target is required');
  if (!intIn(snmp.port, b.minPort, b.maxPort)) issues.push(`snmp.port must be ${b.minPort}..${b.maxPort}`);
  if (!(RECURRING_SNMP_VERSIONS as readonly string[]).includes(snmp.version)) issues.push('snmp.version must be 1, 2c or 3');
  if (!boundedId(snmp.operation, b.maxStringLength)) issues.push('snmp.operation is required');
  if (!Array.isArray(snmp.oids) || snmp.oids.length === 0 || snmp.oids.length > b.maxOids) {
    issues.push(`snmp.oids must list 1..${b.maxOids} OIDs`);
  } else if (snmp.oids.some((oid) => !boundedId(oid, b.maxStringLength))) {
    issues.push('snmp.oids entries must be non-blank');
  }
  if (!intIn(snmp.timeoutMs, b.minSnmpTimeoutMs, b.maxSnmpTimeoutMs)) {
    issues.push(`snmp.timeoutMs must be ${b.minSnmpTimeoutMs}..${b.maxSnmpTimeoutMs}`);
  }
  const l = snmp.limits;
  if (!l || typeof l !== 'object'
    || ![l.maxOids, l.maxWalkEntries, l.maxBulkRepetitions, l.maxResults, l.maxResultBytes]
      .every((v) => intIn(v, 1, Number.MAX_SAFE_INTEGER))) {
    issues.push('snmp.limits values must be positive integers');
  }
  return issues;
}

export function validateAssignmentDraft(draft: AssignmentDraft): string[] {
  const b = RECURRING_BOUNDS;
  const issues: string[] = [];
  if (!boundedId(draft.assignmentId, b.maxIdLength)) issues.push(`assignmentId must contain 1..${b.maxIdLength} characters`);
  if (typeof draft.entityId !== 'string' || !isUuid(draft.entityId)) issues.push('entityId must be a canonical UUID');
  if (!boundedId(draft.monitorDefinitionId, b.maxIdLength)) issues.push(`monitorDefinitionId must contain 1..${b.maxIdLength} characters`);
  if (!(SCHEDULING_CLASSES as readonly string[]).includes(draft.schedulingClass)) issues.push('schedulingClass is not supported');
  if (draft.executionClass !== b.requiredExecutionClass) issues.push('SNMP and ICMP require the NETWORK_POLL execution class');
  if (!intIn(draft.cadenceMs, b.minCadenceMs, b.maxCadenceMs)) issues.push(`cadenceMs must be ${b.minCadenceMs}..${b.maxCadenceMs}`);
  if (!intIn(draft.freshnessMs, b.minFreshnessMs, b.maxFreshnessMs)) issues.push(`freshnessMs must be ${b.minFreshnessMs}..${b.maxFreshnessMs}`);
  if (!intIn(draft.phaseVersion, b.minPhaseVersion, Number.MAX_SAFE_INTEGER)) issues.push('phaseVersion must be >= 1');
  if (!intIn(draft.executionTimeoutMs, b.minExecutionTimeoutMs, b.maxExecutionTimeoutMs)) {
    issues.push(`executionTimeoutMs must be ${b.minExecutionTimeoutMs}..${b.maxExecutionTimeoutMs}`);
  }
  if (draft.protocol === 'ICMP') {
    if (draft.snmp != null) issues.push('ICMP assignments cannot carry SNMP parameters');
    if (draft.credentialProfileRef != null && draft.credentialProfileRef !== '') issues.push('ICMP assignments cannot reference a credential profile');
    issues.push(...icmpIssues(draft.icmp, draft.executionTimeoutMs));
  } else if (draft.protocol === 'SNMP') {
    if (draft.icmp != null) issues.push('SNMP assignments cannot carry ICMP parameters');
    if (!boundedId(draft.credentialProfileRef, b.maxCredentialRefLength)) issues.push('SNMP assignments require a credential profile reference');
    issues.push(...snmpIssues(draft.snmp));
  } else {
    issues.push('protocol must be SNMP or ICMP');
  }
  return issues;
}

export function validateReplaceRequest(expectedGeneration: number, drafts: readonly AssignmentDraft[]): string[] {
  const issues: string[] = [];
  if (!intIn(expectedGeneration, 0, Number.MAX_SAFE_INTEGER)) issues.push('expectedGeneration must be an integer >= 0');
  if (!Array.isArray(drafts)) return [...issues, 'assignments must be an array'];
  if (drafts.length > RECURRING_BOUNDS.maxAssignments) issues.push(`at most ${RECURRING_BOUNDS.maxAssignments} assignments are accepted`);
  const seen = new Set<string>();
  drafts.forEach((draft, index) => {
    for (const issue of validateAssignmentDraft(draft)) issues.push(`assignments[${index}]: ${issue}`);
    if (seen.has(draft.assignmentId)) issues.push(`assignments[${index}]: duplicate assignmentId`);
    seen.add(draft.assignmentId);
  });
  return issues;
}

function requestItem(draft: AssignmentDraft): Record<string, unknown> {
  const item: Record<string, unknown> = {
    assignmentId: draft.assignmentId,
    entityId: draft.entityId,
    monitorDefinitionId: draft.monitorDefinitionId,
    schedulingClass: draft.schedulingClass,
    executionClass: draft.executionClass,
    cadenceMs: draft.cadenceMs,
    freshnessMs: draft.freshnessMs,
    phaseVersion: draft.phaseVersion,
    executionTimeoutMs: draft.executionTimeoutMs,
    protocol: draft.protocol,
  };
  if (draft.protocol === 'ICMP' && draft.icmp) {
    const { target, ipVersion, samples, timeoutMs } = draft.icmp;
    item.icmp = { target, ipVersion, samples, timeoutMs };
  }
  if (draft.protocol === 'SNMP' && draft.snmp) {
    const s = draft.snmp;
    item.credentialProfileRef = draft.credentialProfileRef;
    item.snmp = {
      target: s.target,
      port: s.port,
      version: s.version,
      operation: s.operation,
      oids: [...s.oids],
      timeoutMs: s.timeoutMs,
      limits: {
        maxOids: s.limits.maxOids,
        maxWalkEntries: s.limits.maxWalkEntries,
        maxBulkRepetitions: s.limits.maxBulkRepetitions,
        maxResults: s.limits.maxResults,
        maxResultBytes: s.limits.maxResultBytes,
      },
    };
  }
  return item;
}

function parseIcmp(raw: unknown): IcmpParamsInput | null {
  if (raw == null) return null;
  const r = asRecord(raw, 'icmp');
  return {
    target: reqString(r, 'target'),
    ipVersion: reqInteger(r, 'ipVersion', 4),
    samples: reqInteger(r, 'samples', 1),
    timeoutMs: reqInteger(r, 'timeoutMs', 1),
  };
}

function parseSnmp(raw: unknown): SnmpParamsInput | null {
  if (raw == null) return null;
  const r = asRecord(raw, 'snmp');
  const oids = r.oids;
  if (!Array.isArray(oids) || oids.some((oid) => typeof oid !== 'string')) malformed('snmp.oids must be an array of strings');
  const l = asRecord(r.limits, 'snmp.limits');
  return {
    target: reqString(r, 'target'),
    port: reqInteger(r, 'port', 1),
    version: reqString(r, 'version'),
    operation: reqString(r, 'operation'),
    oids: [...oids] as string[],
    timeoutMs: reqInteger(r, 'timeoutMs', 1),
    limits: {
      maxOids: reqInteger(l, 'maxOids', 1),
      maxWalkEntries: reqInteger(l, 'maxWalkEntries', 1),
      maxBulkRepetitions: reqInteger(l, 'maxBulkRepetitions', 1),
      maxResults: reqInteger(l, 'maxResults', 1),
      maxResultBytes: reqInteger(l, 'maxResultBytes', 1),
    },
  };
}

function parseAssignment(raw: unknown): AssignmentRecord {
  const r = asRecord(raw, 'assignment');
  const entityId = reqString(r, 'entityId');
  if (!isUuid(entityId)) malformed('entityId must be a canonical UUID');
  const protocol = reqEnum(r, 'protocol', RECURRING_PROTOCOLS);
  const snmp = parseSnmp(r.snmp);
  const icmp = parseIcmp(r.icmp);
  if ((protocol === 'ICMP' && (icmp === null || snmp !== null)) || (protocol === 'SNMP' && (snmp === null || icmp !== null))) {
    malformed('assignment protocol parameters do not match the protocol');
  }
  const ref = optString(r, 'credentialProfileRef');
  return {
    assignmentId: reqString(r, 'assignmentId'),
    entityId,
    monitorDefinitionId: reqString(r, 'monitorDefinitionId'),
    schedulingClass: reqString(r, 'schedulingClass'),
    executionClass: reqString(r, 'executionClass'),
    cadenceMs: reqInteger(r, 'cadenceMs', 0),
    freshnessMs: reqInteger(r, 'freshnessMs', 0),
    phaseVersion: reqInteger(r, 'phaseVersion', 0),
    executionTimeoutMs: reqInteger(r, 'executionTimeoutMs', 0),
    credentialProfileRef: ref === null || ref === '' ? null : ref,
    protocol,
    snmp,
    icmp,
    assignedBy: optString(r, 'assignedBy'),
    assignedAt: optString(r, 'assignedAt'),
  };
}

export function parseAssignmentsResponse(raw: unknown, expectedSensorId: string): AssignmentsResponseRecord {
  const r = asRecord(raw, 'recurring assignments');
  const sensorId = reqString(r, 'sensorId');
  if (sensorId !== expectedSensorId) {
    contextMismatch('recurring assignments belong to a different Sensor');
  }
  if (!Array.isArray(r.assignments)) malformed('assignments must be an array');
  const desiredGeneration = reqInteger(r, 'desiredGeneration', 0);
  const appliedGeneration = reqInteger(r, 'appliedGeneration', 0);
  if (appliedGeneration > desiredGeneration) malformed('applied generation cannot exceed desired generation');
  return {
    sensorId,
    desiredGeneration,
    desiredChecksum: optString(r, 'desiredChecksum'),
    appliedGeneration,
    appliedChecksum: optString(r, 'appliedChecksum'),
    appliedAt: optString(r, 'appliedAt'),
    assignments: r.assignments.map(parseAssignment),
  };
}

export function assignmentSyncState(response: Pick<AssignmentsResponseRecord, 'desiredGeneration' | 'desiredChecksum' | 'appliedGeneration' | 'appliedChecksum'>): AssignmentSyncState {
  if (response.appliedGeneration === 0 && response.desiredGeneration > 0) {
    return 'never-applied';
  }
  if (response.appliedGeneration === response.desiredGeneration
    && (response.appliedChecksum ?? null) === (response.desiredChecksum ?? null)) {
    return 'in-sync';
  }
  return 'pending-apply';
}

export async function getRecurringAssignments(
  session: CoreApiSession,
  tenantId: string,
  sensorId: string,
  signal?: AbortSignal,
): Promise<RecurringReadResult> {
  if (!isUuid(tenantId) || !isValidSensorId(sensorId)) {
    return invalidInput(['tenantId must be a canonical UUID and sensorId must match the Sensor identifier pattern']);
  }
  const outcome = await readParsed(session, recurringAssignmentsPath(tenantId, sensorId), getInit(signal), 200, STALE_CODES,
    (raw) => parseAssignmentsResponse(raw, sensorId));
  return outcome.state === 'ok' ? { kind: 'ok', assignments: outcome.value } : outcome.failure;
}

export async function replaceRecurringAssignments(
  session: CoreApiSession,
  tenantId: string,
  sensorId: string,
  expectedGeneration: number,
  drafts: readonly AssignmentDraft[],
  signal?: AbortSignal,
): Promise<RecurringReplaceResult> {
  const issues = validateReplaceRequest(expectedGeneration, drafts);
  if (!isUuid(tenantId) || !isValidSensorId(sensorId)) {
    issues.push('tenantId must be a canonical UUID and sensorId must match the Sensor identifier pattern');
  }
  if (issues.length > 0) return invalidInput(issues);
  const body = JSON.stringify({ expectedGeneration, assignments: drafts.map(requestItem) });
  const outcome = await readParsed(session, recurringAssignmentsPath(tenantId, sensorId), jsonMutationInit('PUT', body, {}, signal),
    200, STALE_CODES, (raw) => parseAssignmentsResponse(raw, sensorId));
  return outcome.state === 'ok' ? { kind: 'replaced', assignments: outcome.value } : outcome.failure;
}
