/**
 * Onboarding candidate review over the browser-allowlisted Core routes.
 * Approval stops at PROVISIONING with provisioningStatus PENDING_PREFLIGHT; it is never
 * presented as active monitoring. Decision availability mirrors OnboardingPolicy.transition;
 * Core remains the authority and re-checks state, revision and permission on every decision.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  NO_STALE_CODES,
  type Page,
  asRecord,
  contextMismatch,
  getInit,
  idempotencyKeyIssues,
  invalidInput,
  isPositiveSafeInteger,
  jsonMutationInit,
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
  requirePageWindow,
  requireSameId,
  requireSameTenant,
  requireUuid,
  stringArray,
  tenantRoot,
} from './core-api-http.js';
import { SENSOR_ID_PATTERN } from './recurring-assignment-client.js';

export const ONBOARDING_STATES = ['PENDING_APPROVAL', 'PROVISIONING', 'ACTIVE', 'UNMANAGED', 'REJECTED', 'EXCLUDED'] as const;
export type OnboardingState = (typeof ONBOARDING_STATES)[number];

export const ONBOARDING_DECISIONS = ['APPROVE', 'UNMANAGED', 'REJECT', 'EXCLUDE', 'REOPEN'] as const;
export type OnboardingDecision = (typeof ONBOARDING_DECISIONS)[number];

export const PROVISIONING_STATUSES = ['PENDING_PREFLIGHT', 'NOT_REQUESTED'] as const;
export type ProvisioningStatus = (typeof PROVISIONING_STATUSES)[number];

export const DECISION_REASON_MAX = 1000;
export const DISPLAY_NAME_MAX = 255;

const STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

export interface OnboardingCandidateRecord {
  readonly candidateId: string;
  readonly tenantId: string;
  readonly sourceType: string;
  readonly sourceRef: string | null;
  readonly entityId: string | null;
  readonly lifecycleState: OnboardingState;
  readonly identityConflictState: string;
  readonly discoveredName: string | null;
  readonly proposedDisplayName: string | null;
  readonly proposedSiteId: string | null;
  readonly revision: number;
  readonly firstSeenAt: string | null;
  readonly lastSeenAt: string | null;
}

export interface DecisionInput {
  readonly decision: string;
  readonly expectedRevision: number;
  readonly reason: string;
  readonly displayName?: string | null;
}

export interface DecisionResultRecord {
  readonly decisionId: string;
  readonly candidateId: string;
  readonly decision: OnboardingDecision;
  readonly afterRevision: number;
  readonly lifecycleState: OnboardingState;
  readonly entityId: string | null;
  readonly provisioningStatus: ProvisioningStatus;
}

export interface OnboardingListRequest {
  readonly state?: string | null;
  readonly page: number;
  readonly limit: number;
}

export type OnboardingListResult = { readonly kind: 'ok'; readonly page: Page<OnboardingCandidateRecord> } | CoreFailure;
export type OnboardingCandidateResult =
  | {
    readonly kind: 'ok';
    readonly candidate: OnboardingCandidateRecord;
    readonly revision: number;
    readonly etagRevision: number | null;
  }
  | CoreFailure;
export type DecideResult = { readonly kind: 'decided'; readonly result: DecisionResultRecord } | CoreFailure;

/** Durable preflight / activation outcome from ProvisioningPreflightService.Result. */
export const ACTIVATION_STATES = ['ACTIVE', 'PREFLIGHT'] as const;
export type ActivationState = (typeof ACTIVATION_STATES)[number];

export interface ActivationSelection {
  readonly profileId: string;
  readonly profileVersion: number;
  readonly sensorId: string;
  /** Credential profile UUID reference; omitted when not required. */
  readonly credentialProfileRef?: string | null;
}

export interface ActivationInput {
  readonly expectedRevision: number;
  readonly reason: string;
  readonly selection: ActivationSelection;
}

export interface ActivationResultRecord {
  readonly requestId: string;
  readonly candidateId: string;
  readonly candidateRevision: number;
  readonly state: ActivationState;
  readonly blockers: readonly string[];
}

export type ActivateResult = { readonly kind: 'activated'; readonly result: ActivationResultRecord } | CoreFailure;

function isOnboardingState(value: unknown): value is OnboardingState {
  return typeof value === 'string' && (ONBOARDING_STATES as readonly string[]).includes(value);
}

export function onboardingCandidatesRoot(tenantId: string): string {
  return `${tenantRoot(tenantId)}/onboarding/candidates`;
}

export function onboardingCandidateListPath(tenantId: string, request: OnboardingListRequest): string {
  requirePageWindow(request.page, request.limit);
  const params = new URLSearchParams();
  if (request.state != null) {
    if (!isOnboardingState(request.state)) {
      throw new Error('state must be one of the onboarding lifecycle states');
    }
    params.set('state', request.state);
  }
  params.set('page', String(request.page));
  params.set('limit', String(request.limit));
  return `${onboardingCandidatesRoot(tenantId)}?${params.toString()}`;
}

export function onboardingCandidatePath(tenantId: string, candidateId: string): string {
  requireUuid('candidateId', candidateId);
  return `${onboardingCandidatesRoot(tenantId)}/${encodeURIComponent(candidateId)}`;
}

export function onboardingDecidePath(tenantId: string, candidateId: string): string {
  return `${onboardingCandidatePath(tenantId, candidateId)}:decide`;
}

export function onboardingActivatePath(tenantId: string, candidateId: string): string {
  return `${onboardingCandidatePath(tenantId, candidateId)}:activate`;
}

export function allowedDecisions(lifecycleState: string, identityConflictState?: string | null): readonly OnboardingDecision[] {
  if (lifecycleState === 'EXCLUDED' || lifecycleState === 'REJECTED' || lifecycleState === 'UNMANAGED') {
    return ['REOPEN'];
  }
  if (lifecycleState !== 'PENDING_APPROVAL') {
    return [];
  }
  return identityConflictState === 'NONE'
    ? ['APPROVE', 'UNMANAGED', 'REJECT', 'EXCLUDE']
    : ['UNMANAGED', 'REJECT', 'EXCLUDE'];
}

export function decisionRequiresExclusionReopenPermission(decision: string): boolean {
  return decision === 'REOPEN';
}

export function provisioningOutcome(result: DecisionResultRecord): 'awaiting-preflight' | 'not-requested' {
  return result.provisioningStatus === 'PENDING_PREFLIGHT' ? 'awaiting-preflight' : 'not-requested';
}

export function validateDecisionInput(input: DecisionInput): string[] {
  const issues: string[] = [];
  if (!(ONBOARDING_DECISIONS as readonly string[]).includes(input.decision)) {
    issues.push('decision must be APPROVE, UNMANAGED, REJECT, EXCLUDE or REOPEN');
  }
  if (!isPositiveSafeInteger(input.expectedRevision)) {
    issues.push('expectedRevision must be a positive integer');
  }
  if (typeof input.reason !== 'string' || input.reason.trim().length === 0 || input.reason.length > DECISION_REASON_MAX) {
    issues.push(`reason must contain 1..${DECISION_REASON_MAX} characters`);
  }
  if (input.displayName != null
    && (typeof input.displayName !== 'string' || input.displayName.trim().length === 0 || input.displayName.length > DISPLAY_NAME_MAX)) {
    issues.push(`displayName must contain 1..${DISPLAY_NAME_MAX} characters when provided`);
  }
  return issues;
}

export function parseOnboardingCandidate(raw: unknown, expectedTenantId: string): OnboardingCandidateRecord {
  const r = asRecord(raw, 'onboarding candidate');
  const candidateId = reqUuid(r, 'candidateId');
  const tenantId = requireSameTenant(r, expectedTenantId);
  return {
    candidateId,
    tenantId,
    sourceType: reqString(r, 'sourceType'),
    sourceRef: optString(r, 'sourceRef'),
    entityId: optUuid(r, 'entityId'),
    lifecycleState: reqEnum(r, 'lifecycleState', ONBOARDING_STATES),
    identityConflictState: reqString(r, 'identityConflictState'),
    discoveredName: optString(r, 'discoveredName'),
    proposedDisplayName: optString(r, 'proposedDisplayName'),
    proposedSiteId: optUuid(r, 'proposedSiteId'),
    revision: reqInteger(r, 'revision', 1),
    firstSeenAt: optString(r, 'firstSeenAt'),
    lastSeenAt: optString(r, 'lastSeenAt'),
  };
}

export function parseDecisionResult(raw: unknown, expectedCandidateId: string, sentDecision: string): DecisionResultRecord {
  const r = asRecord(raw, 'decision result');
  const candidateId = reqUuid(r, 'candidateId');
  requireSameId(candidateId, expectedCandidateId, 'decision candidate');
  const decision = reqEnum(r, 'decision', ONBOARDING_DECISIONS);
  if (decision !== sentDecision) {
    contextMismatch('decision result does not match the submitted decision');
  }
  return {
    decisionId: reqUuid(r, 'decisionId'),
    candidateId,
    decision,
    afterRevision: reqInteger(r, 'afterRevision', 1),
    lifecycleState: reqEnum(r, 'lifecycleState', ONBOARDING_STATES),
    entityId: optUuid(r, 'entityId'),
    provisioningStatus: reqEnum(r, 'provisioningStatus', PROVISIONING_STATUSES),
  };
}

export async function listOnboardingCandidates(
  session: CoreApiSession,
  tenantId: string,
  request: OnboardingListRequest,
  signal?: AbortSignal,
): Promise<OnboardingListResult> {
  const issues = [...pageIssues(request.page, request.limit)];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (request.state != null && !isOnboardingState(request.state)) issues.push('state must be one of the onboarding lifecycle states');
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, onboardingCandidateListPath(tenantId, request), getInit(signal), 200, NO_STALE_CODES,
    (raw) => parsePage(raw, request.page, request.limit, (item) => parseOnboardingCandidate(item, tenantId)));
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}

export async function getOnboardingCandidate(
  session: CoreApiSession,
  tenantId: string,
  candidateId: string,
  signal?: AbortSignal,
): Promise<OnboardingCandidateResult> {
  if (!isUuid(tenantId) || !isUuid(candidateId)) {
    return invalidInput(['tenantId and candidateId must be canonical UUIDs']);
  }
  const outcome = await readParsed(session, onboardingCandidatePath(tenantId, candidateId), getInit(signal), 200, NO_STALE_CODES,
    (raw, response) => {
      const candidate = parseOnboardingCandidate(raw, tenantId);
      requireSameId(candidate.candidateId, candidateId, 'onboarding candidate');
      const etag = response.headers.get('etag');
      const etagRevision = parseQuotedRevision(etag);
      if (etag !== null && etagRevision !== candidate.revision) {
        contextMismatch('ETag revision does not match the candidate revision');
      }
      return { candidate, etagRevision };
    });
  if (outcome.state !== 'ok') return outcome.failure;
  return {
    kind: 'ok',
    candidate: outcome.value.candidate,
    revision: outcome.value.candidate.revision,
    etagRevision: outcome.value.etagRevision,
  };
}

export async function decideCandidate(
  session: CoreApiSession,
  tenantId: string,
  candidateId: string,
  input: DecisionInput,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<DecideResult> {
  const issues = [...validateDecisionInput(input), ...idempotencyKeyIssues(idempotencyKey)];
  if (!isUuid(tenantId) || !isUuid(candidateId)) issues.push('tenantId and candidateId must be canonical UUIDs');
  if (issues.length > 0) return invalidInput(issues);
  const body: Record<string, unknown> = {
    decision: input.decision,
    expectedRevision: input.expectedRevision,
    reason: input.reason,
  };
  if (input.displayName != null) body.displayName = input.displayName;
  const init = jsonMutationInit('POST', JSON.stringify(body), {
    'Idempotency-Key': idempotencyKey,
    'If-Match': quoteRevision(input.expectedRevision),
  }, signal);
  const outcome = await readParsed(session, onboardingDecidePath(tenantId, candidateId), init, 200, STALE_CODES,
    (raw) => parseDecisionResult(raw, candidateId, input.decision));
  return outcome.state === 'ok' ? { kind: 'decided', result: outcome.value } : outcome.failure;
}

/** Eligible for POST :activate — approved, conflict-free, with provisioned inventory entity. */
export function activationEligible(candidate: {
  readonly lifecycleState: string;
  readonly identityConflictState: string;
  readonly entityId: string | null;
}): boolean {
  return candidate.lifecycleState === 'PROVISIONING'
    && candidate.identityConflictState === 'NONE'
    && candidate.entityId != null;
}

export function validateActivationInput(input: ActivationInput): string[] {
  const issues: string[] = [];
  if (!isPositiveSafeInteger(input.expectedRevision)) {
    issues.push('expectedRevision must be a positive integer');
  }
  if (typeof input.reason !== 'string' || input.reason.trim().length === 0 || input.reason.length > DECISION_REASON_MAX) {
    issues.push(`reason must contain 1..${DECISION_REASON_MAX} characters`);
  }
  if (!isUuid(input.selection.profileId)) {
    issues.push('selection.profileId must be a canonical UUID');
  }
  if (!isPositiveSafeInteger(input.selection.profileVersion)) {
    issues.push('selection.profileVersion must be a positive integer');
  }
  if (typeof input.selection.sensorId !== 'string' || !SENSOR_ID_PATTERN.test(input.selection.sensorId)) {
    issues.push('selection.sensorId must match the Sensor identity pattern');
  }
  if (input.selection.credentialProfileRef != null
    && (typeof input.selection.credentialProfileRef !== 'string'
      || !isUuid(input.selection.credentialProfileRef))) {
    issues.push('selection.credentialProfileRef must be a canonical UUID when provided');
  }
  return issues;
}

export function parseActivationResult(raw: unknown, expectedCandidateId: string): ActivationResultRecord {
  const r = asRecord(raw, 'activation result');
  const candidateId = reqUuid(r, 'candidateId');
  requireSameId(candidateId, expectedCandidateId, 'activation candidate');
  const state = reqEnum(r, 'state', ACTIVATION_STATES);
  const blockers = stringArray(r, 'blockers');
  if (state === 'ACTIVE' && blockers.length > 0) {
    contextMismatch('ACTIVE activation result cannot carry blockers');
  }
  if (state === 'PREFLIGHT' && blockers.length === 0) {
    contextMismatch('PREFLIGHT activation result must list blockers');
  }
  return {
    requestId: reqUuid(r, 'requestId'),
    candidateId,
    candidateRevision: reqInteger(r, 'candidateRevision', 1),
    state,
    blockers,
  };
}

export async function activateCandidate(
  session: CoreApiSession,
  tenantId: string,
  candidateId: string,
  input: ActivationInput,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<ActivateResult> {
  const issues = [...validateActivationInput(input), ...idempotencyKeyIssues(idempotencyKey)];
  if (!isUuid(tenantId) || !isUuid(candidateId)) issues.push('tenantId and candidateId must be canonical UUIDs');
  if (issues.length > 0) return invalidInput(issues);
  const selection: Record<string, unknown> = {
    profileId: input.selection.profileId,
    profileVersion: input.selection.profileVersion,
    sensorId: input.selection.sensorId,
    credentialProfileRef: input.selection.credentialProfileRef ?? null,
  };
  const body = {
    expectedRevision: input.expectedRevision,
    reason: input.reason.trim(),
    selection,
  };
  const init = jsonMutationInit('POST', JSON.stringify(body), {
    'Idempotency-Key': idempotencyKey,
    'If-Match': quoteRevision(input.expectedRevision),
  }, signal);
  const outcome = await readParsed(session, onboardingActivatePath(tenantId, candidateId), init, 200, STALE_CODES,
    (raw) => parseActivationResult(raw, candidateId));
  return outcome.state === 'ok' ? { kind: 'activated', result: outcome.value } : outcome.failure;
}
