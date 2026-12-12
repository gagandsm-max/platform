/**
 * Operational reporting (Platform_17 §119.12 OP-RPT-*) over ReportingController.
 * Definitions, scheduled obligations and runs are parsed strictly from the Java DTOs; report
 * contents are never computed here. Artifacts are PDF or CSV only, fetched through the
 * authenticated session transport, checksum-verified against X-Content-SHA256 and handed to
 * the caller as bytes that are never stored.
 * Permissions (Core-enforced): reports.run reads/starts/cancels runs and reads definitions and
 * schedules; reports.manage writes definitions and schedules; reports.download reads artifacts.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  type CoreRequestInit,
  type Page,
  asRecord,
  contextMismatch,
  failureFromResponse,
  getInit,
  invalidInput,
  invalidResponse,
  isPositiveSafeInteger,
  isRecord,
  jsonMutationInit,
  malformed,
  optString,
  optUuid,
  pageIssues,
  parsePage,
  parseQuotedRevision,
  quoteRevision,
  readParsed,
  reqEnum,
  reqInteger,
  reqString,
  reqUuid,
  requireSameId,
  requireSameTenant,
  requireUuid,
  send,
  stringArray,
  tenantRoot,
} from './core-api-http.js';

export const REPORT_FORMATS = ['PDF', 'CSV'] as const;
export type ReportFormat = (typeof REPORT_FORMATS)[number];
export const REPORT_TYPES = [
  'HEALTH_SUMMARY',
  'ALERT_INCIDENT_SUMMARY',
  'AVAILABILITY',
  'MONITORING_COVERAGE',
  'HISTORICAL_PERFORMANCE',
  'RCA_EVIDENCE',
  'RESPONSE_RESOLUTION',
  'OPERATIONAL_EXECUTIVE',
] as const;
export type ReportType = (typeof REPORT_TYPES)[number];
export const OBLIGATION_STATES = ['ACTIVE', 'PAUSED', 'CANCELLED'] as const;
export type ObligationState = (typeof OBLIGATION_STATES)[number];
export const RUN_STATES = ['QUEUED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELLED', 'EXPIRED'] as const;
export type RunState = (typeof RUN_STATES)[number];
export const TERMINAL_RUN_STATES: readonly RunState[] = ['SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELLED', 'EXPIRED'];
export const ARTIFACT_STATES = ['GENERATING', 'AVAILABLE', 'EXPIRED', 'REVOKED'] as const;
export type ArtifactState = (typeof ARTIFACT_STATES)[number];
export const REPORT_SCOPE_DOMAINS = ['network', 'infra'] as const;
/** The only delivery mode the Core defines; recipients are recorded but nothing sends to them. */
export const OBLIGATION_DELIVERY = 'ARTIFACT_ONLY';

export const REPORT_NAME_MAX = 160;
export const RRULE_MAX = 256;
export const TIMEZONE_MAX = 64;
export const RUN_CANCEL_REASON_MAX = 500;
export const RUN_WINDOW_MAX_DAYS = 90;
export const REPORT_PAGE_LIMIT = 50;

const STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

export type ReportScalar = string | number | boolean | null;

export interface ReportScope {
  readonly siteId: string | null;
  readonly groupId: string | null;
  readonly domain: string | null;
}

export interface ReportDefinitionRecord {
  readonly reportDefId: string;
  readonly tenantId: string;
  readonly name: string;
  readonly type: string;
  readonly scope: ReportScope;
  readonly format: ReportFormat;
  readonly brandingRef: string | null;
  readonly currentVersionNo: number;
  readonly version: number;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface ReportObligationRecord {
  readonly obligationId: string;
  readonly tenantId: string;
  readonly reportDefId: string;
  readonly rrule: string;
  readonly timezone: string;
  readonly recipients: readonly string[];
  readonly delivery: string;
  readonly state: ObligationState;
  readonly ownerPrincipal: string;
  readonly version: number;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface ReportArtifactSummary {
  readonly artifactId: string;
  readonly format: ReportFormat;
  readonly sha256: string;
  readonly sizeBytes: number;
  readonly state: ArtifactState;
  readonly expiresAt: string;
}

export interface ReportRunRecord {
  readonly runId: string;
  readonly tenantId: string;
  readonly reportDefId: string;
  readonly definitionVersionNo: number;
  readonly obligationId: string | null;
  readonly plannedAt: string | null;
  readonly requestedBy: string;
  readonly state: RunState;
  readonly quality: Readonly<Record<string, ReportScalar>>;
  readonly failureCode: string | null;
  readonly version: number;
  readonly createdAt: string;
  readonly updatedAt: string;
  /** Present on create/get only; the run list never carries it. */
  readonly artifact: ReportArtifactSummary | null;
}

export type ReadResult<T> = { readonly kind: 'ok'; readonly value: T } | CoreFailure;
export type MutationResult<T> = { readonly kind: 'ok'; readonly value: T } | CoreFailure;

export function isTerminalRunState(state: RunState): boolean {
  return TERMINAL_RUN_STATES.includes(state);
}

export function isCoreFailure<T>(result: ReadResult<T>): result is CoreFailure {
  return (result as { kind: string }).kind !== 'ok';
}

// ---------------------------------------------------------------- paths

export function reportDefinitionsPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/report-definitions`;
}

export function reportDefinitionPath(tenantId: string, reportDefId: string): string {
  requireUuid('reportDefId', reportDefId);
  return `${reportDefinitionsPath(tenantId)}/${encodeURIComponent(reportDefId)}`;
}

export function reportObligationsPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/report-obligations`;
}

export type ObligationTransition = 'pause' | 'resume' | 'cancel';

export function reportObligationPath(tenantId: string, obligationId: string, transition?: ObligationTransition): string {
  requireUuid('obligationId', obligationId);
  return `${reportObligationsPath(tenantId)}/${encodeURIComponent(obligationId)}${transition ? `:${transition}` : ''}`;
}

export function reportRunsPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/report-runs`;
}

export function reportRunPath(
  tenantId: string,
  runId: string,
  suffix: '' | ':cancel' | '/artifact' | '/artifact:revoke' = '',
): string {
  requireUuid('runId', runId);
  return `${reportRunsPath(tenantId)}/${encodeURIComponent(runId)}${suffix}`;
}

// ---------------------------------------------------------------- parsing

function reqTimestamp(raw: Record<string, unknown>, field: string): string {
  const value = reqString(raw, field);
  if (Number.isNaN(Date.parse(value))) malformed(`${field} must be an ISO-8601 timestamp`);
  return value;
}

function optTimestamp(raw: Record<string, unknown>, field: string): string | null {
  const value = optString(raw, field);
  if (value !== null && Number.isNaN(Date.parse(value))) malformed(`${field} must be an ISO-8601 timestamp or null`);
  return value;
}

function parseScope(raw: Record<string, unknown>): ReportScope {
  const value = raw.scope;
  if (value == null) return { siteId: null, groupId: null, domain: null };
  if (!isRecord(value)) malformed('scope must be an object');
  const text = (key: string): string | null => {
    const v = value[key];
    if (v == null) return null;
    if (typeof v !== 'string') malformed(`scope.${key} must be a string`);
    return v;
  };
  return { siteId: text('siteId'), groupId: text('groupId'), domain: text('domain') };
}

function parseQuality(raw: Record<string, unknown>): Readonly<Record<string, ReportScalar>> {
  const value = raw.quality;
  if (value == null) return {};
  if (!isRecord(value)) malformed('quality must be an object');
  const out: Record<string, ReportScalar> = {};
  for (const [key, v] of Object.entries(value)) {
    if (v === null) {
      out[key] = null;
    } else if (typeof v === 'string' || typeof v === 'boolean') {
      out[key] = v;
    } else if (typeof v === 'number' && Number.isFinite(v)) {
      out[key] = v;
    }
  }
  return out;
}

export function parseReportDefinition(raw: unknown, expectedTenantId: string): ReportDefinitionRecord {
  const r = asRecord(raw, 'report definition');
  return {
    reportDefId: reqUuid(r, 'reportDefId'),
    tenantId: requireSameTenant(r, expectedTenantId),
    name: reqString(r, 'name'),
    type: reqString(r, 'type'),
    scope: parseScope(r),
    format: reqEnum(r, 'format', REPORT_FORMATS),
    brandingRef: optString(r, 'brandingRef'),
    currentVersionNo: reqInteger(r, 'currentVersionNo', 1),
    version: reqInteger(r, 'version', 1),
    createdAt: reqTimestamp(r, 'createdAt'),
    updatedAt: reqTimestamp(r, 'updatedAt'),
  };
}

export function parseReportObligation(raw: unknown, expectedTenantId: string): ReportObligationRecord {
  const r = asRecord(raw, 'report obligation');
  return {
    obligationId: reqUuid(r, 'obligationId'),
    tenantId: requireSameTenant(r, expectedTenantId),
    reportDefId: reqUuid(r, 'reportDefId'),
    rrule: reqString(r, 'rrule'),
    timezone: reqString(r, 'timezone'),
    recipients: stringArray(r, 'recipients'),
    delivery: reqString(r, 'delivery'),
    state: reqEnum(r, 'state', OBLIGATION_STATES),
    ownerPrincipal: reqString(r, 'ownerPrincipal'),
    version: reqInteger(r, 'version', 1),
    createdAt: reqTimestamp(r, 'createdAt'),
    updatedAt: reqTimestamp(r, 'updatedAt'),
  };
}

function parseArtifact(raw: unknown): ReportArtifactSummary | null {
  if (raw == null) return null;
  const a = asRecord(raw, 'artifact');
  const sha256 = reqString(a, 'sha256').toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(sha256)) malformed('artifact.sha256 must be a SHA-256 hex digest');
  return {
    artifactId: reqUuid(a, 'artifactId'),
    format: reqEnum(a, 'format', REPORT_FORMATS),
    sha256,
    sizeBytes: reqInteger(a, 'sizeBytes', 0),
    state: reqEnum(a, 'state', ARTIFACT_STATES),
    expiresAt: reqTimestamp(a, 'expiresAt'),
  };
}

export function parseReportRun(raw: unknown, expectedTenantId: string): ReportRunRecord {
  const r = asRecord(raw, 'report run');
  return {
    runId: reqUuid(r, 'runId'),
    tenantId: requireSameTenant(r, expectedTenantId),
    reportDefId: reqUuid(r, 'reportDefId'),
    definitionVersionNo: reqInteger(r, 'definitionVersionNo', 1),
    obligationId: optUuid(r, 'obligationId'),
    plannedAt: optTimestamp(r, 'plannedAt'),
    requestedBy: reqString(r, 'requestedBy'),
    state: reqEnum(r, 'state', RUN_STATES),
    quality: parseQuality(r),
    failureCode: optString(r, 'failureCode'),
    version: reqInteger(r, 'version', 1),
    createdAt: reqTimestamp(r, 'createdAt'),
    updatedAt: reqTimestamp(r, 'updatedAt'),
    artifact: parseArtifact(r.artifact),
  };
}

/** Core issues `ETag: "<version>"`; when present it must agree with the body. */
function checkEtag(response: Response, version: number): void {
  const etag = response.headers.get('etag');
  if (etag !== null && parseQuotedRevision(etag) !== version) {
    contextMismatch('ETag version does not match the record version');
  }
}

function parseBareList<T>(raw: unknown, limit: number, parseItem: (item: unknown) => T): readonly T[] {
  if (!Array.isArray(raw)) malformed('list must be a JSON array');
  if (raw.length > limit) contextMismatch('list exceeds the requested limit');
  return raw.map(parseItem);
}

/** Obligation and run lists are bare arrays; another page may exist only when this one is full. */
export interface BareListPage<T> {
  readonly items: readonly T[];
  readonly page: number;
  readonly limit: number;
  readonly mayHaveMore: boolean;
}

// ---------------------------------------------------------------- input validation

export interface ReportDefinitionInput {
  readonly name: string;
  readonly type: string;
  readonly format: string;
  readonly scope: ReportScope;
}

export interface ReportDefinitionPatch {
  readonly name?: string;
  readonly format?: string;
  readonly scope?: ReportScope;
}

const hasControlChars = (value: string): boolean => [...value].some((c) => c.charCodeAt(0) < 32 || c.charCodeAt(0) === 127);

export function reportNameIssues(name: unknown): string[] {
  if (typeof name !== 'string' || name.trim().length === 0 || name.trim().length > REPORT_NAME_MAX || hasControlChars(name)) {
    return [`name must contain 1..${REPORT_NAME_MAX} printable characters`];
  }
  return [];
}

export function reportScopeIssues(scope: ReportScope): string[] {
  const issues: string[] = [];
  if (scope.siteId !== null && !isUuid(scope.siteId)) issues.push('scope.siteId must be a canonical UUID');
  if (scope.groupId !== null && !isUuid(scope.groupId)) issues.push('scope.groupId must be a canonical UUID');
  if (scope.domain !== null && !(REPORT_SCOPE_DOMAINS as readonly string[]).includes(scope.domain)) {
    issues.push('scope.domain must be network or infra');
  }
  return issues;
}

export function formatIssues(format: unknown): string[] {
  return (REPORT_FORMATS as readonly unknown[]).includes(format) ? [] : ['format must be PDF or CSV'];
}

export function validateDefinitionInput(input: ReportDefinitionInput): string[] {
  const issues = [...reportNameIssues(input?.name), ...formatIssues(input?.format)];
  if (!(REPORT_TYPES as readonly string[]).includes(input?.type)) issues.push('type is not a supported report type');
  issues.push(...reportScopeIssues(input?.scope ?? { siteId: null, groupId: null, domain: null }));
  return issues;
}

function scopeBody(scope: ReportScope): Record<string, string> {
  const body: Record<string, string> = {};
  if (scope.siteId !== null) body.siteId = scope.siteId;
  if (scope.groupId !== null) body.groupId = scope.groupId;
  if (scope.domain !== null) body.domain = scope.domain;
  return body;
}

export interface ObligationInput {
  readonly reportDefId: string;
  readonly rrule: string;
  readonly timezone: string;
}

export interface ObligationPatch {
  readonly rrule?: string;
  readonly timezone?: string;
}

export function rruleIssues(rrule: unknown): string[] {
  if (typeof rrule !== 'string' || rrule.trim().length === 0 || rrule.trim().length > RRULE_MAX || hasControlChars(rrule)) {
    return [`rrule must contain 1..${RRULE_MAX} printable characters`];
  }
  if (!/(^|;|:)FREQ=[A-Z]+/i.test(rrule.trim())) return ['rrule must include FREQ=, for example FREQ=WEEKLY;BYDAY=MO'];
  return [];
}

export function timezoneIssues(timezone: unknown): string[] {
  if (typeof timezone !== 'string' || timezone.trim().length === 0 || timezone.trim().length > TIMEZONE_MAX || hasControlChars(timezone)) {
    return [`timezone must contain 1..${TIMEZONE_MAX} printable characters`];
  }
  return [];
}

export interface RunRequestInput {
  readonly definitionId: string;
  readonly from: string | null;
  readonly to: string | null;
}

export function runWindowIssues(from: string | null, to: string | null, now: number = Date.now()): string[] {
  const issues: string[] = [];
  const f = from === null ? null : Date.parse(from);
  const t = to === null ? null : Date.parse(to);
  if (f !== null && Number.isNaN(f)) issues.push('from must be an ISO-8601 timestamp');
  if (t !== null && Number.isNaN(t)) issues.push('to must be an ISO-8601 timestamp');
  if (issues.length > 0) return issues;
  const end = t ?? now;
  const start = f ?? end - 7 * 86_400_000;
  if (end <= start) issues.push('to must be after from');
  else if (end - start > RUN_WINDOW_MAX_DAYS * 86_400_000) issues.push(`the report period must be at most ${RUN_WINDOW_MAX_DAYS} days`);
  return issues;
}

// ---------------------------------------------------------------- definitions

export async function listReportDefinitions(
  session: CoreApiSession,
  tenantId: string,
  window: { readonly page: number; readonly limit: number },
  signal?: AbortSignal,
): Promise<ReadResult<Page<ReportDefinitionRecord>>> {
  const issues = pageIssues(window.page, window.limit);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const path = `${reportDefinitionsPath(tenantId)}?limit=${window.limit}&page=${window.page}`;
  const outcome = await readParsed(session, path, getInit(signal), 200, STALE_CODES,
    (raw) => parsePage(raw, window.page, window.limit, (item) => parseReportDefinition(item, tenantId)));
  return outcome.state === 'ok' ? { kind: 'ok', value: outcome.value } : outcome.failure;
}

function parseDefinitionWithEtag(raw: unknown, response: Response, tenantId: string, reportDefId: string | null): ReportDefinitionRecord {
  const def = parseReportDefinition(raw, tenantId);
  if (reportDefId !== null) requireSameId(def.reportDefId, reportDefId, 'report definition');
  checkEtag(response, def.version);
  return def;
}

export async function getReportDefinition(
  session: CoreApiSession,
  tenantId: string,
  reportDefId: string,
  signal?: AbortSignal,
): Promise<ReadResult<ReportDefinitionRecord>> {
  if (!isUuid(tenantId) || !isUuid(reportDefId)) return invalidInput(['tenantId and reportDefId must be canonical UUIDs']);
  const outcome = await readParsed(session, reportDefinitionPath(tenantId, reportDefId), getInit(signal), 200, STALE_CODES,
    (raw, response) => parseDefinitionWithEtag(raw, response, tenantId, reportDefId));
  return outcome.state === 'ok' ? { kind: 'ok', value: outcome.value } : outcome.failure;
}

export async function createReportDefinition(
  session: CoreApiSession,
  tenantId: string,
  input: ReportDefinitionInput,
  signal?: AbortSignal,
): Promise<MutationResult<ReportDefinitionRecord>> {
  const issues = validateDefinitionInput(input);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const body = JSON.stringify({ name: input.name.trim(), type: input.type, format: input.format, scope: scopeBody(input.scope) });
  const outcome = await readParsed(session, reportDefinitionsPath(tenantId), jsonMutationInit('POST', body, {}, signal), 201, STALE_CODES,
    (raw, response) => parseDefinitionWithEtag(raw, response, tenantId, null));
  return outcome.state === 'ok' ? { kind: 'ok', value: outcome.value } : outcome.failure;
}

function patchInit(body: string, expectedVersion: number, signal?: AbortSignal): CoreRequestInit {
  return {
    method: 'PATCH',
    signal,
    headers: { Accept: 'application/json', 'Content-Type': 'application/json', 'If-Match': quoteRevision(expectedVersion) },
    body,
  };
}

/** Only changed fields are sent; the Core keeps omitted fields. The report type is immutable. */
export async function updateReportDefinition(
  session: CoreApiSession,
  tenantId: string,
  reportDefId: string,
  expectedVersion: number,
  patch: ReportDefinitionPatch,
  signal?: AbortSignal,
): Promise<MutationResult<ReportDefinitionRecord>> {
  const issues: string[] = [];
  if (!isUuid(tenantId) || !isUuid(reportDefId)) issues.push('tenantId and reportDefId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (patch.name !== undefined) issues.push(...reportNameIssues(patch.name));
  if (patch.format !== undefined) issues.push(...formatIssues(patch.format));
  if (patch.scope !== undefined) issues.push(...reportScopeIssues(patch.scope));
  if (patch.name === undefined && patch.format === undefined && patch.scope === undefined) issues.push('no changes to save');
  if (issues.length > 0) return invalidInput(issues);
  const body: Record<string, unknown> = { expectedVersion };
  if (patch.name !== undefined) body.name = patch.name.trim();
  if (patch.format !== undefined) body.format = patch.format;
  if (patch.scope !== undefined) body.scope = scopeBody(patch.scope);
  const outcome = await readParsed(session, reportDefinitionPath(tenantId, reportDefId), patchInit(JSON.stringify(body), expectedVersion, signal),
    200, STALE_CODES, (raw, response) => parseDefinitionWithEtag(raw, response, tenantId, reportDefId));
  return outcome.state === 'ok' ? { kind: 'ok', value: outcome.value } : outcome.failure;
}

// ---------------------------------------------------------------- obligations

export async function listReportObligations(
  session: CoreApiSession,
  tenantId: string,
  window: { readonly page: number; readonly limit: number },
  signal?: AbortSignal,
): Promise<ReadResult<BareListPage<ReportObligationRecord>>> {
  const issues = pageIssues(window.page, window.limit);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const path = `${reportObligationsPath(tenantId)}?limit=${window.limit}&page=${window.page}`;
  const outcome = await readParsed(session, path, getInit(signal), 200, STALE_CODES,
    (raw) => parseBareList(raw, window.limit, (item) => parseReportObligation(item, tenantId)));
  return outcome.state === 'ok'
    ? { kind: 'ok', value: { items: outcome.value, page: window.page, limit: window.limit, mayHaveMore: outcome.value.length === window.limit } }
    : outcome.failure;
}

function parseObligationWithEtag(raw: unknown, response: Response, tenantId: string, obligationId: string | null): ReportObligationRecord {
  const ob = parseReportObligation(raw, tenantId);
  if (obligationId !== null) requireSameId(ob.obligationId, obligationId, 'report obligation');
  checkEtag(response, ob.version);
  return ob;
}

export function validateObligationInput(input: ObligationInput): string[] {
  const issues = [...rruleIssues(input?.rrule), ...timezoneIssues(input?.timezone)];
  if (typeof input?.reportDefId !== 'string' || !isUuid(input.reportDefId)) issues.push('reportDefId must be a canonical UUID');
  return issues;
}

export async function createReportObligation(
  session: CoreApiSession,
  tenantId: string,
  input: ObligationInput,
  signal?: AbortSignal,
): Promise<MutationResult<ReportObligationRecord>> {
  const issues = validateObligationInput(input);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const body = JSON.stringify({
    reportDefId: input.reportDefId,
    rrule: input.rrule.trim(),
    timezone: input.timezone.trim(),
    recipients: [],
    delivery: OBLIGATION_DELIVERY,
  });
  const outcome = await readParsed(session, reportObligationsPath(tenantId), jsonMutationInit('POST', body, {}, signal), 201, STALE_CODES,
    (raw, response) => parseObligationWithEtag(raw, response, tenantId, null));
  if (outcome.state !== 'ok') return outcome.failure;
  if (!uuidEq(outcome.value.reportDefId, input.reportDefId)) return invalidResponse('CONTEXT_MISMATCH', outcome.response);
  return { kind: 'ok', value: outcome.value };
}

const uuidEq = (a: string, b: string): boolean => a.toLowerCase() === b.toLowerCase();

export async function updateReportObligation(
  session: CoreApiSession,
  tenantId: string,
  obligationId: string,
  expectedVersion: number,
  patch: ObligationPatch,
  signal?: AbortSignal,
): Promise<MutationResult<ReportObligationRecord>> {
  const issues: string[] = [];
  if (!isUuid(tenantId) || !isUuid(obligationId)) issues.push('tenantId and obligationId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (patch.rrule !== undefined) issues.push(...rruleIssues(patch.rrule));
  if (patch.timezone !== undefined) issues.push(...timezoneIssues(patch.timezone));
  if (patch.rrule === undefined && patch.timezone === undefined) issues.push('no changes to save');
  if (issues.length > 0) return invalidInput(issues);
  const body: Record<string, unknown> = { expectedVersion };
  if (patch.rrule !== undefined) body.rrule = patch.rrule.trim();
  if (patch.timezone !== undefined) body.timezone = patch.timezone.trim();
  const outcome = await readParsed(session, reportObligationPath(tenantId, obligationId), patchInit(JSON.stringify(body), expectedVersion, signal),
    200, STALE_CODES, (raw, response) => parseObligationWithEtag(raw, response, tenantId, obligationId));
  return outcome.state === 'ok' ? { kind: 'ok', value: outcome.value } : outcome.failure;
}

const TRANSITION_TARGET: Readonly<Record<ObligationTransition, ObligationState>> = {
  pause: 'PAUSED',
  resume: 'ACTIVE',
  cancel: 'CANCELLED',
};

export function allowedObligationTransitions(state: ObligationState): readonly ObligationTransition[] {
  if (state === 'ACTIVE') return ['pause', 'cancel'];
  if (state === 'PAUSED') return ['resume', 'cancel'];
  return [];
}

export async function transitionReportObligation(
  session: CoreApiSession,
  tenantId: string,
  obligationId: string,
  expectedVersion: number,
  transition: ObligationTransition,
  signal?: AbortSignal,
): Promise<MutationResult<ReportObligationRecord>> {
  const issues: string[] = [];
  if (!isUuid(tenantId) || !isUuid(obligationId)) issues.push('tenantId and obligationId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (!(transition in TRANSITION_TARGET)) issues.push('transition must be pause, resume or cancel');
  if (issues.length > 0) return invalidInput(issues);
  const init = jsonMutationInit('POST', undefined, { 'If-Match': quoteRevision(expectedVersion) }, signal);
  const outcome = await readParsed(session, reportObligationPath(tenantId, obligationId, transition), init, 200, STALE_CODES,
    (raw, response) => parseObligationWithEtag(raw, response, tenantId, obligationId));
  if (outcome.state !== 'ok') return outcome.failure;
  if (outcome.value.state !== TRANSITION_TARGET[transition]) return invalidResponse('CONTEXT_MISMATCH', outcome.response);
  return { kind: 'ok', value: outcome.value };
}

// ---------------------------------------------------------------- runs

export async function listReportRuns(
  session: CoreApiSession,
  tenantId: string,
  query: { readonly page: number; readonly limit: number; readonly definitionId?: string | null; readonly state?: RunState | null },
  signal?: AbortSignal,
): Promise<ReadResult<BareListPage<ReportRunRecord>>> {
  const issues = pageIssues(query.page, query.limit);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (query.definitionId != null && !isUuid(query.definitionId)) issues.push('definitionId must be a canonical UUID');
  if (query.state != null && !(RUN_STATES as readonly string[]).includes(query.state)) issues.push('state is not a run state');
  if (issues.length > 0) return invalidInput(issues);
  const params = new URLSearchParams();
  if (query.definitionId) params.set('definition_id', query.definitionId);
  if (query.state) params.set('state', query.state);
  params.set('limit', String(query.limit));
  params.set('page', String(query.page));
  const outcome = await readParsed(session, `${reportRunsPath(tenantId)}?${params.toString()}`, getInit(signal), 200, STALE_CODES,
    (raw) => parseBareList(raw, query.limit, (item) => {
      const run = parseReportRun(item, tenantId);
      if (query.definitionId && !uuidEq(run.reportDefId, query.definitionId)) contextMismatch('run does not belong to the requested report');
      if (query.state && run.state !== query.state) contextMismatch('run state does not match the requested filter');
      return run;
    }));
  return outcome.state === 'ok'
    ? { kind: 'ok', value: { items: outcome.value, page: query.page, limit: query.limit, mayHaveMore: outcome.value.length === query.limit } }
    : outcome.failure;
}

function parseRunWithEtag(raw: unknown, response: Response, tenantId: string, runId: string | null): ReportRunRecord {
  const run = parseReportRun(raw, tenantId);
  if (runId !== null) requireSameId(run.runId, runId, 'report run');
  checkEtag(response, run.version);
  return run;
}

export async function getReportRun(
  session: CoreApiSession,
  tenantId: string,
  runId: string,
  signal?: AbortSignal,
): Promise<ReadResult<ReportRunRecord>> {
  if (!isUuid(tenantId) || !isUuid(runId)) return invalidInput(['tenantId and runId must be canonical UUIDs']);
  const outcome = await readParsed(session, reportRunPath(tenantId, runId), getInit(signal), 200, STALE_CODES,
    (raw, response) => parseRunWithEtag(raw, response, tenantId, runId));
  return outcome.state === 'ok' ? { kind: 'ok', value: outcome.value } : outcome.failure;
}

/** Core answers 202 Accepted; this Core renders synchronously, so the run may already be terminal. */
export async function startReportRun(
  session: CoreApiSession,
  tenantId: string,
  input: RunRequestInput,
  signal?: AbortSignal,
): Promise<MutationResult<ReportRunRecord>> {
  const issues: string[] = [];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (typeof input?.definitionId !== 'string' || !isUuid(input.definitionId)) issues.push('definitionId must be a canonical UUID');
  issues.push(...runWindowIssues(input?.from ?? null, input?.to ?? null));
  if (issues.length > 0) return invalidInput(issues);
  const body: Record<string, unknown> = { definitionId: input.definitionId };
  if (input.from !== null) body.from = input.from;
  if (input.to !== null) body.to = input.to;
  const outcome = await readParsed(session, reportRunsPath(tenantId), jsonMutationInit('POST', JSON.stringify(body), {}, signal), 202, STALE_CODES,
    (raw, response) => parseRunWithEtag(raw, response, tenantId, null));
  if (outcome.state !== 'ok') return outcome.failure;
  if (!uuidEq(outcome.value.reportDefId, input.definitionId)) return invalidResponse('CONTEXT_MISMATCH', outcome.response);
  return { kind: 'ok', value: outcome.value };
}

export async function cancelReportRun(
  session: CoreApiSession,
  tenantId: string,
  runId: string,
  expectedVersion: number,
  reason: string | null,
  signal?: AbortSignal,
): Promise<MutationResult<ReportRunRecord>> {
  const issues: string[] = [];
  if (!isUuid(tenantId) || !isUuid(runId)) issues.push('tenantId and runId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (reason !== null && (reason.length > RUN_CANCEL_REASON_MAX || hasControlChars(reason.replace(/\n/g, ' ')))) {
    issues.push(`reason must be at most ${RUN_CANCEL_REASON_MAX} printable characters`);
  }
  if (issues.length > 0) return invalidInput(issues);
  const body: Record<string, unknown> = { expectedVersion };
  if (reason !== null && reason.trim().length > 0) body.reason = reason.trim();
  const init = jsonMutationInit('POST', JSON.stringify(body), { 'If-Match': quoteRevision(expectedVersion) }, signal);
  const outcome = await readParsed(session, reportRunPath(tenantId, runId, ':cancel'), init, 202, STALE_CODES,
    (raw, response) => parseRunWithEtag(raw, response, tenantId, runId));
  return outcome.state === 'ok' ? { kind: 'ok', value: outcome.value } : outcome.failure;
}

// ---------------------------------------------------------------- bounded run polling

export const RUN_POLL_INTERVAL_MS = 2000;
export const RUN_POLL_MAX_ATTEMPTS = 30;

export type RunPollOutcome =
  | { readonly kind: 'terminal'; readonly run: ReportRunRecord; readonly attempts: number }
  | { readonly kind: 'cap-reached'; readonly run: ReportRunRecord; readonly attempts: number }
  | { readonly kind: 'aborted'; readonly attempts: number }
  | { readonly kind: 'failed'; readonly failure: CoreFailure; readonly attempts: number };

export interface RunPollOptions {
  readonly signal: AbortSignal;
  readonly intervalMs?: number;
  readonly maxAttempts?: number;
  readonly onUpdate?: (run: ReportRunRecord) => void;
  /** Resolves true after the interval, false if aborted first. */
  readonly wait?: (ms: number, signal: AbortSignal) => Promise<boolean>;
}

export function abortableWait(ms: number, signal: AbortSignal): Promise<boolean> {
  return new Promise((resolve) => {
    if (signal.aborted) {
      resolve(false);
      return;
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort);
      resolve(true);
    }, ms);
    const onAbort = () => {
      clearTimeout(timer);
      resolve(false);
    };
    signal.addEventListener('abort', onAbort, { once: true });
  });
}

/**
 * Polls GET /report-runs/{id} until a terminal state, abort or the attempt cap. Never unbounded:
 * at most `maxAttempts` reads, one per interval, and none after the signal aborts.
 */
export async function pollReportRun(
  session: CoreApiSession,
  tenantId: string,
  initial: ReportRunRecord,
  options: RunPollOptions,
): Promise<RunPollOutcome> {
  const interval = options.intervalMs ?? RUN_POLL_INTERVAL_MS;
  const max = Math.max(0, Math.min(options.maxAttempts ?? RUN_POLL_MAX_ATTEMPTS, RUN_POLL_MAX_ATTEMPTS));
  const wait = options.wait ?? abortableWait;
  let run = initial;
  let attempts = 0;
  while (!isTerminalRunState(run.state)) {
    if (attempts >= max) return { kind: 'cap-reached', run, attempts };
    if (!(await wait(interval, options.signal)) || options.signal.aborted) return { kind: 'aborted', attempts };
    attempts += 1;
    const next = await getReportRun(session, tenantId, initial.runId, options.signal);
    if (options.signal.aborted) return { kind: 'aborted', attempts };
    if (isCoreFailure(next)) return { kind: 'failed', failure: next, attempts };
    run = next.value;
    options.onUpdate?.(run);
  }
  return { kind: 'terminal', run, attempts };
}

// ---------------------------------------------------------------- artifact download

export type ChecksumStatus = 'verified' | 'mismatch' | 'not-provided' | 'unverifiable';

export type ArtifactDownloadResult =
  | {
      readonly kind: 'ok';
      readonly bytes: ArrayBuffer;
      readonly format: ReportFormat;
      readonly mediaType: string;
      readonly filename: string;
      readonly sizeBytes: number;
      readonly checksum: Exclude<ChecksumStatus, 'mismatch'>;
      readonly noStore: boolean;
    }
  | { readonly kind: 'checksum-mismatch'; readonly expected: string; readonly actual: string; readonly sizeBytes: number }
  | { readonly kind: 'unsupported-type'; readonly mediaType: string }
  | CoreFailure;

export function formatFromMediaType(contentType: string | null): ReportFormat | null {
  const media = (contentType ?? '').split(';')[0].trim().toLowerCase();
  if (media === 'application/pdf') return 'PDF';
  if (media === 'text/csv') return 'CSV';
  return null;
}

const SAFE_FILENAME = /^[A-Za-z0-9][A-Za-z0-9._ ()-]{0,150}$/;

export function defaultArtifactFilename(runId: string, format: ReportFormat): string {
  return `amrudai-report-${runId}.${format === 'CSV' ? 'csv' : 'pdf'}`;
}

/**
 * Filename from Content-Disposition (RFC 6266 filename* preferred over filename). Anything with
 * path separators, control characters or an extension that disagrees with the format falls back
 * to the Core's default name.
 */
export function artifactFilename(contentDisposition: string | null, runId: string, format: ReportFormat): string {
  const fallback = defaultArtifactFilename(runId, format);
  if (!contentDisposition) return fallback;
  let candidate: string | null = null;
  const extended = /filename\*\s*=\s*(?:UTF-8|utf-8)''([^;]+)/.exec(contentDisposition);
  if (extended) {
    try {
      candidate = decodeURIComponent(extended[1].trim());
    } catch {
      candidate = null;
    }
  }
  if (candidate === null) {
    const quoted = /filename\s*=\s*"((?:[^"\\]|\\.)*)"/.exec(contentDisposition);
    const bare = /filename\s*=\s*([^;"\s]+)/.exec(contentDisposition);
    candidate = quoted ? quoted[1].replace(/\\(.)/g, '$1') : bare ? bare[1] : null;
  }
  if (candidate === null || !SAFE_FILENAME.test(candidate)) return fallback;
  const ext = format === 'CSV' ? '.csv' : '.pdf';
  return candidate.toLowerCase().endsWith(ext) ? candidate : fallback;
}

export async function sha256Hex(bytes: ArrayBuffer): Promise<string | null> {
  const subtle = (globalThis as { crypto?: Crypto }).crypto?.subtle;
  if (!subtle) return null;
  const digest = await subtle.digest('SHA-256', bytes);
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

/**
 * Reads the artifact through the session transport. Bytes are returned only after the checksum
 * (X-Content-SHA256, else the run's artifact.sha256) matches; a mismatch returns no bytes.
 */
/**
 * Revokes a stored artifact (reports.manage). Subsequent downloads return 410 ARTIFACT_EXPIRED.
 * AG 1c33f20d: POST /report-runs/{runId}/artifact:revoke
 */
export async function revokeReportArtifact(
  session: CoreApiSession,
  tenantId: string,
  runId: string,
  signal?: AbortSignal,
): Promise<{ readonly kind: 'ok' } | CoreFailure> {
  if (!isUuid(tenantId) || !isUuid(runId)) return invalidInput(['tenantId and runId must be canonical UUIDs']);
  const outcome = await readParsed(
    session,
    reportRunPath(tenantId, runId, '/artifact:revoke'),
    jsonMutationInit('POST', undefined, {}, signal),
    200,
    STALE_CODES,
    () => null,
  );
  if (outcome.state !== 'ok') return outcome.failure;
  return { kind: 'ok' };
}

export async function downloadReportArtifact(
  session: CoreApiSession,
  tenantId: string,
  runId: string,
  expectedSha256: string | null,
  signal?: AbortSignal,
): Promise<ArtifactDownloadResult> {
  if (!isUuid(tenantId) || !isUuid(runId)) return invalidInput(['tenantId and runId must be canonical UUIDs']);
  const init: CoreRequestInit = { method: 'GET', signal, headers: { Accept: 'application/pdf, text/csv' } };
  const sent = await send(session, reportRunPath(tenantId, runId, '/artifact'), init);
  if (sent.state !== 'ok') return sent.failure;
  const { response } = sent;
  if (response.status !== 200) {
    return response.ok ? invalidResponse('UNEXPECTED_STATUS', response) : failureFromResponse(response, STALE_CODES);
  }
  const mediaType = (response.headers.get('content-type') ?? '').trim();
  const format = formatFromMediaType(mediaType);
  if (!format) return { kind: 'unsupported-type', mediaType };
  let bytes: ArrayBuffer;
  try {
    bytes = await response.arrayBuffer();
  } catch {
    return invalidResponse('MALFORMED_RESPONSE', response);
  }
  const header = response.headers.get('x-content-sha256');
  const headerDigest = header && /^[0-9a-fA-F]{64}$/.test(header.trim()) ? header.trim().toLowerCase() : null;
  if (header !== null && headerDigest === null) {
    return { kind: 'checksum-mismatch', expected: header.trim(), actual: (await sha256Hex(bytes)) ?? 'unavailable', sizeBytes: bytes.byteLength };
  }
  const summaryDigest = expectedSha256 ? expectedSha256.toLowerCase() : null;
  if (headerDigest !== null && summaryDigest !== null && headerDigest !== summaryDigest) {
    return { kind: 'checksum-mismatch', expected: summaryDigest, actual: headerDigest, sizeBytes: bytes.byteLength };
  }
  const expected = headerDigest ?? summaryDigest;
  let checksum: ChecksumStatus = 'not-provided';
  if (expected !== null) {
    const actual = await sha256Hex(bytes);
    if (actual === null) {
      checksum = 'unverifiable';
    } else if (actual !== expected) {
      return { kind: 'checksum-mismatch', expected, actual, sizeBytes: bytes.byteLength };
    } else {
      checksum = 'verified';
    }
  }
  const cacheControl = response.headers.get('cache-control') ?? '';
  return {
    kind: 'ok',
    bytes,
    format,
    mediaType,
    filename: artifactFilename(response.headers.get('content-disposition'), runId, format),
    sizeBytes: bytes.byteLength,
    checksum,
    noStore: cacheControl.split(',').some((d) => d.trim().toLowerCase() === 'no-store'),
  };
}
