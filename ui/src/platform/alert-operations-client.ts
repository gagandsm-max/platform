/**
 * Alert lifecycle operations (OP-ALERT-EVENTS/ACK/ASSIGN/NOTE/RESOLVE/CLOSE/MUTE/BULK) against
 * AlertController. Optimistic concurrency follows the Core exactly: the detail read issues
 * ETag "<version>", every versioned action sends If-Match "<version>" plus the same
 * expectedVersion in the body, and a stale version is 409 STALE_VERSION. Unmute is unversioned.
 * Every call resolves to an explicit outcome; transport failures never reject.
 */

import {
  type CoreApiSession,
  type CoreFailure,
  type CoreRequestInit,
  asRecord,
  contextMismatch,
  getInit,
  invalidInput,
  isPositiveSafeInteger,
  jsonMutationInit,
  malformed,
  optRecord,
  optString,
  parseQuotedRevision,
  quoteRevision,
  readParsed,
  reqEnum,
  reqInteger,
  reqString,
  reqUuid,
  requireSameId,
  stringArray,
  tenantRoot,
} from './core-api-http.js';
import { isUuid } from './metric-observations.js';

export const ALERT_LIFECYCLE_STATES = [
  'NEW', 'ASSIGNED', 'ACKNOWLEDGED', 'INVESTIGATING', 'MONITORING_RECOVERY', 'RESOLVED', 'CLOSED',
] as const;
export type AlertLifecycleState = typeof ALERT_LIFECYCLE_STATES[number];

/** Lifecycle states from which acknowledge is an idempotent no-op in AlertLifecycleService. */
export const ACK_NO_OP_STATES: readonly AlertLifecycleState[] = ['ACKNOWLEDGED', 'INVESTIGATING', 'MONITORING_RECOVERY', 'RESOLVED'];

export const ALERT_STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

/** assigneeRef 1..256 (AlertLifecycleService.assign). */
export const ASSIGNEE_MAX = 256;
/**
 * The service accepts notes of 1..4000 characters, but the note is stored in
 * alert_lifecycle_event.reason VARCHAR(2000), so longer notes cannot be persisted.
 */
export const NOTE_MAX = 2000;
/** Resolve/close reasons are stored in alert_lifecycle_event.reason VARCHAR(2000). */
export const REASON_MAX = 2000;
/** Mute reasons are stored in alert_mute.reason VARCHAR(1000). */
export const MUTE_REASON_MAX = 1000;
export const BULK_MAX = 100;

export interface AlertRecord {
  readonly alertId: string;
  readonly alertKey: string;
  readonly entityId: string;
  readonly policyId: string | null;
  readonly policyVersionNo: number | null;
  readonly semanticState: string;
  readonly severity: string;
  readonly confidence: string;
  readonly lifecycleState: AlertLifecycleState;
  readonly assigneeRef: string | null;
  readonly overlayFlags: readonly string[];
  readonly occurrenceCount: number | null;
  readonly firstFiredAt: string | null;
  readonly lastEvaluatedAt: string | null;
  readonly evidenceRef: string | null;
  readonly incidentId: string | null;
  readonly version: number;
}

export interface AlertLifecycleEvent {
  readonly eventId: string;
  readonly seq: number;
  readonly fromState: string;
  readonly toState: string;
  readonly actorType: string;
  readonly actorId: string;
  readonly reason: string | null;
  readonly detail: Readonly<Record<string, unknown>>;
  readonly occurredAt: string;
}

export type Read<T> =
  | { readonly state: 'ok'; readonly value: T }
  | { readonly state: 'failed'; readonly failure: CoreFailure };

export type ActionOutcome =
  | { readonly state: 'applied'; readonly alert: AlertRecord; readonly noChange: boolean }
  | { readonly state: 'failed'; readonly failure: CoreFailure };

export const isMuted = (alert: Pick<AlertRecord, 'overlayFlags'>): boolean => alert.overlayFlags.includes('MUTED');

function optInteger(raw: Record<string, unknown>, field: string): number | null {
  const value = raw[field];
  if (value == null) {
    return null;
  }
  if (typeof value !== 'number' || !Number.isSafeInteger(value)) {
    malformed(`${field} must be an integer or null`);
  }
  return value;
}

export function parseAlertRecord(raw: unknown, expectedAlertId: string): AlertRecord {
  const body = asRecord(raw, 'alert');
  const alertId = reqUuid(body, 'alertId');
  requireSameId(alertId, expectedAlertId, 'alert');
  if (body.sourceKind !== 'ALERT_CURRENT') {
    malformed('sourceKind must be ALERT_CURRENT');
  }
  const version = reqInteger(body, 'version', 1);
  return {
    alertId,
    alertKey: reqString(body, 'alertKey'),
    entityId: reqString(body, 'entityId'),
    policyId: optString(body, 'policyId'),
    policyVersionNo: optInteger(body, 'policyVersionNo'),
    semanticState: reqString(body, 'semanticState'),
    severity: reqString(body, 'severity'),
    confidence: reqString(body, 'confidence'),
    lifecycleState: reqEnum(body, 'lifecycleState', ALERT_LIFECYCLE_STATES),
    assigneeRef: optString(body, 'assigneeRef'),
    overlayFlags: stringArray(body, 'overlayFlags'),
    occurrenceCount: optInteger(body, 'occurrenceCount'),
    firstFiredAt: optString(body, 'firstFiredAt'),
    lastEvaluatedAt: optString(body, 'lastEvaluatedAt'),
    evidenceRef: optString(body, 'evidenceRef'),
    incidentId: optString(body, 'incidentId'),
    version,
  };
}

/** The entity tag must agree with the body version when the Core sends one. */
function parseVersionedAlert(raw: unknown, response: Response, alertId: string): AlertRecord {
  const alert = parseAlertRecord(raw, alertId);
  const etag = response.headers.get('etag');
  if (etag !== null) {
    const tagged = parseQuotedRevision(etag);
    if (tagged === null) {
      malformed('ETag is not a quoted version');
    }
    if (tagged !== alert.version) {
      contextMismatch('ETag does not match the alert version');
    }
  }
  return alert;
}

export function parseLifecycleEvents(raw: unknown): readonly AlertLifecycleEvent[] {
  if (!Array.isArray(raw)) {
    malformed('lifecycle events must be an array');
  }
  const events = raw.map((item): AlertLifecycleEvent => {
    const body = asRecord(item, 'event');
    const occurredAt = reqString(body, 'occurredAt');
    if (Number.isNaN(Date.parse(occurredAt))) {
      malformed('occurredAt must be a timestamp');
    }
    return {
      eventId: reqUuid(body, 'eventId'),
      seq: reqInteger(body, 'seq', 0),
      fromState: reqString(body, 'fromState'),
      toState: reqString(body, 'toState'),
      actorType: reqString(body, 'actorType'),
      actorId: reqString(body, 'actorId'),
      reason: optString(body, 'reason'),
      detail: optRecord(body, 'detail'),
      occurredAt,
    };
  });
  return [...events].sort((a, b) => a.seq - b.seq);
}

const alertRoot = (tenantId: string, alertId: string): string => {
  if (!isUuid(alertId)) {
    throw new Error('alertId must be a canonical UUID');
  }
  return `${tenantRoot(tenantId)}/alerts/${encodeURIComponent(alertId)}`;
};

function guardIds(tenantId: string, alertId: string): CoreFailure | null {
  if (!isUuid(tenantId) || !isUuid(alertId)) {
    return invalidInput(['tenant and alert must be canonical UUIDs']);
  }
  return null;
}

export async function readAlert(
  session: CoreApiSession, tenantId: string, alertId: string, signal?: AbortSignal,
): Promise<Read<AlertRecord>> {
  const bad = guardIds(tenantId, alertId);
  if (bad) return { state: 'failed', failure: bad };
  const result = await readParsed(session, alertRoot(tenantId, alertId), getInit(signal), 200, ALERT_STALE_CODES,
    (raw, response) => parseVersionedAlert(raw, response, alertId));
  return result.state === 'ok' ? { state: 'ok', value: result.value } : result;
}

export async function readAlertEvents(
  session: CoreApiSession, tenantId: string, alertId: string, signal?: AbortSignal,
): Promise<Read<readonly AlertLifecycleEvent[]>> {
  const bad = guardIds(tenantId, alertId);
  if (bad) return { state: 'failed', failure: bad };
  const result = await readParsed(session, `${alertRoot(tenantId, alertId)}/events`, getInit(signal), 200,
    ALERT_STALE_CODES, (raw) => parseLifecycleEvents(raw));
  return result.state === 'ok' ? { state: 'ok', value: result.value } : result;
}

export type AlertAction =
  | { readonly kind: 'acknowledge'; readonly note?: string }
  | { readonly kind: 'assign'; readonly assigneeRef: string; readonly reason?: string }
  | { readonly kind: 'note'; readonly note: string }
  | { readonly kind: 'resolve'; readonly reason: string }
  | { readonly kind: 'close'; readonly reason: string }
  | { readonly kind: 'mute'; readonly until: string; readonly reason: string };

const trimmed = (value: string | undefined): string => (value ?? '').trim();

/** Mirrors the Core's own validation so obviously invalid requests are never sent. */
export function alertActionIssues(action: AlertAction, now: number = Date.now()): string[] {
  switch (action.kind) {
    case 'acknowledge':
      return trimmed(action.note).length > NOTE_MAX ? [`Note must be at most ${NOTE_MAX} characters`] : [];
    case 'assign': {
      const issues: string[] = [];
      const ref = trimmed(action.assigneeRef);
      if (ref.length === 0) issues.push('Assignee is required');
      if (ref.length > ASSIGNEE_MAX) issues.push(`Assignee must be at most ${ASSIGNEE_MAX} characters`);
      if (trimmed(action.reason).length > REASON_MAX) issues.push(`Reason must be at most ${REASON_MAX} characters`);
      return issues;
    }
    case 'note': {
      const length = trimmed(action.note).length;
      if (length === 0) return ['Note is required'];
      return length > NOTE_MAX ? [`Note must be at most ${NOTE_MAX} characters`] : [];
    }
    case 'resolve':
    case 'close': {
      const length = trimmed(action.reason).length;
      if (length === 0) return ['Reason is required'];
      return length > REASON_MAX ? [`Reason must be at most ${REASON_MAX} characters`] : [];
    }
    case 'mute': {
      const issues: string[] = [];
      const until = Date.parse(action.until);
      if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,9})?)?Z$/.test(action.until) || Number.isNaN(until)) {
        issues.push('Mute end must be a valid date and time');
      } else if (until <= now) {
        issues.push('Mute end must be in the future');
      }
      const reason = trimmed(action.reason).length;
      if (reason === 0) issues.push('Reason is required');
      if (reason > MUTE_REASON_MAX) issues.push(`Reason must be at most ${MUTE_REASON_MAX} characters`);
      return issues;
    }
  }
}

function actionBody(action: AlertAction, expectedVersion: number): Record<string, unknown> {
  switch (action.kind) {
    case 'acknowledge':
      return trimmed(action.note) ? { expectedVersion, note: trimmed(action.note) } : { expectedVersion };
    case 'assign':
      return trimmed(action.reason)
        ? { expectedVersion, assigneeRef: trimmed(action.assigneeRef), reason: trimmed(action.reason) }
        : { expectedVersion, assigneeRef: trimmed(action.assigneeRef) };
    case 'note':
      return { expectedVersion, note: trimmed(action.note) };
    case 'resolve':
    case 'close':
      return { expectedVersion, reason: trimmed(action.reason) };
    case 'mute':
      return { expectedVersion, until: action.until, reason: trimmed(action.reason) };
  }
}

/** Builds the versioned request; exported for contract tests. */
export function alertActionRequest(
  tenantId: string, alertId: string, action: AlertAction, expectedVersion: number,
): { readonly path: string; readonly init: CoreRequestInit } {
  return {
    path: `${alertRoot(tenantId, alertId)}:${action.kind}`,
    init: jsonMutationInit('POST', JSON.stringify(actionBody(action, expectedVersion)), {
      'If-Match': quoteRevision(expectedVersion),
    }),
  };
}

export async function applyAlertAction(
  session: CoreApiSession, tenantId: string, alertId: string, action: AlertAction, expectedVersion: number,
): Promise<ActionOutcome> {
  const bad = guardIds(tenantId, alertId);
  if (bad) return { state: 'failed', failure: bad };
  if (!isPositiveSafeInteger(expectedVersion)) {
    return { state: 'failed', failure: invalidInput(['expected version must be a positive integer']) };
  }
  const issues = alertActionIssues(action);
  if (issues.length > 0) {
    return { state: 'failed', failure: invalidInput(issues) };
  }
  const { path, init } = alertActionRequest(tenantId, alertId, action, expectedVersion);
  const result = await readParsed(session, path, init, 200, ALERT_STALE_CODES,
    (raw, response) => parseVersionedAlert(raw, response, alertId));
  if (result.state !== 'ok') return result;
  // The Core returns the unchanged alert when an acknowledge/resolve is already in effect.
  return { state: 'applied', alert: result.value, noChange: result.value.version === expectedVersion };
}

/** DELETE /alerts/{id}/mute takes no version precondition; the optional reason is a query parameter. */
export function unmuteRequest(tenantId: string, alertId: string, reason?: string): { readonly path: string; readonly init: CoreRequestInit } {
  const text = trimmed(reason);
  const query = text ? `?${new URLSearchParams({ reason: text }).toString()}` : '';
  return {
    path: `${alertRoot(tenantId, alertId)}/mute${query}`,
    init: { method: 'DELETE', headers: { Accept: 'application/json' } },
  };
}

export async function unmuteAlert(
  session: CoreApiSession, tenantId: string, alertId: string, reason?: string,
): Promise<ActionOutcome> {
  const bad = guardIds(tenantId, alertId);
  if (bad) return { state: 'failed', failure: bad };
  if (trimmed(reason).length > MUTE_REASON_MAX) {
    return { state: 'failed', failure: invalidInput([`Reason must be at most ${MUTE_REASON_MAX} characters`]) };
  }
  const { path, init } = unmuteRequest(tenantId, alertId, reason);
  const result = await readParsed(session, path, init, 200, ALERT_STALE_CODES,
    (raw, response) => parseVersionedAlert(raw, response, alertId));
  if (result.state !== 'ok') return result;
  return { state: 'applied', alert: result.value, noChange: false };
}

export type BulkAction = 'ACKNOWLEDGE';

export interface BulkTarget {
  readonly alertId: string;
  readonly expectedVersion: number;
}

export interface BulkItemResult {
  readonly alertId: string;
  readonly result: 'APPLIED' | 'FAILED';
  readonly errorCode: string | null;
  readonly version: number | null;
  /** APPLIED with an unchanged version: the action was already in effect. */
  readonly noChange: boolean;
}

export function parseBulkResults(raw: unknown, targets: readonly BulkTarget[]): readonly BulkItemResult[] {
  if (!Array.isArray(raw)) {
    malformed('bulk results must be an array');
  }
  if (raw.length !== targets.length) {
    contextMismatch('bulk results do not match the submitted alerts');
  }
  const expected = new Map(targets.map((t) => [t.alertId.toLowerCase(), t.expectedVersion]));
  const seen = new Set<string>();
  return raw.map((item): BulkItemResult => {
    const body = asRecord(item, 'bulk result');
    const alertId = reqUuid(body, 'alertId');
    const key = alertId.toLowerCase();
    if (!expected.has(key) || seen.has(key)) {
      contextMismatch('bulk result names an alert that was not submitted');
    }
    seen.add(key);
    const result = reqEnum(body, 'result', ['APPLIED', 'FAILED'] as const);
    const errorCode = optString(body, 'errorCode');
    const version = optInteger(body, 'version');
    if (result === 'APPLIED' && (version === null || version < 1)) {
      malformed('applied bulk result must report the resulting version');
    }
    if (result === 'FAILED' && !errorCode) {
      malformed('failed bulk result must report an error code');
    }
    return { alertId, result, errorCode, version, noChange: result === 'APPLIED' && version === expected.get(key) };
  });
}

export async function bulkAlertAction(
  session: CoreApiSession, tenantId: string, action: BulkAction, targets: readonly BulkTarget[],
): Promise<Read<readonly BulkItemResult[]>> {
  if (!isUuid(tenantId)) {
    return { state: 'failed', failure: invalidInput(['tenant must be a canonical UUID']) };
  }
  if (targets.length < 1 || targets.length > BULK_MAX) {
    return { state: 'failed', failure: invalidInput([`Select from 1 to ${BULK_MAX} alerts`]) };
  }
  if (targets.some((t) => !isUuid(t.alertId) || !isPositiveSafeInteger(t.expectedVersion))
    || new Set(targets.map((t) => t.alertId.toLowerCase())).size !== targets.length) {
    return { state: 'failed', failure: invalidInput(['each selected alert needs a valid id and version']) };
  }
  const body = { items: targets.map((t) => ({ alertId: t.alertId, expectedVersion: t.expectedVersion })), action };
  const result = await readParsed(session, `${tenantRoot(tenantId)}/alerts:bulk-action`,
    jsonMutationInit('POST', JSON.stringify(body), {}), 202, ALERT_STALE_CODES, (raw) => parseBulkResults(raw, targets));
  return result.state === 'ok' ? { state: 'ok', value: result.value } : result;
}
