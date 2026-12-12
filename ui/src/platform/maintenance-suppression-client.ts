/**
 * Maintenance windows (MaintenanceWindowController) and suppression rules (SuppressionRuleController).
 * Scope uses the shape the Core evaluates: { scopeKind: TENANT|ENTITY|SITE|GROUP, scopeId? }.
 * Cancel, end early, enable and disable send If-Match "<version>"; a stale version is 409 STALE_VERSION.
 * Every call resolves to an explicit outcome; transport failures never reject.
 */

import {
  type CoreApiSession,
  type CoreFailure,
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
  reqBoolean,
  reqEnum,
  reqInteger,
  reqString,
  reqUuid,
  requireSameId,
  requireSameTenant,
  tenantRoot,
} from './core-api-http.js';
import { isUuid } from './metric-observations.js';

export const MAINTENANCE_STATES = ['SCHEDULED', 'ACTIVE', 'ENDED', 'CANCELLED', 'EXPIRED'] as const;
export type MaintenanceState = typeof MAINTENANCE_STATES[number];
export const MAINTENANCE_EFFECTS = ['SUPPRESS_NOTIFICATIONS', 'SUPPRESS_ALERTING', 'EXPECTED_STATE'] as const;
export type MaintenanceEffect = typeof MAINTENANCE_EFFECTS[number];
export const SCOPE_KINDS = ['TENANT', 'ENTITY', 'SITE', 'GROUP'] as const;
export type ScopeKind = typeof SCOPE_KINDS[number];
export const SUPPRESSION_TYPES = ['DEPENDENCY', 'DEDUP', 'FLAP'] as const;
export type SuppressionType = typeof SUPPRESSION_TYPES[number];

export const MAINTENANCE_STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

/** maintenance_window.reason VARCHAR(1000), ticket_ref VARCHAR(128), timezone VARCHAR(64). */
export const MAINTENANCE_REASON_MAX = 1000;
export const TICKET_REF_MAX = 128;
export const TIMEZONE_MAX = 64;
/** suppression_rule.name 1..160 (SuppressionRuleController). */
export const RULE_NAME_MAX = 160;

export type MaintenanceScope =
  | { readonly kind: 'TENANT' }
  | { readonly kind: Exclude<ScopeKind, 'TENANT'>; readonly id: string };

export type ScopeView =
  | { readonly known: true; readonly scope: MaintenanceScope }
  | { readonly known: false; readonly raw: Readonly<Record<string, unknown>> };

export interface MaintenanceWindowRecord {
  readonly windowId: string;
  readonly tenantId: string;
  readonly scope: ScopeView;
  readonly timezone: string;
  readonly startsAt: string;
  readonly endsAt: string;
  readonly effect: MaintenanceEffect;
  readonly state: MaintenanceState;
  readonly reason: string;
  readonly ticketRef: string | null;
  readonly version: number;
}

export interface SuppressionRuleRecord {
  readonly ruleId: string;
  readonly tenantId: string;
  readonly name: string;
  readonly type: SuppressionType;
  readonly scope: Readonly<Record<string, unknown>>;
  readonly definition: Readonly<Record<string, unknown>>;
  readonly enabled: boolean;
  readonly version: number;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export type Result<T> =
  | { readonly state: 'ok'; readonly value: T }
  | { readonly state: 'failed'; readonly failure: CoreFailure };

/** An empty scope matches the whole tenant in AlertGenerationService.matchesScope. */
export function readScope(raw: Readonly<Record<string, unknown>>): ScopeView {
  const keys = Object.keys(raw);
  if (keys.length === 0) {
    return { known: true, scope: { kind: 'TENANT' } };
  }
  const kind = typeof raw.scopeKind === 'string' ? raw.scopeKind.trim().toUpperCase() : null;
  if (kind === 'TENANT' && keys.every((k) => k === 'scopeKind' || k === 'scopeId')) {
    return { known: true, scope: { kind: 'TENANT' } };
  }
  if ((kind === 'ENTITY' || kind === 'SITE' || kind === 'GROUP') && typeof raw.scopeId === 'string'
    && isUuid(raw.scopeId.trim()) && keys.every((k) => k === 'scopeKind' || k === 'scopeId')) {
    return { known: true, scope: { kind, id: raw.scopeId.trim() } };
  }
  return { known: false, raw };
}

export function scopeBody(scope: MaintenanceScope): Record<string, string> {
  return scope.kind === 'TENANT' ? { scopeKind: 'TENANT' } : { scopeKind: scope.kind, scopeId: scope.id };
}

function isoInstant(raw: Record<string, unknown>, field: string): string {
  const value = reqString(raw, field);
  if (Number.isNaN(Date.parse(value))) {
    malformed(`${field} must be a timestamp`);
  }
  return value;
}

export function parseMaintenanceWindow(raw: unknown, tenantId: string): MaintenanceWindowRecord {
  const body = asRecord(raw, 'maintenance window');
  return {
    windowId: reqUuid(body, 'windowId'),
    tenantId: requireSameTenant(body, tenantId),
    scope: readScope(optRecord(body, 'scope')),
    timezone: reqString(body, 'timezone'),
    startsAt: isoInstant(body, 'startsAt'),
    endsAt: isoInstant(body, 'endsAt'),
    effect: reqEnum(body, 'effect', MAINTENANCE_EFFECTS),
    state: reqEnum(body, 'state', MAINTENANCE_STATES),
    reason: reqString(body, 'reason'),
    ticketRef: optString(body, 'ticketRef'),
    version: reqInteger(body, 'version', 1),
  };
}

export function parseSuppressionRule(raw: unknown, tenantId: string): SuppressionRuleRecord {
  const body = asRecord(raw, 'suppression rule');
  return {
    ruleId: reqUuid(body, 'ruleId'),
    tenantId: requireSameTenant(body, tenantId),
    name: reqString(body, 'name'),
    type: reqEnum(body, 'type', SUPPRESSION_TYPES),
    scope: optRecord(body, 'scope'),
    definition: optRecord(body, 'definition'),
    enabled: reqBoolean(body, 'enabled'),
    version: reqInteger(body, 'version', 1),
    createdAt: isoInstant(body, 'createdAt'),
    updatedAt: isoInstant(body, 'updatedAt'),
  };
}

function parseList<T>(raw: unknown, parseItem: (item: unknown) => T): readonly T[] {
  if (!Array.isArray(raw)) {
    malformed('list response must be an array');
  }
  return raw.map(parseItem);
}

function checkEtag(response: Response, version: number): void {
  const etag = response.headers.get('etag');
  if (etag === null) {
    return;
  }
  const tagged = parseQuotedRevision(etag);
  if (tagged === null) {
    malformed('ETag is not a quoted version');
  }
  if (tagged !== version) {
    contextMismatch('ETag does not match the record version');
  }
}

const guardTenant = (tenantId: string): CoreFailure | null =>
  (isUuid(tenantId) ? null : invalidInput(['tenant must be a canonical UUID']));

const wrap = <T>(result: { state: 'ok'; value: T } | { state: 'failed'; failure: CoreFailure }): Result<T> =>
  (result.state === 'ok' ? { state: 'ok', value: result.value } : result);

export function maintenanceListPath(tenantId: string, state?: MaintenanceState | ''): string {
  const base = `${tenantRoot(tenantId)}/maintenance-windows`;
  return state ? `${base}?${new URLSearchParams({ state }).toString()}` : base;
}

export async function listMaintenanceWindows(
  session: CoreApiSession, tenantId: string, state?: MaintenanceState | '', signal?: AbortSignal,
): Promise<Result<readonly MaintenanceWindowRecord[]>> {
  const bad = guardTenant(tenantId);
  if (bad) return { state: 'failed', failure: bad };
  return wrap(await readParsed(session, maintenanceListPath(tenantId, state), getInit(signal), 200, MAINTENANCE_STALE_CODES,
    (raw) => {
      const items = parseList(raw, (item) => parseMaintenanceWindow(item, tenantId));
      if (state && items.some((w) => w.state !== state)) {
        contextMismatch('maintenance list does not match the requested state');
      }
      return items;
    }));
}

export interface MaintenanceDraft {
  readonly scope: MaintenanceScope;
  readonly timezone: string;
  readonly startsAt: string;
  readonly endsAt: string;
  readonly effect: MaintenanceEffect;
  readonly reason: string;
  readonly ticketRef: string;
}

const INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,9})?)?Z$/;

/** Field-keyed issues mirroring AlertLifecycleService.createMaintenanceWindow and column limits. */
export function maintenanceDraftIssues(draft: MaintenanceDraft): Record<string, string> {
  const issues: Record<string, string> = {};
  if (draft.scope.kind !== 'TENANT' && !isUuid(draft.scope.id.trim())) {
    issues.scopeId = 'Enter the identifier (UUID) of the entity, site or group';
  }
  const start = INSTANT.test(draft.startsAt) ? Date.parse(draft.startsAt) : Number.NaN;
  const end = INSTANT.test(draft.endsAt) ? Date.parse(draft.endsAt) : Number.NaN;
  if (Number.isNaN(start)) issues.startsAt = 'Enter a valid start date and time';
  if (Number.isNaN(end)) issues.endsAt = 'Enter a valid end date and time';
  else if (!Number.isNaN(start) && end <= start) issues.endsAt = 'End must be after start';
  if (!(MAINTENANCE_EFFECTS as readonly string[]).includes(draft.effect)) issues.effect = 'Choose an effect';
  const reason = draft.reason.trim();
  if (reason.length === 0) issues.reason = 'Reason is required';
  else if (reason.length > MAINTENANCE_REASON_MAX) issues.reason = `Reason must be at most ${MAINTENANCE_REASON_MAX} characters`;
  if (draft.ticketRef.trim().length > TICKET_REF_MAX) issues.ticketRef = `Ticket reference must be at most ${TICKET_REF_MAX} characters`;
  const tz = draft.timezone.trim();
  if (tz.length === 0 || tz.length > TIMEZONE_MAX) issues.timezone = 'Choose a time zone';
  return issues;
}

export function maintenanceCreateBody(draft: MaintenanceDraft): Record<string, unknown> {
  const ticket = draft.ticketRef.trim();
  return {
    scope: scopeBody(draft.scope.kind === 'TENANT' ? draft.scope : { kind: draft.scope.kind, id: draft.scope.id.trim() }),
    timezone: draft.timezone.trim(),
    startsAt: draft.startsAt,
    endsAt: draft.endsAt,
    effect: draft.effect,
    reason: draft.reason.trim(),
    ...(ticket ? { ticketRef: ticket } : {}),
  };
}

export async function createMaintenanceWindow(
  session: CoreApiSession, tenantId: string, draft: MaintenanceDraft,
): Promise<Result<MaintenanceWindowRecord>> {
  const bad = guardTenant(tenantId);
  if (bad) return { state: 'failed', failure: bad };
  const issues = maintenanceDraftIssues(draft);
  if (Object.keys(issues).length > 0) {
    return { state: 'failed', failure: { ...invalidInput(Object.values(issues)), fieldErrors: issues } };
  }
  return wrap(await readParsed(session, `${tenantRoot(tenantId)}/maintenance-windows`,
    jsonMutationInit('POST', JSON.stringify(maintenanceCreateBody(draft)), {}), 201, MAINTENANCE_STALE_CODES,
    (raw, response) => {
      const record = parseMaintenanceWindow(raw, tenantId);
      checkEtag(response, record.version);
      return record;
    }));
}

export async function previewMaintenanceScope(
  session: CoreApiSession, tenantId: string, scope: MaintenanceScope,
): Promise<Result<number>> {
  const bad = guardTenant(tenantId);
  if (bad) return { state: 'failed', failure: bad };
  if (scope.kind !== 'TENANT' && !isUuid(scope.id.trim())) {
    return { state: 'failed', failure: invalidInput(['Enter the identifier (UUID) of the entity, site or group']) };
  }
  const body = { scope: scopeBody(scope.kind === 'TENANT' ? scope : { kind: scope.kind, id: scope.id.trim() }) };
  return wrap(await readParsed(session, `${tenantRoot(tenantId)}/maintenance-windows:preview`,
    jsonMutationInit('POST', JSON.stringify(body), {}), 200, MAINTENANCE_STALE_CODES,
    (raw) => reqInteger(asRecord(raw, 'preview'), 'affectedCount', 0)));
}

export type WindowTransition = 'cancel' | 'end-early';

export async function transitionMaintenanceWindow(
  session: CoreApiSession, tenantId: string, windowId: string, transition: WindowTransition, expectedVersion: number,
): Promise<Result<MaintenanceWindowRecord>> {
  const bad = guardTenant(tenantId);
  if (bad) return { state: 'failed', failure: bad };
  if (!isUuid(windowId) || !isPositiveSafeInteger(expectedVersion)) {
    return { state: 'failed', failure: invalidInput(['window id and version are required']) };
  }
  const path = `${tenantRoot(tenantId)}/maintenance-windows/${encodeURIComponent(windowId)}:${transition}`;
  return wrap(await readParsed(session, path,
    jsonMutationInit('POST', undefined, { 'If-Match': quoteRevision(expectedVersion) }), 200, MAINTENANCE_STALE_CODES,
    (raw) => {
      const record = parseMaintenanceWindow(raw, tenantId);
      requireSameId(record.windowId, windowId, 'maintenance window');
      return record;
    }));
}

export async function listSuppressionRules(
  session: CoreApiSession, tenantId: string, signal?: AbortSignal,
): Promise<Result<readonly SuppressionRuleRecord[]>> {
  const bad = guardTenant(tenantId);
  if (bad) return { state: 'failed', failure: bad };
  return wrap(await readParsed(session, `${tenantRoot(tenantId)}/suppression-rules`, getInit(signal), 200,
    MAINTENANCE_STALE_CODES, (raw) => parseList(raw, (item) => parseSuppressionRule(item, tenantId))));
}

export interface SuppressionDraft {
  readonly name: string;
  readonly type: SuppressionType;
  readonly enabled: boolean;
}

export function suppressionDraftIssues(draft: SuppressionDraft): Record<string, string> {
  const issues: Record<string, string> = {};
  const name = draft.name.trim();
  if (name.length === 0) issues.name = 'Name is required';
  else if (name.length > RULE_NAME_MAX) issues.name = `Name must be at most ${RULE_NAME_MAX} characters`;
  if (!(SUPPRESSION_TYPES as readonly string[]).includes(draft.type)) issues.type = 'Choose a rule type';
  return issues;
}

/**
 * The Core stores scope and definition as opaque objects and does not yet define or evaluate
 * their contents, so the UI sends empty objects rather than inventing fields.
 */
export function suppressionCreateBody(draft: SuppressionDraft): Record<string, unknown> {
  return { name: draft.name.trim(), type: draft.type, scope: {}, definition: {}, enabled: draft.enabled };
}

export async function createSuppressionRule(
  session: CoreApiSession, tenantId: string, draft: SuppressionDraft,
): Promise<Result<SuppressionRuleRecord>> {
  const bad = guardTenant(tenantId);
  if (bad) return { state: 'failed', failure: bad };
  const issues = suppressionDraftIssues(draft);
  if (Object.keys(issues).length > 0) {
    return { state: 'failed', failure: { ...invalidInput(Object.values(issues)), fieldErrors: issues } };
  }
  return wrap(await readParsed(session, `${tenantRoot(tenantId)}/suppression-rules`,
    jsonMutationInit('POST', JSON.stringify(suppressionCreateBody(draft)), {}), 201, MAINTENANCE_STALE_CODES,
    (raw, response) => {
      const record = parseSuppressionRule(raw, tenantId);
      checkEtag(response, record.version);
      return record;
    }));
}

export async function setSuppressionRuleEnabled(
  session: CoreApiSession, tenantId: string, ruleId: string, enabled: boolean, expectedVersion: number,
): Promise<Result<SuppressionRuleRecord>> {
  const bad = guardTenant(tenantId);
  if (bad) return { state: 'failed', failure: bad };
  if (!isUuid(ruleId) || !isPositiveSafeInteger(expectedVersion)) {
    return { state: 'failed', failure: invalidInput(['rule id and version are required']) };
  }
  const path = `${tenantRoot(tenantId)}/suppression-rules/${encodeURIComponent(ruleId)}:${enabled ? 'enable' : 'disable'}`;
  return wrap(await readParsed(session, path,
    jsonMutationInit('POST', undefined, { 'If-Match': quoteRevision(expectedVersion) }), 200, MAINTENANCE_STALE_CODES,
    (raw, response) => {
      const record = parseSuppressionRule(raw, tenantId);
      requireSameId(record.ruleId, ruleId, 'suppression rule');
      checkEtag(response, record.version);
      if (record.enabled !== enabled) {
        contextMismatch('rule enablement does not match the request');
      }
      return record;
    }));
}
