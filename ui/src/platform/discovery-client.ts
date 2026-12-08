/**
 * Discovery request submission and read-back over the browser-allowlisted Core routes.
 * The actor and idempotency identity are server-derived; the body never carries them.
 * Placement deferral is reported as accepted-not-placed, never as a running scan.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  NO_STALE_CODES,
  type Page,
  asRecord,
  getInit,
  idempotencyKeyIssues,
  invalidInput,
  jsonMutationInit,
  malformed,
  optRecord,
  optString,
  optUuid,
  pageIssues,
  parsePage,
  readParsed,
  reqBoolean,
  reqEnum,
  reqInteger,
  reqString,
  reqUuid,
  requirePageWindow,
  requireSameId,
  requireSameTenant,
  requireUuid,
  stringArray,
  tenantRoot,
} from './core-api-http.js';

export const DISCOVERY_METHODS = ['ICMP', 'SNMP'] as const;
export type DiscoveryMethod = (typeof DISCOVERY_METHODS)[number];

export const DISCOVERY_STATUSES = ['PENDING', 'ASSIGNED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED'] as const;
export type DiscoveryStatus = (typeof DISCOVERY_STATUSES)[number];

export const DISCOVERY_CONFIDENCES = ['HIGH', 'MEDIUM', 'LOW', 'INCONCLUSIVE'] as const;
export const CANDIDATE_REVIEW_STATUSES = [
  'PENDING_REVIEW',
  'APPROVED_FOR_PROVISIONING',
  'LEFT_UNMANAGED',
  'IGNORED',
  'EXCLUDED_PERMANENTLY',
] as const;
export const EVIDENCE_STATUSES = ['SUCCESS', 'FAILED', 'INCONCLUSIVE'] as const;
export const REACHABILITY_KINDS = ['OBSERVED', 'DERIVED', 'SUSPECTED', 'UNKNOWN'] as const;

export const DISCOVERY_PLACEMENT_DEFERRAL_REASONS = [
  'ERR_NO_ELIGIBLE_SENSOR',
  'DISCOVERY_POOL_PLACEMENT_UNAVAILABLE',
] as const;

export const DISCOVERY_INPUT_BOUNDS = {
  maxNameLength: 255,
  maxTargets: 256,
  maxTargetLength: 512,
  minTimeoutMs: 100,
  maxTimeoutMs: 60_000,
  minRetries: 0,
  maxRetries: 5,
  minPort: 1,
  maxPort: 65_535,
} as const;

export interface DiscoveryInput {
  readonly name: string;
  readonly targets: readonly string[];
  readonly requestedMethods?: readonly string[];
  readonly credentialProfileRef?: string | null;
  readonly siteId?: string | null;
  readonly sensorPoolId?: string | null;
  readonly snmpPort?: number | null;
  readonly timeoutMs?: number | null;
  readonly maxRetries?: number | null;
}

export interface DiscoveryRequestRecord {
  readonly requestId: string;
  readonly tenantId: string;
  readonly name: string;
  readonly status: DiscoveryStatus;
  readonly correlationId: string | null;
  readonly idempotencyKey: string | null;
  readonly siteId: string | null;
  readonly sensorPoolId: string | null;
  readonly assignedSensorId: string | null;
  readonly requestedMethods: readonly DiscoveryMethod[];
  readonly credentialProfileRef: string | null;
  readonly snmpPort: number;
  readonly timeoutMs: number;
  readonly maxRetries: number;
  readonly createdBy: string | null;
  readonly createdAt: string | null;
  readonly startedAt: string | null;
  readonly completedAt: string | null;
  readonly summary: Readonly<Record<string, unknown>>;
  readonly failureReason: string | null;
}

export interface DiscoveryCandidateRecord {
  readonly candidateId: string;
  readonly tenantId: string;
  readonly requestId: string;
  readonly targetAddress: string;
  readonly discoveredName: string | null;
  readonly sysObjectId: string | null;
  readonly sysDescr: string | null;
  readonly evidencedProtocols: readonly string[];
  readonly attributes: Readonly<Record<string, unknown>>;
  readonly confidence: (typeof DISCOVERY_CONFIDENCES)[number];
  readonly reviewStatus: (typeof CANDIDATE_REVIEW_STATUSES)[number];
  readonly conflictDetected: boolean;
  readonly conflictDetails: string | null;
  readonly siteId: string | null;
  readonly firstSeenAt: string | null;
  readonly lastSeenAt: string | null;
  readonly createdAt: string | null;
  readonly updatedAt: string | null;
}

export interface DiscoveryEvidenceRecord {
  readonly evidenceId: string;
  readonly tenantId: string;
  readonly requestId: string;
  readonly targetId: string | null;
  readonly sensorId: string | null;
  readonly protocol: string;
  readonly method: string | null;
  readonly status: (typeof EVIDENCE_STATUSES)[number];
  readonly reachabilityKind: (typeof REACHABILITY_KINDS)[number];
  readonly technicalCode: string | null;
  readonly attributes: Readonly<Record<string, unknown>>;
  readonly durationMs: number;
  readonly observedAt: string | null;
}

export interface PageRequest {
  readonly page: number;
  readonly limit: number;
}

export type DiscoverySubmitResult =
  | { readonly kind: 'accepted-placed'; readonly request: DiscoveryRequestRecord }
  | { readonly kind: 'accepted-not-placed'; readonly request: DiscoveryRequestRecord; readonly reason: string | null }
  | CoreFailure;

export type PageResult<T> = { readonly kind: 'ok'; readonly page: Page<T> } | CoreFailure;
export type DiscoveryRequestResult = { readonly kind: 'ok'; readonly request: DiscoveryRequestRecord } | CoreFailure;

function pageQuery(page: number, limit: number): string {
  requirePageWindow(page, limit);
  return `page=${page}&limit=${limit}`;
}

export function discoveryRequestsPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/discovery/requests`;
}

export function discoveryRequestListPath(tenantId: string, page: number, limit: number): string {
  return `${discoveryRequestsPath(tenantId)}?${pageQuery(page, limit)}`;
}

export function discoveryRequestPath(tenantId: string, requestId: string): string {
  requireUuid('requestId', requestId);
  return `${discoveryRequestsPath(tenantId)}/${encodeURIComponent(requestId)}`;
}

export function discoveryCandidatesPath(tenantId: string, requestId: string, page: number, limit: number): string {
  return `${discoveryRequestPath(tenantId, requestId)}/candidates?${pageQuery(page, limit)}`;
}

export function discoveryEvidencePath(tenantId: string, requestId: string, page: number, limit: number): string {
  return `${discoveryRequestPath(tenantId, requestId)}/evidence?${pageQuery(page, limit)}`;
}

/**
 * Browser cancel uses the allowlisted `/discovery/{id}/cancel` shape (not `/requests/…/cancel`).
 * Matches BrowserApiPaths coreWrite at Codex 62e93ac.
 */
export function discoveryCancelPath(tenantId: string, requestId: string): string {
  requireUuid('requestId', requestId);
  return `${tenantRoot(tenantId)}/discovery/${encodeURIComponent(requestId)}/cancel`;
}

export const DISCOVERY_CANCEL_REASON_MAX = 1000;

export const DISCOVERY_CANCELABLE_STATUSES: readonly DiscoveryStatus[] = [
  'PENDING',
  'ASSIGNED',
  'RUNNING',
  'CANCELLED',
];

export function discoveryCancelable(status: string): boolean {
  return (DISCOVERY_CANCELABLE_STATUSES as readonly string[]).includes(status);
}

export type DiscoveryCancelResult =
  | { readonly kind: 'cancelled'; readonly request: DiscoveryRequestRecord }
  | CoreFailure;

export function validateDiscoveryCancelReason(reason: string): string[] {
  const issues: string[] = [];
  if (typeof reason !== 'string' || reason.trim().length === 0 || reason.length > DISCOVERY_CANCEL_REASON_MAX) {
    issues.push(`reason must contain 1..${DISCOVERY_CANCEL_REASON_MAX} characters`);
  }
  return issues;
}

function integerInRange(value: number | null | undefined, min: number, max: number): boolean {
  return value == null || (Number.isInteger(value) && value >= min && value <= max);
}

export function validateDiscoveryInput(input: DiscoveryInput): string[] {
  const issues: string[] = [];
  const b = DISCOVERY_INPUT_BOUNDS;
  if (typeof input.name !== 'string' || input.name.trim().length === 0 || input.name.length > b.maxNameLength) {
    issues.push(`name must contain 1..${b.maxNameLength} characters`);
  }
  if (!Array.isArray(input.targets) || input.targets.length === 0) {
    issues.push('at least one target is required');
  } else {
    if (input.targets.length > b.maxTargets) {
      issues.push(`at most ${b.maxTargets} targets are accepted`);
    }
    if (input.targets.some((t) => typeof t !== 'string' || t.trim().length === 0 || t.trim().length > b.maxTargetLength)) {
      issues.push('targets must be non-blank addresses, hostnames or IPv4 CIDR ranges');
    }
  }
  const methods = input.requestedMethods;
  if (!Array.isArray(methods) || methods.length === 0) {
    issues.push('select at least one discovery method');
  } else if (methods.some((m) => !(DISCOVERY_METHODS as readonly string[]).includes(m))) {
    issues.push('discovery methods must be ICMP and/or SNMP');
  } else if (methods.includes('SNMP') && (input.credentialProfileRef == null || input.credentialProfileRef.trim() === '')) {
    issues.push('SNMP discovery requires an authorized credential profile; choose ICMP only otherwise');
  }
  if (input.credentialProfileRef != null && input.credentialProfileRef !== '' && !isUuid(input.credentialProfileRef)) {
    issues.push('credentialProfileRef must be a credential profile id');
  }
  if (input.siteId != null && !isUuid(input.siteId)) {
    issues.push('siteId must be a canonical UUID');
  }
  if (input.sensorPoolId != null && !isUuid(input.sensorPoolId)) {
    issues.push('sensorPoolId must be a canonical UUID');
  }
  if (!integerInRange(input.snmpPort, b.minPort, b.maxPort)) {
    issues.push(`snmpPort must be ${b.minPort}..${b.maxPort}`);
  }
  if (!integerInRange(input.timeoutMs, b.minTimeoutMs, b.maxTimeoutMs)) {
    issues.push(`timeoutMs must be ${b.minTimeoutMs}..${b.maxTimeoutMs}`);
  }
  if (!integerInRange(input.maxRetries, b.minRetries, b.maxRetries)) {
    issues.push(`maxRetries must be ${b.minRetries}..${b.maxRetries}`);
  }
  return issues;
}

export function buildDiscoveryRequestBody(input: DiscoveryInput): Record<string, unknown> {
  const body: Record<string, unknown> = {
    name: input.name,
    targets: input.targets.map((t) => t.trim()),
  };
  if (input.requestedMethods !== undefined) body.requestedMethods = [...input.requestedMethods];
  if (input.credentialProfileRef != null && input.credentialProfileRef !== '') body.credentialProfileRef = input.credentialProfileRef;
  if (input.siteId != null) body.siteId = input.siteId;
  if (input.sensorPoolId != null) body.sensorPoolId = input.sensorPoolId;
  if (input.snmpPort != null) body.snmpPort = input.snmpPort;
  if (input.timeoutMs != null) body.timeoutMs = input.timeoutMs;
  if (input.maxRetries != null) body.maxRetries = input.maxRetries;
  return body;
}

export function parseDiscoveryResponse(raw: unknown, expectedTenantId: string): DiscoveryRequestRecord {
  const r = asRecord(raw, 'discovery request');
  const requestId = reqUuid(r, 'requestId');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const methods = stringArray(r, 'requestedMethods');
  if (methods.some((m) => !(DISCOVERY_METHODS as readonly string[]).includes(m))) {
    malformed('requestedMethods contains an unrecognised method');
  }
  return {
    requestId,
    tenantId,
    name: reqString(r, 'name'),
    status: reqEnum(r, 'status', DISCOVERY_STATUSES),
    correlationId: optString(r, 'correlationId'),
    idempotencyKey: optString(r, 'idempotencyKey'),
    siteId: optUuid(r, 'siteId'),
    sensorPoolId: optUuid(r, 'sensorPoolId'),
    assignedSensorId: optString(r, 'assignedSensorId'),
    requestedMethods: methods as DiscoveryMethod[],
    credentialProfileRef: optString(r, 'credentialProfileRef'),
    snmpPort: reqInteger(r, 'snmpPort', 0),
    timeoutMs: reqInteger(r, 'timeoutMs', 0),
    maxRetries: reqInteger(r, 'maxRetries', 0),
    createdBy: optString(r, 'createdBy'),
    createdAt: optString(r, 'createdAt'),
    startedAt: optString(r, 'startedAt'),
    completedAt: optString(r, 'completedAt'),
    summary: optRecord(r, 'summary'),
    failureReason: optString(r, 'failureReason'),
  };
}

export function parseDiscoveryCandidate(raw: unknown, expectedTenantId: string, expectedRequestId: string): DiscoveryCandidateRecord {
  const r = asRecord(raw, 'discovery candidate');
  const candidateId = reqUuid(r, 'candidateId');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const requestId = reqUuid(r, 'requestId');
  requireSameId(requestId, expectedRequestId, 'candidate request');
  return {
    candidateId,
    tenantId,
    requestId,
    targetAddress: reqString(r, 'targetAddress'),
    discoveredName: optString(r, 'discoveredName'),
    sysObjectId: optString(r, 'sysObjectId'),
    sysDescr: optString(r, 'sysDescr'),
    evidencedProtocols: stringArray(r, 'evidencedProtocols'),
    attributes: optRecord(r, 'attributes'),
    confidence: reqEnum(r, 'confidence', DISCOVERY_CONFIDENCES),
    reviewStatus: reqEnum(r, 'reviewStatus', CANDIDATE_REVIEW_STATUSES),
    conflictDetected: reqBoolean(r, 'conflictDetected'),
    conflictDetails: optString(r, 'conflictDetails'),
    siteId: optUuid(r, 'siteId'),
    firstSeenAt: optString(r, 'firstSeenAt'),
    lastSeenAt: optString(r, 'lastSeenAt'),
    createdAt: optString(r, 'createdAt'),
    updatedAt: optString(r, 'updatedAt'),
  };
}

export function parseDiscoveryEvidence(raw: unknown, expectedTenantId: string, expectedRequestId: string): DiscoveryEvidenceRecord {
  const r = asRecord(raw, 'discovery evidence');
  const evidenceId = reqUuid(r, 'evidenceId');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const requestId = reqUuid(r, 'requestId');
  requireSameId(requestId, expectedRequestId, 'evidence request');
  return {
    evidenceId,
    tenantId,
    requestId,
    targetId: optUuid(r, 'targetId'),
    sensorId: optString(r, 'sensorId'),
    protocol: reqString(r, 'protocol'),
    method: optString(r, 'method'),
    status: reqEnum(r, 'status', EVIDENCE_STATUSES),
    reachabilityKind: reqEnum(r, 'reachabilityKind', REACHABILITY_KINDS),
    technicalCode: optString(r, 'technicalCode'),
    attributes: optRecord(r, 'attributes'),
    durationMs: reqInteger(r, 'durationMs', 0),
    observedAt: optString(r, 'observedAt'),
  };
}

function guardedInputIssues(tenantId: string, ids: Record<string, string>, window?: PageRequest): string[] {
  const issues: string[] = [];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  for (const [field, value] of Object.entries(ids)) {
    if (typeof value !== 'string' || !isUuid(value)) issues.push(`${field} must be a canonical UUID`);
  }
  if (window) issues.push(...pageIssues(window.page, window.limit));
  return issues;
}

export async function submitDiscovery(
  session: CoreApiSession,
  tenantId: string,
  input: DiscoveryInput,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<DiscoverySubmitResult> {
  const issues = [
    ...guardedInputIssues(tenantId, {}),
    ...validateDiscoveryInput(input),
    ...idempotencyKeyIssues(idempotencyKey),
  ];
  if (issues.length > 0) {
    return invalidInput(issues);
  }
  const init = jsonMutationInit('POST', JSON.stringify(buildDiscoveryRequestBody(input)), {
    'Idempotency-Key': idempotencyKey,
  }, signal);
  const outcome = await readParsed(session, discoveryRequestsPath(tenantId), init, 202, NO_STALE_CODES,
    (raw) => parseDiscoveryResponse(raw, tenantId));
  if (outcome.state !== 'ok') {
    return outcome.failure;
  }
  const request = outcome.value;
  if (request.assignedSensorId !== null && request.assignedSensorId.length > 0) {
    return { kind: 'accepted-placed', request };
  }
  return { kind: 'accepted-not-placed', request, reason: request.failureReason };
}

export async function listDiscoveryRequests(
  session: CoreApiSession,
  tenantId: string,
  window: PageRequest,
  signal?: AbortSignal,
): Promise<PageResult<DiscoveryRequestRecord>> {
  const issues = guardedInputIssues(tenantId, {}, window);
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, discoveryRequestListPath(tenantId, window.page, window.limit), getInit(signal), 200,
    NO_STALE_CODES, (raw) => parsePage(raw, window.page, window.limit, (item) => parseDiscoveryResponse(item, tenantId)));
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}

export async function getDiscoveryRequest(
  session: CoreApiSession,
  tenantId: string,
  requestId: string,
  signal?: AbortSignal,
): Promise<DiscoveryRequestResult> {
  const issues = guardedInputIssues(tenantId, { requestId });
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, discoveryRequestPath(tenantId, requestId), getInit(signal), 200, NO_STALE_CODES,
    (raw) => {
      const request = parseDiscoveryResponse(raw, tenantId);
      requireSameId(request.requestId, requestId, 'discovery request');
      return request;
    });
  return outcome.state === 'ok' ? { kind: 'ok', request: outcome.value } : outcome.failure;
}

export async function cancelDiscovery(
  session: CoreApiSession,
  tenantId: string,
  requestId: string,
  reason: string,
  signal?: AbortSignal,
): Promise<DiscoveryCancelResult> {
  const issues = [
    ...guardedInputIssues(tenantId, { requestId }),
    ...validateDiscoveryCancelReason(reason),
  ];
  if (issues.length > 0) return invalidInput(issues);
  const init = jsonMutationInit('POST', JSON.stringify({ reason: reason.trim() }), undefined, signal);
  const outcome = await readParsed(session, discoveryCancelPath(tenantId, requestId), init, 200, NO_STALE_CODES,
    (raw) => {
      const request = parseDiscoveryResponse(raw, tenantId);
      requireSameId(request.requestId, requestId, 'discovery request');
      if (request.status !== 'CANCELLED') {
        malformed('cancel response status must be CANCELLED');
      }
      return request;
    });
  return outcome.state === 'ok' ? { kind: 'cancelled', request: outcome.value } : outcome.failure;
}

export async function listDiscoveryCandidates(
  session: CoreApiSession,
  tenantId: string,
  requestId: string,
  window: PageRequest,
  signal?: AbortSignal,
): Promise<PageResult<DiscoveryCandidateRecord>> {
  const issues = guardedInputIssues(tenantId, { requestId }, window);
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, discoveryCandidatesPath(tenantId, requestId, window.page, window.limit),
    getInit(signal), 200, NO_STALE_CODES,
    (raw) => parsePage(raw, window.page, window.limit, (item) => parseDiscoveryCandidate(item, tenantId, requestId)));
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}

export async function listDiscoveryEvidence(
  session: CoreApiSession,
  tenantId: string,
  requestId: string,
  window: PageRequest,
  signal?: AbortSignal,
): Promise<PageResult<DiscoveryEvidenceRecord>> {
  const issues = guardedInputIssues(tenantId, { requestId }, window);
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, discoveryEvidencePath(tenantId, requestId, window.page, window.limit),
    getInit(signal), 200, NO_STALE_CODES,
    (raw) => parsePage(raw, window.page, window.limit, (item) => parseDiscoveryEvidence(item, tenantId, requestId)));
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}
