/**
 * Alert policy authoring, immutable versions, validation, governed lifecycle and single-policy
 * evaluation (Platform_17 OP-POLICY-*, AlertPolicyController + AlertPolicyDtos).
 * Request/response field names, enums, status codes and the quoted numeric ETag / If-Match follow
 * the Java controller; the definition body uses the snake_case AlertPolicyDefinitionV1 contract.
 * Core remains the authority for validation, lifecycle gates and permission.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  type Page,
  asRecord,
  contextMismatch,
  getInit,
  invalidInput,
  isPositiveSafeInteger,
  isRecord,
  jsonMutationInit,
  malformed,
  optString,
  pageIssues,
  parsePage,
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
  requireUuid,
  tenantRoot,
} from './core-api-http.js';

export const POLICY_LIFECYCLE_STATES = ['DRAFT', 'BACKTEST', 'SHADOW', 'ACTIVE', 'RETIRED'] as const;
export type PolicyLifecycleState = (typeof POLICY_LIFECYCLE_STATES)[number];

/** AlertPolicyValidator enumerations. */
export const SCOPE_KINDS = ['TENANT', 'REGION', 'SITE', 'GROUP', 'SERVICE', 'ENTITY'] as const;
export const SEVERITIES = ['INFO', 'WARNING', 'MINOR', 'MAJOR', 'CRITICAL'] as const;
export const ON_FALSE_ACTIONS = ['NO_FIRE', 'CLEAR'] as const;
export const ON_UNKNOWN_ACTIONS = ['NO_FIRE', 'PRESERVE_ACTIVE'] as const;
export const CADENCE_MODES = ['FIXED_INTERVAL', 'ON_EVIDENCE'] as const;
export const COMPARISON_OPERATORS = ['GT', 'GE', 'LT', 'LE', 'EQ', 'NE', 'INSIDE', 'OUTSIDE'] as const;
export const RANGE_OPERATORS = ['INSIDE', 'OUTSIDE'] as const;
export const THRESHOLD_KINDS = [
  'STATIC', 'DURATION', 'CONSECUTIVE', 'RATE', 'BASELINE', 'MISSING', 'COMPOSITE', 'GROUP', 'DEPENDENCY', 'BUSINESS_TIME',
] as const;
export const POLICY_NAME_MAX = 160;
export const POLICY_SCHEMA_VERSION = '1.0';
/** Java Integer fields. */
export const JAVA_INT_MAX = 2_147_483_647;

/** JSON property names of ThresholdExprV1, ComparisonV1 and SubjectSelectorV1. */
export const THRESHOLD_EXPR_FIELDS: ReadonlySet<string> = new Set([
  'expr_id', 'kind', 'input_ref', 'fire', 'clear', 'comparison', 'child', 'children', 'operator',
  'duration_seconds', 'unknown_behavior', 'unknown_grace_seconds', 'required_true_count', 'minimum_interval_seconds',
  'expected_cadence_seconds', 'freshness_deadline_seconds', 'member_selector', 'aggregation', 'min_qualified_members',
  'count_threshold', 'percent_threshold', 'evaluation_window_seconds', 'alignment_tolerance_seconds', 'baseline_id',
  'baseline_version_no', 'reference_window_seconds', 'minimum_qualified_samples', 'deviation_mode', 'deviation_comparison',
  'deviation_threshold', 'deviation_threshold_high', 'deviation_unit', 'max_baseline_age_seconds', 'stale_behavior',
  'fallback_policy_id', 'fallback_policy_version_no', 'dependency_relationship_id', 'dependency_min_confidence',
  'dependency_max_age_seconds', 'dependency_semantic_states', 'dependency_maintenance_active', 'dependency_combine',
  'dependency_action', 'calendar_id', 'calendar_version_no', 'blackout_calendar_id', 'blackout_calendar_version_no',
  'applicability', 'gap_behavior', 'fold_behavior', 'timezone',
]);
export const COMPARISON_FIELDS: ReadonlySet<string> = new Set([
  'operator', 'threshold', 'threshold_high', 'lower_inclusive', 'upper_inclusive', 'unit',
]);
export const SUBJECT_SELECTOR_FIELDS: ReadonlySet<string> = new Set([
  'scope_kind', 'scope_id', 'metric_ref', 'monitor_ref', 'include_descendants',
]);

const STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

export interface SubjectSelector {
  readonly scope_kind: string;
  readonly scope_id: string | null;
  readonly metric_ref: string | null;
  readonly monitor_ref: string | null;
  readonly include_descendants: boolean;
}

export interface SeverityMapping {
  readonly on_true: string;
  readonly on_false: string;
  readonly on_unknown: string;
}

export interface EvaluationCadence {
  readonly mode: string;
  readonly interval_seconds: number | null;
  readonly max_staleness_seconds: number | null;
  /** POC WP-F1: optional recovery stability count. Preserved on round-trip; absent stays absent. */
  readonly recovery_stability_count?: number;
}

/** A ThresholdExprV1 node, kept as its JSON object: the tree is recursive and Core validates it. */
export type ThresholdExpr = Readonly<Record<string, unknown>>;

export interface AlertPolicyDefinition {
  readonly schema_version: string;
  readonly subject_selector: SubjectSelector;
  readonly evidence_class: string;
  readonly root_condition: ThresholdExpr;
  readonly recovery_condition: ThresholdExpr | null;
  readonly severity_mapping: SeverityMapping;
  readonly evaluation_cadence: EvaluationCadence;
  readonly evidence_contract_ref: string;
  readonly metadata: Readonly<Record<string, unknown>> | null;
}

export interface AlertPolicySummary {
  readonly policyId: string;
  readonly tenantId: string;
  readonly name: string;
  readonly evidenceClass: string | null;
  readonly scope: Readonly<Record<string, unknown>>;
  readonly lifecycleState: PolicyLifecycleState;
  readonly currentVersionNo: number | null;
  readonly version: number;
  readonly createdAt: string;
  readonly updatedAt: string;
}

export interface AlertPolicyVersion {
  readonly policyId: string;
  readonly versionNo: number;
  readonly definition: AlertPolicyDefinition | null;
  readonly evidenceContractRef: string | null;
  readonly stateAtCreation: PolicyLifecycleState;
  readonly backtestRef: string | null;
  readonly shadowRef: string | null;
  readonly activatedAt: string | null;
  readonly activatedBy: string | null;
  readonly createdAt: string;
}

export interface ValidationResult {
  readonly ok: boolean;
  readonly policyId: string;
  readonly versionNo: number;
}

export interface PolicyEvaluationResult {
  readonly policyId: string;
  readonly versionNo: number;
  readonly evaluatedEntities: number;
  readonly alertsCreated: number;
  readonly alertsUpdated: number;
  readonly alertsResolved: number;
  readonly alertIds: readonly string[];
}

export interface PolicyListQuery {
  readonly page: number;
  readonly limit: number;
  readonly lifecycle?: PolicyLifecycleState | null;
}

export interface AdvanceInput {
  readonly versionNo: number;
  readonly toState: PolicyLifecycleState;
  readonly evidenceRef: string | null;
  readonly expectedVersion: number;
}

export type PolicyListResult = { readonly kind: 'ok'; readonly page: Page<AlertPolicySummary> } | CoreFailure;
export type PolicyGetResult = { readonly kind: 'ok'; readonly policy: AlertPolicySummary; readonly etagVersion: number | null } | CoreFailure;
export type PolicyMutationResult<K extends 'created' | 'advanced'> =
  | { readonly kind: K; readonly policy: AlertPolicySummary; readonly etagVersion: number | null }
  | CoreFailure;
export type VersionListResult = { readonly kind: 'ok'; readonly versions: readonly AlertPolicyVersion[] } | CoreFailure;
export type VersionGetResult = { readonly kind: 'ok'; readonly version: AlertPolicyVersion } | CoreFailure;
export type VersionCreateResult = { readonly kind: 'version-created'; readonly version: AlertPolicyVersion } | CoreFailure;
export type ValidateResult = { readonly kind: 'validated'; readonly result: ValidationResult } | CoreFailure;
export type EvaluateResult = { readonly kind: 'evaluated'; readonly result: PolicyEvaluationResult } | CoreFailure;

// Paths ------------------------------------------------------------------------------------------

export function alertPoliciesPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/alert-policies`;
}

export function alertPolicyListPath(tenantId: string, query: PolicyListQuery): string {
  const issues = pageIssues(query.page, query.limit);
  if (query.lifecycle != null && !(POLICY_LIFECYCLE_STATES as readonly string[]).includes(query.lifecycle)) {
    issues.push('lifecycle is not a recognised state');
  }
  if (issues.length > 0) {
    throw new Error(issues.join('; '));
  }
  const params = new URLSearchParams();
  if (query.lifecycle) params.set('lifecycle', query.lifecycle);
  params.set('limit', String(query.limit));
  params.set('page', String(query.page));
  return `${alertPoliciesPath(tenantId)}?${params.toString()}`;
}

export function alertPolicyPath(tenantId: string, policyId: string): string {
  requireUuid('policyId', policyId);
  return `${alertPoliciesPath(tenantId)}/${encodeURIComponent(policyId)}`;
}

export function alertPolicyVersionsPath(tenantId: string, policyId: string): string {
  return `${alertPolicyPath(tenantId, policyId)}/versions`;
}

export function alertPolicyVersionPath(tenantId: string, policyId: string, versionNo: number): string {
  if (!isPositiveSafeInteger(versionNo) || versionNo > JAVA_INT_MAX) {
    throw new Error('versionNo must be a positive integer');
  }
  return `${alertPolicyVersionsPath(tenantId, policyId)}/${versionNo}`;
}

export const alertPolicyValidatePath = (tenantId: string, policyId: string, versionNo: number): string =>
  `${alertPolicyVersionPath(tenantId, policyId, versionNo)}:validate`;
export const alertPolicyAdvancePath = (tenantId: string, policyId: string): string => `${alertPolicyPath(tenantId, policyId)}:advance`;
export const alertPolicyEvaluatePath = (tenantId: string, policyId: string): string => `${alertPolicyPath(tenantId, policyId)}:evaluate`;

// Parsing ----------------------------------------------------------------------------------------

function optObject(raw: Record<string, unknown>, field: string): Readonly<Record<string, unknown>> | null {
  const value = raw[field];
  if (value == null) return null;
  if (!isRecord(value)) malformed(`${field} must be an object or null`);
  return value;
}

function optInteger(raw: Record<string, unknown>, field: string): number | null {
  const value = raw[field];
  if (value == null) return null;
  if (typeof value !== 'number' || !Number.isSafeInteger(value)) malformed(`${field} must be an integer or null`);
  return value;
}

function parseSelector(raw: unknown, label: string): SubjectSelector {
  const r = asRecord(raw, label);
  const includeDescendants = r.include_descendants;
  if (includeDescendants != null && typeof includeDescendants !== 'boolean') malformed(`${label}.include_descendants must be boolean`);
  return {
    scope_kind: reqString(r, 'scope_kind'),
    scope_id: optString(r, 'scope_id'),
    metric_ref: optString(r, 'metric_ref'),
    monitor_ref: optString(r, 'monitor_ref'),
    include_descendants: includeDescendants === true,
  };
}

function parseExpr(raw: unknown, label: string): ThresholdExpr {
  const r = asRecord(raw, label);
  reqString(r, 'kind');
  return r;
}

export function parsePolicyDefinition(raw: unknown): AlertPolicyDefinition {
  const r = asRecord(raw, 'definition');
  const sev = asRecord(r.severity_mapping, 'severity_mapping');
  const cadence = asRecord(r.evaluation_cadence, 'evaluation_cadence');
  const recovery = optObject(r, 'recovery_condition');
  return {
    schema_version: reqString(r, 'schema_version'),
    subject_selector: parseSelector(r.subject_selector, 'subject_selector'),
    evidence_class: reqString(r, 'evidence_class'),
    root_condition: parseExpr(r.root_condition, 'root_condition'),
    recovery_condition: recovery ? parseExpr(recovery, 'recovery_condition') : null,
    severity_mapping: { on_true: reqString(sev, 'on_true'), on_false: reqString(sev, 'on_false'), on_unknown: reqString(sev, 'on_unknown') },
    evaluation_cadence: {
      mode: reqString(cadence, 'mode'),
      interval_seconds: optInteger(cadence, 'interval_seconds'),
      max_staleness_seconds: optInteger(cadence, 'max_staleness_seconds'),
      ...(optInteger(cadence, 'recovery_stability_count') !== null
        ? { recovery_stability_count: optInteger(cadence, 'recovery_stability_count') as number } : {}),
    },
    evidence_contract_ref: reqString(r, 'evidence_contract_ref'),
    metadata: optObject(r, 'metadata'),
  };
}

export function parsePolicySummary(raw: unknown, expectedTenantId: string): AlertPolicySummary {
  const r = asRecord(raw, 'alert policy');
  const scope = optObject(r, 'scope');
  return {
    policyId: reqUuid(r, 'policyId'),
    tenantId: requireSameTenant(r, expectedTenantId),
    name: reqString(r, 'name'),
    evidenceClass: optString(r, 'evidenceClass'),
    scope: scope ?? {},
    lifecycleState: reqEnum(r, 'lifecycleState', POLICY_LIFECYCLE_STATES),
    currentVersionNo: r.currentVersionNo == null ? null : reqInteger(r, 'currentVersionNo', 1),
    version: reqInteger(r, 'version', 1),
    createdAt: reqString(r, 'createdAt'),
    updatedAt: reqString(r, 'updatedAt'),
  };
}

export function parsePolicyVersion(raw: unknown, expectedPolicyId: string): AlertPolicyVersion {
  const r = asRecord(raw, 'alert policy version');
  const policyId = reqUuid(r, 'policyId');
  requireSameId(policyId, expectedPolicyId, 'policy version');
  return {
    policyId,
    versionNo: reqInteger(r, 'versionNo', 1),
    definition: r.definition == null ? null : parsePolicyDefinition(r.definition),
    evidenceContractRef: optString(r, 'evidenceContractRef'),
    stateAtCreation: reqEnum(r, 'stateAtCreation', POLICY_LIFECYCLE_STATES),
    backtestRef: optString(r, 'backtestRef'),
    shadowRef: optString(r, 'shadowRef'),
    activatedAt: optString(r, 'activatedAt'),
    activatedBy: optString(r, 'activatedBy'),
    createdAt: reqString(r, 'createdAt'),
  };
}

function withEtag(raw: unknown, response: Response, tenantId: string, policyId: string | null): { policy: AlertPolicySummary; etagVersion: number | null } {
  const policy = parsePolicySummary(raw, tenantId);
  if (policyId !== null) requireSameId(policy.policyId, policyId, 'alert policy');
  const etag = response.headers.get('etag');
  const etagVersion = parseQuotedRevision(etag);
  if (etag !== null && etagVersion !== policy.version) {
    contextMismatch('ETag version does not match the policy version');
  }
  return { policy, etagVersion };
}

// Calls ------------------------------------------------------------------------------------------

function ids(tenantId: string, policyId?: string): string[] {
  const issues: string[] = [];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (policyId !== undefined && !isUuid(policyId)) issues.push('policyId must be a canonical UUID');
  return issues;
}

export async function listAlertPolicies(
  session: CoreApiSession,
  tenantId: string,
  query: PolicyListQuery,
  signal?: AbortSignal,
): Promise<PolicyListResult> {
  const issues = [...ids(tenantId), ...pageIssues(query.page, query.limit)];
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, alertPolicyListPath(tenantId, query), getInit(signal), 200, STALE_CODES,
    (raw) => {
      const page = parsePage(raw, query.page, query.limit, (item) => parsePolicySummary(item, tenantId));
      if (page.items.length > query.limit) contextMismatch('policy page exceeds the requested limit');
      if (query.lifecycle && page.items.some((p) => p.lifecycleState !== query.lifecycle)) {
        contextMismatch('policy page contains a lifecycle state outside the requested filter');
      }
      return page;
    });
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}

export async function getAlertPolicy(session: CoreApiSession, tenantId: string, policyId: string, signal?: AbortSignal): Promise<PolicyGetResult> {
  const issues = ids(tenantId, policyId);
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, alertPolicyPath(tenantId, policyId), getInit(signal), 200, STALE_CODES,
    (raw, response) => withEtag(raw, response, tenantId, policyId));
  return outcome.state === 'ok' ? { kind: 'ok', ...outcome.value } : outcome.failure;
}

export async function listAlertPolicyVersions(
  session: CoreApiSession,
  tenantId: string,
  policyId: string,
  signal?: AbortSignal,
): Promise<VersionListResult> {
  const issues = ids(tenantId, policyId);
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, alertPolicyVersionsPath(tenantId, policyId), getInit(signal), 200, STALE_CODES,
    (raw) => {
      if (!Array.isArray(raw)) malformed('policy version list must be a JSON array');
      return raw.map((item) => parsePolicyVersion(item, policyId)).sort((a, b) => b.versionNo - a.versionNo);
    });
  return outcome.state === 'ok' ? { kind: 'ok', versions: outcome.value } : outcome.failure;
}

export async function getAlertPolicyVersion(
  session: CoreApiSession,
  tenantId: string,
  policyId: string,
  versionNo: number,
  signal?: AbortSignal,
): Promise<VersionGetResult> {
  const issues = ids(tenantId, policyId);
  if (!isPositiveSafeInteger(versionNo) || versionNo > JAVA_INT_MAX) issues.push('versionNo must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, alertPolicyVersionPath(tenantId, policyId, versionNo), getInit(signal), 200, STALE_CODES,
    (raw) => {
      const version = parsePolicyVersion(raw, policyId);
      if (version.versionNo !== versionNo) contextMismatch('policy version number does not match the request');
      return version;
    });
  return outcome.state === 'ok' ? { kind: 'ok', version: outcome.value } : outcome.failure;
}

function definitionIssues(definition: AlertPolicyDefinition | null | undefined): string[] {
  if (!definition || typeof definition !== 'object') return ['definition is required'];
  if (!isRecord(definition.root_condition)) return ['definition.root_condition is required'];
  return [];
}

export function serializeCreate(name: string, definition: AlertPolicyDefinition): string {
  return JSON.stringify({ name, scope: {}, definition });
}

export async function createAlertPolicy(
  session: CoreApiSession,
  tenantId: string,
  input: { readonly name: string; readonly definition: AlertPolicyDefinition },
  signal?: AbortSignal,
): Promise<PolicyMutationResult<'created'>> {
  const issues = [...ids(tenantId), ...definitionIssues(input.definition)];
  const name = typeof input.name === 'string' ? input.name.trim() : '';
  if (name.length === 0 || name.length > POLICY_NAME_MAX) issues.push(`name must be 1..${POLICY_NAME_MAX} characters`);
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, alertPoliciesPath(tenantId), jsonMutationInit('POST', serializeCreate(name, input.definition), {}, signal),
    201, STALE_CODES, (raw, response) => {
      const value = withEtag(raw, response, tenantId, null);
      // Contract: create always lands as DRAFT. Refuse non-DRAFT success bodies (no silent ACTIVE create).
      if (value.policy.lifecycleState !== 'DRAFT') {
        contextMismatch('create response lifecycleState must be DRAFT');
      }
      return value;
    });
  return outcome.state === 'ok' ? { kind: 'created', ...outcome.value } : outcome.failure;
}

export async function createAlertPolicyVersion(
  session: CoreApiSession,
  tenantId: string,
  policyId: string,
  expectedVersion: number,
  definition: AlertPolicyDefinition,
  signal?: AbortSignal,
): Promise<VersionCreateResult> {
  const issues = [...ids(tenantId, policyId), ...definitionIssues(definition)];
  if (!isPositiveSafeInteger(expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const init = jsonMutationInit('POST', JSON.stringify({ expectedVersion, definition }), { 'If-Match': quoteRevision(expectedVersion) }, signal);
  const outcome = await readParsed(session, alertPolicyVersionsPath(tenantId, policyId), init, 201, STALE_CODES,
    (raw) => parsePolicyVersion(raw, policyId));
  return outcome.state === 'ok' ? { kind: 'version-created', version: outcome.value } : outcome.failure;
}

export async function validateAlertPolicyVersion(
  session: CoreApiSession,
  tenantId: string,
  policyId: string,
  versionNo: number,
  signal?: AbortSignal,
): Promise<ValidateResult> {
  const issues = ids(tenantId, policyId);
  if (!isPositiveSafeInteger(versionNo) || versionNo > JAVA_INT_MAX) issues.push('versionNo must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, alertPolicyValidatePath(tenantId, policyId, versionNo), jsonMutationInit('POST', undefined, {}, signal),
    200, STALE_CODES, (raw) => {
      const r = asRecord(raw, 'validation result');
      const result = { ok: reqBoolean(r, 'ok'), policyId: reqUuid(r, 'policyId'), versionNo: reqInteger(r, 'versionNo', 1) };
      requireSameId(result.policyId, policyId, 'validation result');
      if (result.versionNo !== versionNo) contextMismatch('validation result version does not match the request');
      return result;
    });
  return outcome.state === 'ok' ? { kind: 'validated', result: outcome.value } : outcome.failure;
}

export function serializeAdvance(input: AdvanceInput): string {
  const evidenceRef = input.evidenceRef == null || input.evidenceRef.trim().length === 0 ? null : input.evidenceRef.trim();
  return JSON.stringify({ versionNo: input.versionNo, toState: input.toState, evidenceRef, expectedVersion: input.expectedVersion });
}

export async function advanceAlertPolicy(
  session: CoreApiSession,
  tenantId: string,
  policyId: string,
  input: AdvanceInput,
  signal?: AbortSignal,
): Promise<PolicyMutationResult<'advanced'>> {
  const issues = ids(tenantId, policyId);
  if (!isPositiveSafeInteger(input.versionNo) || input.versionNo > JAVA_INT_MAX) issues.push('versionNo must be a positive integer');
  if (!isPositiveSafeInteger(input.expectedVersion)) issues.push('expectedVersion must be a positive integer');
  if (!(POLICY_LIFECYCLE_STATES as readonly string[]).includes(input.toState)) issues.push('toState is not a recognised state');
  if (issues.length > 0) return invalidInput(issues);
  const init = jsonMutationInit('POST', serializeAdvance(input), { 'If-Match': quoteRevision(input.expectedVersion) }, signal);
  const outcome = await readParsed(session, alertPolicyAdvancePath(tenantId, policyId), init, 200, STALE_CODES,
    (raw, response) => withEtag(raw, response, tenantId, policyId));
  return outcome.state === 'ok' ? { kind: 'advanced', ...outcome.value } : outcome.failure;
}

/** Evaluates one ACTIVE policy now. This writes alert state (create/update/resolve); it is not a preview. */
export async function evaluateAlertPolicy(
  session: CoreApiSession,
  tenantId: string,
  policyId: string,
  signal?: AbortSignal,
): Promise<EvaluateResult> {
  const issues = ids(tenantId, policyId);
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, alertPolicyEvaluatePath(tenantId, policyId), jsonMutationInit('POST', undefined, {}, signal),
    200, STALE_CODES, (raw) => {
      const r = asRecord(raw, 'policy evaluation');
      const id = reqUuid(r, 'policyId');
      requireSameId(id, policyId, 'policy evaluation');
      const alertIds = r.alertIds;
      if (!Array.isArray(alertIds) || alertIds.some((a) => typeof a !== 'string' || !isUuid(a))) malformed('alertIds must be an array of UUIDs');
      return {
        policyId: id,
        versionNo: reqInteger(r, 'versionNo', 1),
        evaluatedEntities: reqInteger(r, 'evaluatedEntities', 0),
        alertsCreated: reqInteger(r, 'alertsCreated', 0),
        alertsUpdated: reqInteger(r, 'alertsUpdated', 0),
        alertsResolved: reqInteger(r, 'alertsResolved', 0),
        alertIds: [...alertIds] as string[],
      };
    });
  return outcome.state === 'ok' ? { kind: 'evaluated', result: outcome.value } : outcome.failure;
}
