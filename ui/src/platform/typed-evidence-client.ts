/**
 * Historical typed evidence reads (ICMP only for browser).
 * Matches EntityTypedEvidenceController + BrowserApiPaths at Codex 62e93ac.
 * Empty/NO_DATA history is never DEVICE_DOWN. FLOW/SYSLOG are refused client-side
 * because Core returns SCOPE_NOT_AUTHORIZED for entity.read alone.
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
  reqEnum,
  reqInteger,
  reqString,
  reqUuid,
  requireSameId,
  requireSameTenant,
  tenantRoot,
} from './core-api-http.js';

export const TYPED_EVIDENCE_FAMILIES = ['ICMP'] as const;
export type TypedEvidenceFamily = (typeof TYPED_EVIDENCE_FAMILIES)[number];

export const TYPED_EVIDENCE_STATES = ['NO_DATA', 'OBSERVED'] as const;
export type TypedEvidenceState = (typeof TYPED_EVIDENCE_STATES)[number];

export const TYPED_EVIDENCE_LIMIT_MIN = 1;
export const TYPED_EVIDENCE_LIMIT_MAX = 100;
export const TYPED_EVIDENCE_WINDOW_MAX_MS = 24 * 60 * 60 * 1000;

export interface TypedEvidenceQuery {
  readonly family: TypedEvidenceFamily;
  readonly from: string;
  readonly to: string;
  readonly limit?: number;
}

export interface TypedObservationRecord {
  readonly observationKind: string;
  readonly schemaVersion: number;
  readonly tenantId: string;
  readonly sensorId: string;
  readonly entityId: string;
  readonly sequenceId: string;
  readonly timestamp: string;
  readonly recordType: string;
  readonly sourceProtocol: string;
  readonly quality: string;
  readonly status: string;
  /** Opaque protocol payload; never projected as numeric metrics. */
  readonly payloadJson: string;
}

export interface TypedEvidenceRecord {
  readonly tenantId: string;
  readonly entityId: string;
  readonly family: TypedEvidenceFamily;
  readonly from: string;
  readonly to: string;
  readonly limit: number;
  readonly state: TypedEvidenceState;
  readonly observations: readonly TypedObservationRecord[];
}

export type TypedEvidenceResult =
  | { readonly kind: 'ok'; readonly evidence: TypedEvidenceRecord }
  | CoreFailure;

export function typedEvidencePath(tenantId: string, entityId: string): string {
  if (!isUuid(tenantId) || !isUuid(entityId)) {
    throw new Error('tenantId and entityId must be canonical UUIDs');
  }
  return `${tenantRoot(tenantId)}/entities/${encodeURIComponent(entityId)}/typed-evidence`;
}

export function validateTypedEvidenceQuery(query: TypedEvidenceQuery): string[] {
  const issues: string[] = [];
  if (!(TYPED_EVIDENCE_FAMILIES as readonly string[]).includes(query.family)) {
    issues.push('family must be ICMP (FLOW/SYSLOG are not browser-authorized)');
  }
  const fromMs = Date.parse(query.from);
  const toMs = Date.parse(query.to);
  if (!Number.isFinite(fromMs) || !Number.isFinite(toMs)) {
    issues.push('from and to must be ISO-8601 instants');
  } else if (!(fromMs < toMs)) {
    issues.push('from must be before to');
  } else if (toMs - fromMs > TYPED_EVIDENCE_WINDOW_MAX_MS) {
    issues.push('time window must be at most 24 hours');
  }
  const limit = query.limit ?? 50;
  if (!Number.isInteger(limit) || limit < TYPED_EVIDENCE_LIMIT_MIN || limit > TYPED_EVIDENCE_LIMIT_MAX) {
    issues.push(`limit must be ${TYPED_EVIDENCE_LIMIT_MIN}..${TYPED_EVIDENCE_LIMIT_MAX}`);
  }
  return issues;
}

export function typedEvidenceQueryString(query: TypedEvidenceQuery): string {
  const issues = validateTypedEvidenceQuery(query);
  if (issues.length > 0) throw new Error(issues[0]);
  const limit = query.limit ?? 50;
  const params = new URLSearchParams({
    family: query.family,
    from: query.from,
    to: query.to,
    limit: String(limit),
  });
  return params.toString();
}

function parseObservation(raw: unknown, tenantId: string, entityId: string): TypedObservationRecord {
  const body = asRecord(raw, 'typed observation');
  const observationKind = reqString(body, 'observationKind');
  if (observationKind !== 'TYPED_EVIDENCE') {
    malformed('observationKind must be TYPED_EVIDENCE');
  }
  const schemaVersion = reqInteger(body, 'schemaVersion');
  if (schemaVersion !== 1) {
    malformed('schemaVersion must be 1');
  }
  const observedEntityId = reqUuid(body, 'entityId');
  requireSameId(observedEntityId, entityId, 'typed observation entity');
  return {
    observationKind,
    schemaVersion,
    tenantId: requireSameTenant(body, tenantId),
    sensorId: reqString(body, 'sensorId'),
    entityId: observedEntityId,
    sequenceId: reqString(body, 'sequenceId'),
    timestamp: reqString(body, 'timestamp'),
    recordType: reqString(body, 'recordType'),
    sourceProtocol: reqString(body, 'sourceProtocol'),
    quality: reqString(body, 'quality'),
    status: reqString(body, 'status'),
    payloadJson: reqString(body, 'payloadJson'),
  };
}

function parseEvidence(raw: unknown, tenantId: string, entityId: string, query: TypedEvidenceQuery): TypedEvidenceRecord {
  const body = asRecord(raw, 'typed evidence');
  const state = reqEnum(body, 'state', TYPED_EVIDENCE_STATES);
  const observationsRaw = body.observations;
  if (!Array.isArray(observationsRaw)) {
    malformed('observations must be an array');
  }
  const observations = observationsRaw.map((item) => parseObservation(item, tenantId, entityId));
  if (state === 'NO_DATA' && observations.length > 0) {
    malformed('NO_DATA cannot carry observations');
  }
  if (state === 'OBSERVED' && observations.length === 0) {
    malformed('OBSERVED requires at least one observation');
  }
  const family = reqEnum(body, 'family', TYPED_EVIDENCE_FAMILIES);
  if (family !== query.family) {
    malformed('typed evidence family must match the request');
  }
  const responseEntityId = reqUuid(body, 'entityId');
  requireSameId(responseEntityId, entityId, 'typed evidence entity');
  return {
    tenantId: requireSameTenant(body, tenantId),
    entityId: responseEntityId,
    family,
    from: reqString(body, 'from'),
    to: reqString(body, 'to'),
    limit: reqInteger(body, 'limit'),
    state,
    observations,
  };
}

/** Customer copy: empty typed history is missing probe evidence, never device-down. */
export function typedEvidenceStateMessage(state: TypedEvidenceState): string {
  switch (state) {
    case 'NO_DATA':
      return 'No ICMP typed evidence was stored for this window. Missing history is not device down.';
    case 'OBSERVED':
      return 'ICMP typed evidence was observed for this window. This is probe history, not a device-down verdict.';
    default:
      return 'Typed evidence state is unrecognized.';
  }
}

export async function getTypedEvidence(
  session: CoreApiSession,
  tenantId: string,
  entityId: string,
  query: TypedEvidenceQuery,
  signal?: AbortSignal,
): Promise<TypedEvidenceResult> {
  const issues: string[] = [];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (!isUuid(entityId)) issues.push('entityId must be a canonical UUID');
  issues.push(...validateTypedEvidenceQuery(query));
  if (issues.length > 0) return invalidInput(issues);

  const path = `${typedEvidencePath(tenantId, entityId)}?${typedEvidenceQueryString(query)}`;
  const outcome = await readParsed(session, path, getInit(signal), 200, NO_STALE_CODES,
    (raw) => parseEvidence(raw, tenantId, entityId, query));
  return outcome.state === 'ok' ? { kind: 'ok', evidence: outcome.value } : outcome.failure;
}
