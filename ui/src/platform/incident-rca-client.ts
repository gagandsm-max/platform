/**
 * Incident lifecycle, revisioned RCA, topology and service-impact reads/writes over the
 * IncidentAndRcaController and TopologyDependencyController routes.
 * Shapes mirror the Java records (Incident, IncidentEvent, RcaInvestigation, RcaRevision, RcaFeedback,
 * EntityDependencyEdge, ServiceImpactService item maps). Request bodies carry only the record
 * components because Core rejects unknown request properties.
 * Writes send If-Match with the quoted incident version the server issued; STALE_VERSION is stale.
 */

import { alertListPath } from './alert-console-contract.js';
import { isUuid } from './metric-observations.js';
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
  optUuid,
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
  stringArray,
  tenantRoot,
} from './core-api-http.js';

export const INCIDENT_STATES = ['OPEN', 'ACKNOWLEDGED', 'INVESTIGATING', 'RESOLVED', 'CLOSED'] as const;
export type IncidentState = (typeof INCIDENT_STATES)[number];
export const INCIDENT_PRIORITIES = ['P1', 'P2', 'P3', 'P4'] as const;
export type IncidentPriority = (typeof INCIDENT_PRIORITIES)[number];
export const RCA_FEEDBACK_VERDICTS = ['ACCEPT', 'REJECT', 'PARTIAL'] as const;
export type RcaFeedbackVerdict = (typeof RCA_FEEDBACK_VERDICTS)[number];

export const INCIDENT_TITLE_MAX = 240;
export const INCIDENT_NOTE_MAX = 4000;
export const INCIDENT_REASON_MAX = 4000;
export const INCIDENT_ASSIGNEE_MAX = 255;
export const INCIDENT_LIST_LIMIT_MAX = 200;
export const RCA_REASON_CODE_MAX = 64;

const STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

export interface IncidentRecord {
  readonly incidentId: string;
  readonly tenantId: string;
  readonly correlationKey: string | null;
  readonly title: string;
  readonly state: IncidentState;
  readonly priority: IncidentPriority;
  readonly ownerRef: string | null;
  readonly rootEntityId: string | null;
  readonly rootAlertCount: number | null;
  readonly splitFrom: string | null;
  readonly rcaStatus: string | null;
  readonly itsmSyncState: string | null;
  readonly openedAt: string | null;
  readonly resolvedAt: string | null;
  readonly closedAt: string | null;
  readonly reopenOf: string | null;
  readonly version: number;
  readonly createdAt: string | null;
  readonly updatedAt: string | null;
}

export interface IncidentEventRecord {
  readonly eventId: string;
  readonly incidentId: string;
  readonly seq: number;
  readonly type: string;
  readonly actor: string;
  readonly reason: string | null;
  readonly detail: Readonly<Record<string, unknown>>;
  readonly occurredAt: string | null;
}

export interface RcaInvestigationRecord {
  readonly rcaId: string;
  readonly incidentId: string;
  readonly state: string;
  readonly currentRevisionNo: number | null;
  readonly version: number;
  readonly createdAt: string | null;
  readonly updatedAt: string | null;
}

/** Advisory Similar Incident Memory — never causal authority (Platform_19). */
export interface AdvisorySimilarIncident {
  readonly incidentId: string;
  readonly state: string | null;
  readonly rcaStatus: string | null;
  readonly matchedEntityCount: number;
  readonly advisoryOnly: true;
  readonly causalAuthority: false;
}

export interface RcaLikelyCause {
  readonly entityId: string | null;
  readonly causalRole: string | null;
  readonly summary: string | null;
  /** Present only when Core attaches advisory similar-incident memory. */
  readonly advisorySimilarIncidents: readonly AdvisorySimilarIncident[];
}

export interface RcaHypothesis {
  readonly hypothesisId: string;
  readonly candidateEntityId: string | null;
  readonly causalRole: string;
  readonly status: string;
  readonly confidence: string;
  readonly supportingEvidenceRefs: readonly (string | null)[];
  readonly contradictingEvidenceRefs: readonly (string | null)[];
  readonly missingExpectedEvidence: readonly (string | null)[];
  readonly expectedEffects: readonly (string | null)[];
  readonly ruleSetVersion: string | null;
  readonly evaluatedAt: string | null;
}

export interface ServiceImpactRecord {
  readonly serviceId: string;
  readonly name: string;
  readonly criticality: string | null;
  readonly redundancyStatus: string;
  readonly semanticState: string;
  readonly healthyMembers: number;
  /** Members in MONITORING_DEGRADED/STALE/UNKNOWN/NO_DATA — not counted as healthy. Null when Core omitted the field. */
  readonly unevaluatedMembers: number | null;
  readonly requiredMinHealthy: number;
  /** True only when healthy≥min, no impacted members, and unevaluated==0. Null when Core omitted the field. */
  readonly restorationVerified: boolean | null;
  readonly impactedEntityIds: readonly string[];
}

export interface RcaRevisionRecord {
  readonly rcaId: string;
  readonly revisionNo: number;
  readonly outcome: string;
  readonly likelyCause: RcaLikelyCause | null;
  readonly confidence: string;
  readonly hypotheses: readonly RcaHypothesis[];
  readonly supportingRefs: readonly (string | null)[];
  readonly contradictingRefs: readonly (string | null)[];
  readonly missingRefs: readonly (string | null)[];
  readonly impactedServices: readonly ServiceImpactRecord[];
  readonly engineVersion: string | null;
  readonly ruleSetVersion: string | null;
  readonly evidenceSetHash: string | null;
  readonly createdAt: string | null;
}

export interface RcaFeedbackRecord {
  readonly feedbackId: string;
  readonly rcaId: string;
  readonly revisionNo: number;
  readonly verdict: string;
  readonly reasonCode: string | null;
  readonly note: string | null;
  readonly actorId: string;
  readonly createdAt: string | null;
}

export interface DependencyEdgeRecord {
  readonly edgeId: string;
  readonly srcEntityId: string;
  readonly dstEntityId: string;
  readonly relationship: string;
  readonly provenance: string | null;
  readonly confidence: string | null;
  readonly observedAt: string | null;
  readonly freshnessTtlSeconds: number;
  readonly active: boolean;
  readonly version: number;
}

export interface TopologyGraphRecord {
  readonly edges: readonly DependencyEdgeRecord[];
  readonly asOf: string;
}

// ---------------------------------------------------------------------------------------------
// Paths

const incidentsPath = (tenantId: string): string => `${tenantRoot(tenantId)}/incidents`;
const incidentPath = (tenantId: string, incidentId: string): string =>
  `${incidentsPath(tenantId)}/${encodeURIComponent(incidentId)}`;
const rcaPath = (tenantId: string, rcaId: string): string => `${tenantRoot(tenantId)}/rca/${encodeURIComponent(rcaId)}`;

export function incidentListPath(
  tenantId: string,
  filters: { readonly state?: string | null; readonly priority?: string | null; readonly owner?: string | null; readonly page: number; readonly limit: number },
): string {
  const query = new URLSearchParams();
  if (filters.state) query.set('state', filters.state);
  if (filters.priority) query.set('priority', filters.priority);
  if (filters.owner) query.set('owner', filters.owner);
  query.set('limit', String(filters.limit));
  query.set('page', String(filters.page));
  return `${incidentsPath(tenantId)}?${query.toString()}`;
}

export const INCIDENT_ACTIONS = [
  'acknowledge', 'assign', 'priority', 'note', 'link-alert', 'unlink-alert', 'resolve', 'close', 'reopen', 'merge',
] as const;
export type IncidentAction = (typeof INCIDENT_ACTIONS)[number];

export function incidentActionPath(tenantId: string, incidentId: string, action: IncidentAction | 'split'): string {
  return `${incidentPath(tenantId, incidentId)}:${action}`;
}

export function topologyGraphPath(tenantId: string, options: { readonly entityId?: string | null; readonly asOf?: string | null } = {}): string {
  const query = new URLSearchParams();
  if (options.entityId) query.set('entity_id', options.entityId);
  if (options.asOf) query.set('as_of', options.asOf);
  const suffix = query.toString();
  return `${tenantRoot(tenantId)}/query/topology:graph${suffix ? `?${suffix}` : ''}`;
}

// ---------------------------------------------------------------------------------------------
// Parsing

function optInteger(raw: Record<string, unknown>, field: string): number | null {
  const value = raw[field];
  if (value == null) return null;
  if (typeof value !== 'number' || !Number.isSafeInteger(value)) malformed(`${field} must be an integer or null`);
  return value;
}

function nullableStringArray(raw: Record<string, unknown>, field: string): readonly (string | null)[] {
  const value = raw[field];
  if (value == null) return [];
  if (!Array.isArray(value) || value.some((item) => item !== null && typeof item !== 'string')) {
    malformed(`${field} must be an array of strings`);
  }
  return [...value] as (string | null)[];
}

function uuidArray(raw: Record<string, unknown>, field: string): readonly string[] {
  const value = raw[field];
  if (value == null) return [];
  if (!Array.isArray(value) || value.some((item) => typeof item !== 'string' || !isUuid(item))) {
    malformed(`${field} must be an array of UUIDs`);
  }
  return [...value] as string[];
}

function scopeString(scope: Readonly<Record<string, unknown>>, field: string): string | null {
  const value = scope[field];
  return typeof value === 'string' && isUuid(value) ? value : null;
}

export function parseIncident(raw: unknown, tenantId: string): IncidentRecord {
  const body = asRecord(raw, 'incident');
  requireSameTenant(body, tenantId);
  const scope = optRecord(body, 'rootScope');
  const alertCount = scope.alertCount;
  return {
    incidentId: reqUuid(body, 'incidentId'),
    tenantId,
    correlationKey: optString(body, 'correlationKey'),
    title: reqString(body, 'title'),
    state: reqEnum(body, 'state', INCIDENT_STATES),
    priority: reqEnum(body, 'priority', INCIDENT_PRIORITIES),
    ownerRef: optString(body, 'ownerRef'),
    rootEntityId: scopeString(scope, 'rootEntityId'),
    rootAlertCount: typeof alertCount === 'number' && Number.isSafeInteger(alertCount) && alertCount >= 0 ? alertCount : null,
    splitFrom: scopeString(scope, 'splitFrom'),
    rcaStatus: optString(body, 'rcaStatus'),
    itsmSyncState: optString(body, 'itsmSyncState'),
    openedAt: optString(body, 'openedAt'),
    resolvedAt: optString(body, 'resolvedAt'),
    closedAt: optString(body, 'closedAt'),
    reopenOf: optUuid(body, 'reopenOf'),
    version: reqInteger(body, 'version', 1),
    createdAt: optString(body, 'createdAt'),
    updatedAt: optString(body, 'updatedAt'),
  };
}

export function parseIncidentEvent(raw: unknown, tenantId: string, incidentId: string): IncidentEventRecord {
  const body = asRecord(raw, 'incident event');
  requireSameTenant(body, tenantId);
  const eventIncident = reqUuid(body, 'incidentId');
  requireSameId(eventIncident, incidentId, 'incident event');
  return {
    eventId: reqUuid(body, 'eventId'),
    incidentId: eventIncident,
    seq: reqInteger(body, 'seq', 0),
    type: reqString(body, 'type'),
    actor: optString(body, 'actor') ?? 'system',
    reason: optString(body, 'reason'),
    detail: optRecord(body, 'detail'),
    occurredAt: optString(body, 'occurredAt'),
  };
}

export function parseRcaInvestigation(raw: unknown, tenantId: string, incidentId: string): RcaInvestigationRecord {
  const body = asRecord(raw, 'rca investigation');
  requireSameTenant(body, tenantId);
  const owner = reqUuid(body, 'incidentId');
  requireSameId(owner, incidentId, 'rca investigation');
  return {
    rcaId: reqUuid(body, 'rcaId'),
    incidentId: owner,
    state: reqString(body, 'state'),
    currentRevisionNo: optInteger(body, 'currentRevisionNo'),
    version: reqInteger(body, 'version', 1),
    createdAt: optString(body, 'createdAt'),
    updatedAt: optString(body, 'updatedAt'),
  };
}

function parseHypothesis(raw: unknown): RcaHypothesis {
  const body = asRecord(raw, 'hypothesis');
  return {
    hypothesisId: reqString(body, 'hypothesisId'),
    candidateEntityId: optUuid(body, 'candidateEntityId'),
    causalRole: reqString(body, 'causalRole'),
    status: reqString(body, 'status'),
    confidence: reqString(body, 'confidence'),
    supportingEvidenceRefs: nullableStringArray(body, 'supportingEvidenceRefs'),
    contradictingEvidenceRefs: nullableStringArray(body, 'contradictingEvidenceRefs'),
    missingExpectedEvidence: nullableStringArray(body, 'missingExpectedEvidence'),
    expectedEffects: nullableStringArray(body, 'expectedEffects'),
    ruleSetVersion: optString(body, 'ruleSetVersion'),
    evaluatedAt: optString(body, 'evaluatedAt'),
  };
}

function optionalNonNegInt(raw: Record<string, unknown>, field: string): number | null {
  if (!(field in raw) || raw[field] === null || raw[field] === undefined) return null;
  return reqInteger(raw, field, 0);
}

function optionalBoolean(raw: Record<string, unknown>, field: string): boolean | null {
  if (!(field in raw) || raw[field] === null || raw[field] === undefined) return null;
  return reqBoolean(raw, field);
}

function parseAdvisorySimilar(raw: unknown): AdvisorySimilarIncident {
  const body = asRecord(raw, 'advisorySimilarIncident');
  // Fail closed: Core must assert advisory-only; never promote similarity to cause.
  if (body.advisoryOnly !== true || body.causalAuthority !== false) {
    malformed('advisorySimilarIncident must declare advisoryOnly=true and causalAuthority=false');
  }
  return {
    incidentId: reqUuid(body, 'incidentId'),
    state: optString(body, 'state'),
    rcaStatus: optString(body, 'rcaStatus'),
    matchedEntityCount: reqInteger(body, 'matchedEntityCount', 0),
    advisoryOnly: true,
    causalAuthority: false,
  };
}

export function parseServiceImpact(raw: unknown): ServiceImpactRecord {
  const body = asRecord(raw, 'service impact');
  return {
    serviceId: reqUuid(body, 'serviceId'),
    name: reqString(body, 'name'),
    criticality: optString(body, 'criticality'),
    redundancyStatus: reqString(body, 'redundancyStatus'),
    semanticState: reqString(body, 'semanticState'),
    healthyMembers: reqInteger(body, 'healthyMembers', 0),
    unevaluatedMembers: optionalNonNegInt(body, 'unevaluatedMembers'),
    requiredMinHealthy: reqInteger(body, 'requiredMinHealthy', 0),
    restorationVerified: optionalBoolean(body, 'restorationVerified'),
    impactedEntityIds: uuidArray(body, 'impactedEntityIds'),
  };
}

function parseLikelyCause(raw: unknown): RcaLikelyCause | null {
  if (raw == null) return null;
  const body = asRecord(raw, 'likelyCause');
  const similarRaw = body.advisorySimilarIncidents;
  const advisorySimilarIncidents = similarRaw == null
    ? []
    : listOf(body, 'advisorySimilarIncidents', parseAdvisorySimilar);
  return {
    entityId: optUuid(body, 'entityId'),
    causalRole: optString(body, 'causalRole'),
    summary: optString(body, 'summary'),
    advisorySimilarIncidents,
  };
}

function listOf<T>(raw: Record<string, unknown>, field: string, parse: (item: unknown) => T): readonly T[] {
  const value = raw[field];
  if (value == null) return [];
  if (!Array.isArray(value)) malformed(`${field} must be an array`);
  return value.map(parse);
}

export function parseRcaRevision(raw: unknown, tenantId: string, rcaId: string | null): RcaRevisionRecord {
  const body = asRecord(raw, 'rca revision');
  requireSameTenant(body, tenantId);
  const owner = reqUuid(body, 'rcaId');
  if (rcaId !== null) requireSameId(owner, rcaId, 'rca revision');
  return {
    rcaId: owner,
    revisionNo: reqInteger(body, 'revisionNo', 1),
    outcome: reqString(body, 'outcome'),
    likelyCause: parseLikelyCause(body.likelyCause),
    confidence: reqString(body, 'confidence'),
    hypotheses: listOf(body, 'hypotheses', parseHypothesis),
    supportingRefs: nullableStringArray(body, 'supportingRefs'),
    contradictingRefs: nullableStringArray(body, 'contradictingRefs'),
    missingRefs: nullableStringArray(body, 'missingRefs'),
    impactedServices: listOf(body, 'impactedServiceRefs', parseServiceImpact),
    engineVersion: optString(body, 'engineVersion'),
    ruleSetVersion: optString(body, 'ruleSetVersion'),
    evidenceSetHash: optString(body, 'evidenceSetHash'),
    createdAt: optString(body, 'createdAt'),
  };
}

export function parseRcaFeedback(raw: unknown, tenantId: string, rcaId: string, revisionNo: number): RcaFeedbackRecord {
  const body = asRecord(raw, 'rca feedback');
  requireSameTenant(body, tenantId);
  requireSameId(reqUuid(body, 'rcaId'), rcaId, 'rca feedback');
  const echoed = reqInteger(body, 'revisionNo', 1);
  if (echoed !== revisionNo) contextMismatch('feedback revision does not match the submitted revision');
  return {
    feedbackId: reqUuid(body, 'feedbackId'),
    rcaId,
    revisionNo: echoed,
    verdict: reqString(body, 'verdict'),
    reasonCode: optString(body, 'reasonCode'),
    note: optString(body, 'note'),
    actorId: optString(body, 'actorId') ?? 'system',
    createdAt: optString(body, 'createdAt'),
  };
}

export function parseDependencyEdge(raw: unknown, tenantId: string): DependencyEdgeRecord {
  const body = asRecord(raw, 'dependency edge');
  requireSameTenant(body, tenantId);
  return {
    edgeId: reqUuid(body, 'edgeId'),
    srcEntityId: reqUuid(body, 'srcEntityId'),
    dstEntityId: reqUuid(body, 'dstEntityId'),
    relationship: reqString(body, 'relationship'),
    provenance: optString(body, 'provenance'),
    confidence: optString(body, 'confidence'),
    observedAt: optString(body, 'observedAt'),
    freshnessTtlSeconds: reqInteger(body, 'freshnessTtlSeconds', 0),
    active: reqBoolean(body, 'active'),
    version: reqInteger(body, 'version', 1),
  };
}

function etagMatchesVersion(response: Response, version: number): void {
  const etag = response.headers.get('etag');
  if (etag !== null && parseQuotedRevision(etag) !== version) {
    contextMismatch('ETag does not match the record version');
  }
}

// ---------------------------------------------------------------------------------------------
// Reads

export type ClientResult<K extends string, T> = ({ readonly kind: K } & T) | CoreFailure;

export function isFailure<T extends { readonly kind: string }>(result: T | CoreFailure): result is CoreFailure {
  return 'httpStatus' in result && 'issues' in result;
}

export interface IncidentListFilters {
  readonly state?: string | null;
  readonly priority?: string | null;
  readonly owner?: string | null;
  readonly page: number;
  readonly limit: number;
}

function listFilterIssues(filters: IncidentListFilters): string[] {
  const issues: string[] = [];
  if (!Number.isInteger(filters.page) || filters.page < 1) issues.push('page must be an integer >= 1');
  if (!Number.isInteger(filters.limit) || filters.limit < 1 || filters.limit > INCIDENT_LIST_LIMIT_MAX) {
    issues.push(`limit must be an integer from 1 to ${INCIDENT_LIST_LIMIT_MAX}`);
  }
  if (filters.state && !(INCIDENT_STATES as readonly string[]).includes(filters.state)) issues.push('state is not a recognised incident state');
  if (filters.priority && !(INCIDENT_PRIORITIES as readonly string[]).includes(filters.priority)) issues.push('priority must be P1, P2, P3 or P4');
  return issues;
}

export async function listIncidents(
  session: CoreApiSession,
  tenantId: string,
  filters: IncidentListFilters,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly incidents: readonly IncidentRecord[]; readonly mayHaveMore: boolean }>> {
  const issues = listFilterIssues(filters);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, incidentListPath(tenantId, filters), getInit(signal), 200, STALE_CODES, (raw) => {
    if (!Array.isArray(raw)) malformed('incident list must be a JSON array');
    if (raw.length > filters.limit) contextMismatch('incident list exceeds the requested limit');
    return raw.map((item) => parseIncident(item, tenantId));
  });
  return outcome.state === 'ok'
    ? { kind: 'ok', incidents: outcome.value, mayHaveMore: outcome.value.length === filters.limit }
    : outcome.failure;
}

export async function getIncident(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly incident: IncidentRecord }>> {
  if (!isUuid(tenantId) || !isUuid(incidentId)) return invalidInput(['tenantId and incidentId must be canonical UUIDs']);
  const outcome = await readParsed(session, incidentPath(tenantId, incidentId), getInit(signal), 200, STALE_CODES, (raw, response) => {
    const incident = parseIncident(raw, tenantId);
    requireSameId(incident.incidentId, incidentId, 'incident');
    etagMatchesVersion(response, incident.version);
    return incident;
  });
  return outcome.state === 'ok' ? { kind: 'ok', incident: outcome.value } : outcome.failure;
}

export async function listIncidentEvents(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly events: readonly IncidentEventRecord[] }>> {
  if (!isUuid(tenantId) || !isUuid(incidentId)) return invalidInput(['tenantId and incidentId must be canonical UUIDs']);
  const outcome = await readParsed(session, `${incidentPath(tenantId, incidentId)}/events`, getInit(signal), 200, STALE_CODES, (raw) => {
    if (!Array.isArray(raw)) malformed('incident events must be a JSON array');
    return raw.map((item) => parseIncidentEvent(item, tenantId, incidentId)).sort((a, b) => a.seq - b.seq);
  });
  return outcome.state === 'ok' ? { kind: 'ok', events: outcome.value } : outcome.failure;
}

/**
 * GET /incidents/{id}/rca. Core answers 404 RCA_NOT_FOUND when no analysis exists yet; that is a
 * distinct "not evaluated" result, not the concealed route 404 (RESOURCE_NOT_FOUND).
 */
export async function getIncidentRca(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  signal?: AbortSignal,
): Promise<
  | { readonly kind: 'ok'; readonly investigation: RcaInvestigationRecord; readonly revisions: readonly RcaRevisionRecord[] }
  | { readonly kind: 'not-evaluated' }
  | CoreFailure
> {
  if (!isUuid(tenantId) || !isUuid(incidentId)) return invalidInput(['tenantId and incidentId must be canonical UUIDs']);
  const outcome = await readParsed(session, `${incidentPath(tenantId, incidentId)}/rca`, getInit(signal), 200, STALE_CODES, (raw) => {
    const body = asRecord(raw, 'incident rca');
    const investigation = parseRcaInvestigation(body.investigation, tenantId, incidentId);
    if (!Array.isArray(body.revisions)) malformed('revisions must be an array');
    const revisions = body.revisions
      .map((item) => parseRcaRevision(item, tenantId, investigation.rcaId))
      .sort((a, b) => b.revisionNo - a.revisionNo);
    return { investigation, revisions };
  });
  if (outcome.state === 'ok') return { kind: 'ok', ...outcome.value };
  if (outcome.failure.kind === 'not-found' && outcome.failure.code === 'RCA_NOT_FOUND') return { kind: 'not-evaluated' };
  return outcome.failure;
}

export async function listRcaRevisions(
  session: CoreApiSession,
  tenantId: string,
  rcaId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly revisions: readonly RcaRevisionRecord[] }>> {
  if (!isUuid(tenantId) || !isUuid(rcaId)) return invalidInput(['tenantId and rcaId must be canonical UUIDs']);
  const outcome = await readParsed(session, `${rcaPath(tenantId, rcaId)}/revisions`, getInit(signal), 200, STALE_CODES, (raw) => {
    if (!Array.isArray(raw)) malformed('rca revisions must be a JSON array');
    return raw.map((item) => parseRcaRevision(item, tenantId, rcaId)).sort((a, b) => b.revisionNo - a.revisionNo);
  });
  return outcome.state === 'ok' ? { kind: 'ok', revisions: outcome.value } : outcome.failure;
}

export async function getRcaRevision(
  session: CoreApiSession,
  tenantId: string,
  rcaId: string,
  revisionNo: number,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly revision: RcaRevisionRecord }>> {
  if (!isUuid(tenantId) || !isUuid(rcaId) || !isPositiveSafeInteger(revisionNo)) {
    return invalidInput(['tenantId and rcaId must be canonical UUIDs and revisionNo a positive integer']);
  }
  const outcome = await readParsed(session, `${rcaPath(tenantId, rcaId)}/revisions/${revisionNo}`, getInit(signal), 200, STALE_CODES,
    (raw, response) => {
      const revision = parseRcaRevision(raw, tenantId, rcaId);
      if (revision.revisionNo !== revisionNo) contextMismatch('revision number does not match the request');
      etagMatchesVersion(response, revision.revisionNo);
      return revision;
    });
  return outcome.state === 'ok' ? { kind: 'ok', revision: outcome.value } : outcome.failure;
}

export async function getTopologyGraph(
  session: CoreApiSession,
  tenantId: string,
  options: { readonly entityId?: string | null; readonly asOf?: string | null } = {},
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly graph: TopologyGraphRecord }>> {
  const issues: string[] = [];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (options.entityId && !isUuid(options.entityId)) issues.push('entityId must be a canonical UUID');
  if (options.asOf && Number.isNaN(Date.parse(options.asOf))) issues.push('asOf must be an ISO-8601 instant');
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, topologyGraphPath(tenantId, options), getInit(signal), 200, STALE_CODES, (raw) => {
    const body = asRecord(raw, 'topology graph');
    if (!Array.isArray(body.edges)) malformed('edges must be an array');
    return { edges: body.edges.map((item) => parseDependencyEdge(item, tenantId)), asOf: reqString(body, 'asOf') };
  });
  return outcome.state === 'ok' ? { kind: 'ok', graph: outcome.value } : outcome.failure;
}

/**
 * GET /services/{id}/impact returns every service whose members overlap this service's members,
 * and an empty list when the service has no members or does not exist.
 */
export async function getServiceImpact(
  session: CoreApiSession,
  tenantId: string,
  serviceId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly impacts: readonly ServiceImpactRecord[] }>> {
  if (!isUuid(tenantId) || !isUuid(serviceId)) return invalidInput(['tenantId and serviceId must be canonical UUIDs']);
  const outcome = await readParsed(session, `${tenantRoot(tenantId)}/services/${encodeURIComponent(serviceId)}/impact`, getInit(signal), 200,
    STALE_CODES, (raw) => {
      if (!Array.isArray(raw)) malformed('service impact must be a JSON array');
      return raw.map(parseServiceImpact);
    });
  return outcome.state === 'ok' ? { kind: 'ok', impacts: outcome.value } : outcome.failure;
}

/** Display name of an entity through the allowlisted entity read; null when it cannot be read. */
export async function readEntityName(
  session: CoreApiSession,
  tenantId: string,
  entityId: string,
  signal?: AbortSignal,
): Promise<string | null> {
  if (!isUuid(tenantId) || !isUuid(entityId)) return null;
  const outcome = await readParsed(session, `${tenantRoot(tenantId)}/entities/${encodeURIComponent(entityId)}`, getInit(signal), 200,
    STALE_CODES, (raw) => {
      const body = asRecord(raw, 'entity');
      requireSameTenant(body, tenantId);
      requireSameId(reqUuid(body, 'entityId'), entityId, 'entity');
      return optString(body, 'displayName');
    });
  return outcome.state === 'ok' ? outcome.value : null;
}

export interface AlertChoice {
  readonly alertId: string;
  readonly alertKey: string;
  readonly lifecycleState: string;
  readonly incidentId: string | null;
}

/** Alerts a user can pick when linking or creating, from the existing alert list read. */
export async function listAlertChoices(
  session: CoreApiSession,
  tenantId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly alerts: readonly AlertChoice[] }>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const outcome = await readParsed(session, alertListPath(tenantId, { limit: 50 }), getInit(signal), 200, STALE_CODES, (raw) => {
    const body = asRecord(raw, 'alert list');
    if (!Array.isArray(body.items)) malformed('alert list is missing items');
    return body.items.map((item): AlertChoice => {
      const alert = asRecord(item, 'alert');
      return {
        alertId: reqUuid(alert, 'alertId'),
        alertKey: reqString(alert, 'alertKey'),
        lifecycleState: reqString(alert, 'lifecycleState'),
        incidentId: optUuid(alert, 'incidentId'),
      };
    });
  });
  return outcome.state === 'ok' ? { kind: 'ok', alerts: outcome.value } : outcome.failure;
}

// ---------------------------------------------------------------------------------------------
// Writes

export type IncidentActionInput =
  | { readonly action: 'acknowledge'; readonly reason?: string | null }
  | { readonly action: 'assign'; readonly assigneeRef: string; readonly reason?: string | null }
  | { readonly action: 'priority'; readonly priority: string; readonly reason?: string | null }
  | { readonly action: 'note'; readonly note: string }
  | { readonly action: 'link-alert'; readonly alertId: string; readonly reason?: string | null }
  | { readonly action: 'unlink-alert'; readonly alertId: string; readonly reason?: string | null }
  | { readonly action: 'resolve'; readonly reason: string; readonly manualOverride: boolean; readonly evidenceRefs: readonly string[] }
  | { readonly action: 'close'; readonly reason: string }
  | { readonly action: 'reopen'; readonly reason: string }
  | { readonly action: 'merge'; readonly sourceIncidentIds: readonly string[]; readonly reason: string };

const blank = (value: string | null | undefined): boolean => value == null || value.trim().length === 0;
const tooLong = (value: string | null | undefined, max: number): boolean => value != null && value.trim().length > max;

/** Client checks mirror IncidentCorrelationService validation; Core remains authoritative. */
export function incidentActionIssues(input: IncidentActionInput): string[] {
  const issues: string[] = [];
  const reason = 'reason' in input ? input.reason : null;
  if (tooLong(reason, INCIDENT_REASON_MAX)) issues.push(`reason must be at most ${INCIDENT_REASON_MAX} characters`);
  switch (input.action) {
    case 'assign':
      if (blank(input.assigneeRef)) issues.push('assigneeRef is required');
      if (tooLong(input.assigneeRef, INCIDENT_ASSIGNEE_MAX)) issues.push(`assigneeRef must be at most ${INCIDENT_ASSIGNEE_MAX} characters`);
      break;
    case 'priority':
      if (!(INCIDENT_PRIORITIES as readonly string[]).includes(input.priority)) issues.push('priority must be P1, P2, P3 or P4');
      break;
    case 'note':
      if (blank(input.note)) issues.push('note is required');
      if (tooLong(input.note, INCIDENT_NOTE_MAX)) issues.push(`note must be at most ${INCIDENT_NOTE_MAX} characters`);
      break;
    case 'link-alert':
    case 'unlink-alert':
      if (!isUuid(input.alertId)) issues.push('alertId must be a canonical UUID');
      break;
    case 'resolve':
    case 'close':
    case 'reopen':
      if (blank(input.reason)) issues.push('reason is required');
      break;
    case 'merge':
      if (blank(input.reason)) issues.push('reason is required');
      if (input.sourceIncidentIds.length === 0) issues.push('sourceIncidentIds is required');
      if (input.sourceIncidentIds.some((id) => !isUuid(id))) issues.push('sourceIncidentIds must be canonical UUIDs');
      break;
    default:
      break;
  }
  return issues;
}

const trimmedOrNull = (value: string | null | undefined): string | null => (blank(value) ? null : (value as string).trim());

/** Request body with exactly the Java record components (Core rejects unknown properties). */
export function incidentActionBody(input: IncidentActionInput, expectedVersion: number): Record<string, unknown> {
  switch (input.action) {
    case 'acknowledge':
      return { expectedVersion, reason: trimmedOrNull(input.reason) };
    case 'assign':
      return { expectedVersion, assigneeRef: input.assigneeRef.trim(), reason: trimmedOrNull(input.reason) };
    case 'priority':
      return { expectedVersion, priority: input.priority, reason: trimmedOrNull(input.reason) };
    case 'note':
      return { expectedVersion, note: input.note.trim() };
    case 'link-alert':
    case 'unlink-alert':
      return { expectedVersion, alertId: input.alertId, reason: trimmedOrNull(input.reason) };
    case 'resolve':
      return { expectedVersion, reason: input.reason.trim(), manualOverride: input.manualOverride, evidenceRefs: [...input.evidenceRefs] };
    case 'close':
    case 'reopen':
      return { expectedVersion, reason: input.reason.trim() };
    case 'merge':
      return { expectedVersion, sourceIncidentIds: [...input.sourceIncidentIds], reason: input.reason.trim() };
    default:
      return { expectedVersion };
  }
}

export async function applyIncidentAction(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  expectedVersion: number,
  input: IncidentActionInput,
  signal?: AbortSignal,
): Promise<ClientResult<'applied', { readonly incident: IncidentRecord }>> {
  const issues = incidentActionIssues(input);
  if (!isUuid(tenantId) || !isUuid(incidentId)) issues.push('tenantId and incidentId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const init = jsonMutationInit('POST', JSON.stringify(incidentActionBody(input, expectedVersion)),
    { 'If-Match': quoteRevision(expectedVersion) }, signal);
  const outcome = await readParsed(session, incidentActionPath(tenantId, incidentId, input.action), init, 200, STALE_CODES,
    (raw, response) => {
      const incident = parseIncident(raw, tenantId);
      requireSameId(incident.incidentId, incidentId, 'incident');
      etagMatchesVersion(response, incident.version);
      return incident;
    });
  return outcome.state === 'ok' ? { kind: 'applied', incident: outcome.value } : outcome.failure;
}

export interface SplitInput {
  readonly alertIds: readonly string[];
  readonly newTitle: string | null;
  readonly reason: string;
}

export function splitIssues(input: SplitInput): string[] {
  const issues: string[] = [];
  if (input.alertIds.length === 0) issues.push('alertIds is required');
  if (input.alertIds.some((id) => !isUuid(id))) issues.push('alertIds must be canonical UUIDs');
  if (blank(input.reason)) issues.push('reason is required');
  if (tooLong(input.newTitle, INCIDENT_TITLE_MAX)) issues.push(`newTitle must be at most ${INCIDENT_TITLE_MAX} characters`);
  return issues;
}

/** POST :split answers [survivor, created]; the survivor element is the pre-split read. */
export async function splitIncident(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  expectedVersion: number,
  input: SplitInput,
  signal?: AbortSignal,
): Promise<ClientResult<'split', { readonly created: IncidentRecord }>> {
  const issues = splitIssues(input);
  if (!isUuid(tenantId) || !isUuid(incidentId)) issues.push('tenantId and incidentId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const body = { expectedVersion, alertIds: [...input.alertIds], newTitle: trimmedOrNull(input.newTitle), reason: input.reason.trim() };
  const init = jsonMutationInit('POST', JSON.stringify(body), { 'If-Match': quoteRevision(expectedVersion) }, signal);
  const outcome = await readParsed(session, incidentActionPath(tenantId, incidentId, 'split'), init, 200, STALE_CODES, (raw) => {
    if (!Array.isArray(raw) || raw.length !== 2) malformed('split must answer the survivor and the created incident');
    const [survivor, created] = raw.map((item) => parseIncident(item, tenantId));
    requireSameId(survivor.incidentId, incidentId, 'split survivor');
    return created;
  });
  return outcome.state === 'ok' ? { kind: 'split', created: outcome.value } : outcome.failure;
}

export interface CreateIncidentInput {
  readonly title: string;
  readonly priority: string;
  readonly linkedAlertIds: readonly string[];
  readonly reason: string;
}

export function createIncidentIssues(input: CreateIncidentInput): string[] {
  const issues: string[] = [];
  if (blank(input.title)) issues.push('title is required');
  if (tooLong(input.title, INCIDENT_TITLE_MAX)) issues.push(`title must be at most ${INCIDENT_TITLE_MAX} characters`);
  if (!(INCIDENT_PRIORITIES as readonly string[]).includes(input.priority)) issues.push('priority must be P1, P2, P3 or P4');
  if (input.linkedAlertIds.some((id) => !isUuid(id))) issues.push('linkedAlertIds must be canonical UUIDs');
  if (blank(input.reason)) issues.push('reason is required');
  if (tooLong(input.reason, INCIDENT_REASON_MAX)) issues.push(`reason must be at most ${INCIDENT_REASON_MAX} characters`);
  return issues;
}

export async function createIncident(
  session: CoreApiSession,
  tenantId: string,
  input: CreateIncidentInput,
  signal?: AbortSignal,
): Promise<ClientResult<'created', { readonly incident: IncidentRecord }>> {
  const issues = createIncidentIssues(input);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const body = {
    title: input.title.trim(),
    priority: input.priority,
    linkedAlertIds: input.linkedAlertIds.length > 0 ? [...input.linkedAlertIds] : null,
    reason: input.reason.trim(),
  };
  const outcome = await readParsed(session, incidentsPath(tenantId), jsonMutationInit('POST', JSON.stringify(body), {}, signal), 201,
    STALE_CODES, (raw, response) => {
      const incident = parseIncident(raw, tenantId);
      etagMatchesVersion(response, incident.version);
      return incident;
    });
  return outcome.state === 'ok' ? { kind: 'created', incident: outcome.value } : outcome.failure;
}

export async function correlateIncidents(
  session: CoreApiSession,
  tenantId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'correlated', { readonly incidents: readonly IncidentRecord[] }>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const outcome = await readParsed(session, `${incidentsPath(tenantId)}:correlate`, jsonMutationInit('POST', undefined, {}, signal), 200,
    STALE_CODES, (raw) => {
      if (!Array.isArray(raw)) malformed('correlation result must be a JSON array');
      return raw.map((item) => parseIncident(item, tenantId));
    });
  return outcome.state === 'ok' ? { kind: 'correlated', incidents: outcome.value } : outcome.failure;
}

/** POST /incidents/{id}/rca:evaluate (200). Identical evidence returns the existing revision. */
export async function evaluateIncidentRca(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'evaluated', { readonly revision: RcaRevisionRecord }>> {
  if (!isUuid(tenantId) || !isUuid(incidentId)) return invalidInput(['tenantId and incidentId must be canonical UUIDs']);
  const outcome = await readParsed(session, `${incidentPath(tenantId, incidentId)}/rca:evaluate`, jsonMutationInit('POST', undefined, {}, signal),
    200, STALE_CODES, (raw) => parseRcaRevision(raw, tenantId, null));
  return outcome.state === 'ok' ? { kind: 'evaluated', revision: outcome.value } : outcome.failure;
}

/** POST /rca/{rcaId}:rerun answers 202 Accepted with the resulting revision. */
export async function rerunRca(
  session: CoreApiSession,
  tenantId: string,
  rcaId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'rerun', { readonly revision: RcaRevisionRecord }>> {
  if (!isUuid(tenantId) || !isUuid(rcaId)) return invalidInput(['tenantId and rcaId must be canonical UUIDs']);
  const outcome = await readParsed(session, `${rcaPath(tenantId, rcaId)}:rerun`, jsonMutationInit('POST', undefined, {}, signal), 202,
    STALE_CODES, (raw, response) => {
      const revision = parseRcaRevision(raw, tenantId, rcaId);
      etagMatchesVersion(response, revision.revisionNo);
      return revision;
    });
  return outcome.state === 'ok' ? { kind: 'rerun', revision: outcome.value } : outcome.failure;
}

export interface RcaFeedbackInput {
  readonly verdict: string;
  readonly reasonCode: string | null;
  readonly note: string | null;
}

export function rcaFeedbackIssues(input: RcaFeedbackInput): string[] {
  const issues: string[] = [];
  if (!(RCA_FEEDBACK_VERDICTS as readonly string[]).includes(input.verdict)) issues.push('verdict must be ACCEPT, REJECT or PARTIAL');
  if (input.reasonCode != null && !/^[A-Z][A-Z0-9_]{0,63}$/.test(input.reasonCode)) issues.push('reasonCode must be an upper-case code');
  if (tooLong(input.note, INCIDENT_NOTE_MAX)) issues.push(`note must be at most ${INCIDENT_NOTE_MAX} characters`);
  return issues;
}

export async function submitRcaFeedback(
  session: CoreApiSession,
  tenantId: string,
  rcaId: string,
  revisionNo: number,
  input: RcaFeedbackInput,
  signal?: AbortSignal,
): Promise<ClientResult<'recorded', { readonly feedback: RcaFeedbackRecord }>> {
  const issues = rcaFeedbackIssues(input);
  if (!isUuid(tenantId) || !isUuid(rcaId)) issues.push('tenantId and rcaId must be canonical UUIDs');
  if (!isPositiveSafeInteger(revisionNo)) issues.push('revisionNo must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const body = { verdict: input.verdict, reasonCode: input.reasonCode, note: trimmedOrNull(input.note) };
  const outcome = await readParsed(session, `${rcaPath(tenantId, rcaId)}/revisions/${revisionNo}:feedback`,
    jsonMutationInit('POST', JSON.stringify(body), {}, signal), 200, STALE_CODES,
    (raw) => parseRcaFeedback(raw, tenantId, rcaId, revisionNo));
  return outcome.state === 'ok' ? { kind: 'recorded', feedback: outcome.value } : outcome.failure;
}

// ---------------------------------------------------------------------------------------------
// Incident Flight Recorder (OI composition OperationalApiPaths — e.g. f017a9c3)
// GET/POST pin; product heads without allowlist → concealed 404 → unavailable.

export interface FlightRecorderTimelineEntry {
  readonly occurredAt: string | null;
  readonly stream: string;
  readonly sourceRef: string;
  readonly summary: string;
  readonly provenance: string;
  readonly quality: string;
}

/** Bounded evidence-window summary — does not deep-parse nested alert/RCA payloads. */
export interface FlightRecorderBundleSummary {
  readonly evidenceWindowId: string;
  readonly tenantId: string;
  readonly incidentId: string;
  readonly triggerType: string;
  readonly requestedBy: string;
  readonly windowStart: string | null;
  readonly windowEnd: string | null;
  readonly state: string;
  readonly completenessScore: number;
  readonly missingSources: readonly string[];
  readonly timeline: readonly FlightRecorderTimelineEntry[];
  readonly capturedAt: string | null;
}

export interface FlightRecorderRead {
  readonly bundle: FlightRecorderBundleSummary;
  readonly pinnedManifests: readonly IncidentEventRecord[];
}

export interface FlightRecorderPinnedManifest {
  readonly evidenceWindowId: string;
  readonly eventId: string;
  readonly manifestHash: string;
  readonly state: string;
  readonly completenessScore: number;
  readonly missingSources: readonly string[];
  readonly bundle: FlightRecorderBundleSummary;
}

function parseTimelineEntry(raw: unknown, index: number): FlightRecorderTimelineEntry {
  const r = asRecord(raw, `timeline[${index}]`);
  return {
    occurredAt: optString(r, 'occurredAt'),
    stream: reqString(r, 'stream'),
    sourceRef: reqString(r, 'sourceRef'),
    summary: reqString(r, 'summary'),
    provenance: reqString(r, 'provenance'),
    quality: reqString(r, 'quality'),
  };
}

export function parseFlightRecorderBundleSummary(
  raw: unknown,
  expectedTenantId: string,
  expectedIncidentId: string,
): FlightRecorderBundleSummary {
  const r = asRecord(raw, 'flight-recorder bundle');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const incidentId = reqUuid(r, 'incidentId');
  requireSameId(incidentId, expectedIncidentId, 'flight-recorder incident');
  const timelineRaw = r.timeline;
  if (!Array.isArray(timelineRaw)) malformed('timeline must be an array');
  return {
    evidenceWindowId: reqUuid(r, 'evidenceWindowId'),
    tenantId,
    incidentId,
    triggerType: reqString(r, 'triggerType'),
    requestedBy: reqString(r, 'requestedBy'),
    windowStart: optString(r, 'windowStart'),
    windowEnd: optString(r, 'windowEnd'),
    state: reqString(r, 'state'),
    completenessScore: reqInteger(r, 'completenessScore', 0),
    missingSources: stringArray(r, 'missingSources'),
    timeline: timelineRaw.map((item, index) => parseTimelineEntry(item, index)),
    capturedAt: optString(r, 'capturedAt'),
  };
}

export function parseFlightRecorderRead(
  raw: unknown,
  expectedTenantId: string,
  expectedIncidentId: string,
): FlightRecorderRead {
  const r = asRecord(raw, 'flight-recorder read');
  const pinnedRaw = r.pinnedManifests;
  if (!Array.isArray(pinnedRaw)) malformed('pinnedManifests must be an array');
  return {
    bundle: parseFlightRecorderBundleSummary(r.bundle, expectedTenantId, expectedIncidentId),
    pinnedManifests: pinnedRaw.map((item) => parseIncidentEvent(item, expectedTenantId, expectedIncidentId)),
  };
}

export function parseFlightRecorderPinnedManifest(
  raw: unknown,
  expectedTenantId: string,
  expectedIncidentId: string,
): FlightRecorderPinnedManifest {
  const r = asRecord(raw, 'flight-recorder pin');
  return {
    evidenceWindowId: reqUuid(r, 'evidenceWindowId'),
    eventId: reqUuid(r, 'eventId'),
    manifestHash: reqString(r, 'manifestHash'),
    state: reqString(r, 'state'),
    completenessScore: reqInteger(r, 'completenessScore', 0),
    missingSources: stringArray(r, 'missingSources'),
    bundle: parseFlightRecorderBundleSummary(r.bundle, expectedTenantId, expectedIncidentId),
  };
}

export async function getIncidentFlightRecorder(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  windowId?: string | null,
  signal?: AbortSignal,
): Promise<ClientResult<'ok', { readonly read: FlightRecorderRead }>> {
  if (!isUuid(tenantId) || !isUuid(incidentId)) return invalidInput(['tenantId and incidentId must be canonical UUIDs']);
  if (windowId != null && windowId !== '' && !isUuid(windowId)) return invalidInput(['windowId must be a canonical UUID']);
  const query = windowId ? `?windowId=${encodeURIComponent(windowId)}` : '';
  const outcome = await readParsed(
    session,
    `${incidentPath(tenantId, incidentId)}/flight-recorder${query}`,
    getInit(signal),
    200,
    STALE_CODES,
    (raw) => parseFlightRecorderRead(raw, tenantId, incidentId),
  );
  return outcome.state === 'ok' ? { kind: 'ok', read: outcome.value } : outcome.failure;
}

/** POST …/flight-recorder:pin → 201 PinnedManifest (incidents.manage). */
export async function pinIncidentFlightRecorder(
  session: CoreApiSession,
  tenantId: string,
  incidentId: string,
  signal?: AbortSignal,
): Promise<ClientResult<'pinned', { readonly manifest: FlightRecorderPinnedManifest }>> {
  if (!isUuid(tenantId) || !isUuid(incidentId)) return invalidInput(['tenantId and incidentId must be canonical UUIDs']);
  const outcome = await readParsed(
    session,
    `${incidentPath(tenantId, incidentId)}/flight-recorder:pin`,
    jsonMutationInit('POST', undefined, {}, signal),
    201,
    STALE_CODES,
    (raw) => parseFlightRecorderPinnedManifest(raw, tenantId, incidentId),
  );
  return outcome.state === 'ok' ? { kind: 'pinned', manifest: outcome.value } : outcome.failure;
}
