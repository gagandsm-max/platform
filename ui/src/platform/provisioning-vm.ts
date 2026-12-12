/**
 * Customer-facing view model for Provisioning & Discovery (Platform_20 review, approval,
 * exclusion and discovery). Pure functions only: decision availability, failure wording,
 * discovery placement messaging, form validation and write-only secret handling.
 * Core remains the authority for state, revision and permission; nothing here grants access.
 */

import type { CoreFailure } from './core-api-http.js';
import { DATA_STATE_COPY, classifyDataState, type CustomerDataState, type ReadOutcome } from './data-state-semantics.js';
import { codeLabel } from './customer-labels.js';
import { isUuid } from './metric-observations.js';
import {
  DECISION_REASON_MAX,
  DISPLAY_NAME_MAX,
  activationEligible,
  allowedDecisions,
  type ActivationInput,
  type ActivationResultRecord,
  type DecisionInput,
  type DecisionResultRecord,
  type OnboardingDecision,
} from './onboarding-client.js';
import { SENSOR_ID_PATTERN } from './recurring-assignment-client.js';
import {
  DISCOVERY_INPUT_BOUNDS,
  DISCOVERY_PLACEMENT_DEFERRAL_REASONS,
  type DiscoveryInput,
  type DiscoveryMethod,
} from './discovery-client.js';
import {
  isProfileUsable,
  validateCredentialWrite,
  type CredentialProfileRecord,
  type CredentialWriteInput,
  type SnmpCredentialMaterialInput,
} from './credential-profile-client.js';

export type FailureAction = 'reload' | 'retry' | 'none';

export interface CustomerFailure {
  readonly state: CustomerDataState;
  readonly title: string;
  readonly message: string;
  readonly action: FailureAction;
}

/** A collection route always exists for the tenant, so Core's concealed 404 there means access was refused. */
export type ReadScope = 'collection' | 'item';

export const APPROVED_AWAITING_PREFLIGHT_MESSAGE =
  'Approved. Monitoring setup is waiting for pre-activation checks; this device is not yet actively monitored.';
export const STALE_CANDIDATE_MESSAGE = 'This candidate changed since you opened it. Reload to see the latest before deciding.';

export const DECISION_LABELS: Readonly<Record<OnboardingDecision, string>> = {
  APPROVE: 'Approve',
  UNMANAGED: 'Leave unmanaged',
  REJECT: 'Reject',
  EXCLUDE: 'Exclude permanently',
  REOPEN: 'Reopen for review',
};

const LIFECYCLE_LABELS: Readonly<Record<string, string>> = {
  PENDING_APPROVAL: 'Awaiting review',
  PROVISIONING: 'Approved, setup pending',
  ACTIVE: 'Active',
  UNMANAGED: 'Left unmanaged',
  REJECTED: 'Rejected',
  EXCLUDED: 'Excluded',
};

export function lifecycleLabel(state: string): string {
  return Object.prototype.hasOwnProperty.call(LIFECYCLE_LABELS, state) ? LIFECYCLE_LABELS[state] : codeLabel(state);
}

export function identityConflictLabel(state: string): string {
  return state === 'NONE' ? 'No conflict' : `Conflict: ${codeLabel(state).toLowerCase()}`;
}

export function technicalSummary(failure: CoreFailure | null): string | null {
  if (!failure) {
    return null;
  }
  const parts: string[] = [];
  if (failure.httpStatus !== null) parts.push(`HTTP ${failure.httpStatus}`);
  if (failure.code) parts.push(failure.code);
  if (failure.correlationId) parts.push(`correlation ${failure.correlationId}`);
  for (const [field, message] of Object.entries(failure.fieldErrors)) parts.push(`${field}: ${message}`);
  parts.push(...failure.issues);
  return parts.length > 0 ? parts.join(' · ') : failure.kind;
}

function readOutcomeOf(failure: CoreFailure, scope: ReadScope): ReadOutcome {
  switch (failure.kind) {
    case 'unauthenticated':
      return 'unauthenticated';
    case 'forbidden':
      return 'forbidden';
    case 'not-found':
      return scope === 'collection' ? 'forbidden' : 'not-found';
    case 'unavailable':
      return 'unavailable';
    default:
      return 'error';
  }
}

export function readDataState(
  input: { readonly loading: boolean; readonly failure: CoreFailure | null; readonly itemCount: number | null },
  scope: ReadScope,
): CustomerDataState {
  return classifyDataState({
    loading: input.loading,
    bound: true,
    outcome: input.failure ? readOutcomeOf(input.failure, scope) : 'ok',
    itemCount: input.itemCount,
  });
}

export function readFailureCopy(failure: CoreFailure, scope: ReadScope): CustomerFailure {
  const state = readDataState({ loading: false, failure, itemCount: null }, scope);
  const copy = DATA_STATE_COPY[state];
  const message = state === 'not-found'
    ? 'This item does not exist for your tenant, or your role does not allow you to see it.'
    : copy.message;
  const action: FailureAction = state === 'source-unavailable' || state === 'error' ? 'retry' : 'none';
  return { state, title: copy.title, message, action };
}

export interface DecisionPanelModel {
  readonly decisions: readonly OnboardingDecision[];
  readonly approveBlockedByConflict: boolean;
  readonly reopenRequiresPermission: boolean;
  readonly note: string | null;
}

export function decisionPanelModel(candidate: {
  readonly lifecycleState: string;
  readonly identityConflictState: string;
  readonly entityId?: string | null;
}): DecisionPanelModel {
  const decisions = allowedDecisions(candidate.lifecycleState, candidate.identityConflictState);
  const approveBlockedByConflict = candidate.lifecycleState === 'PENDING_APPROVAL' && candidate.identityConflictState !== 'NONE';
  const reopenRequiresPermission = decisions.includes('REOPEN');
  let note: string | null = null;
  if (approveBlockedByConflict) {
    note = 'Approval is unavailable until the identity conflict is reconciled. You can still leave it unmanaged, reject it or exclude it.';
  } else if (reopenRequiresPermission) {
    note = 'Reopening returns this candidate to the review queue. It needs the administrative exclusion-reopen permission; the server checks this when you submit.';
  } else if (decisions.length === 0) {
    note = candidate.lifecycleState === 'PROVISIONING'
      ? activationEligible({
        lifecycleState: candidate.lifecycleState,
        identityConflictState: candidate.identityConflictState,
        entityId: candidate.entityId ?? null,
      })
        ? 'This candidate is approved. Request activation below; Core runs durable pre-activation checks and may return PREFLIGHT blockers. It is not actively monitored until state becomes ACTIVE.'
        : 'This candidate is approved. Monitoring setup is waiting for pre-activation checks, and it is not yet actively monitored. No review decision is available.'
      : candidate.lifecycleState === 'ACTIVE'
        ? 'This candidate is monitored. No review decision is available.'
        : 'No review decision is available for this candidate in its current state.';
  }
  return { decisions, approveBlockedByConflict, reopenRequiresPermission, note };
}

export interface DecisionFormDraft {
  readonly decision: string | null;
  readonly reason: string;
  readonly displayName: string;
}

export type DecisionFormIssues = Partial<Record<'decision' | 'reason' | 'displayName', string>>;

export function decisionFormIssues(draft: DecisionFormDraft, allowed: readonly string[]): DecisionFormIssues {
  const issues: DecisionFormIssues = {};
  if (draft.decision === null || !allowed.includes(draft.decision)) {
    issues.decision = 'Choose a decision.';
  }
  if (draft.reason.trim().length === 0) {
    issues.reason = 'Enter a reason for this decision. It is recorded in the audit history.';
  } else if (draft.reason.trim().length > DECISION_REASON_MAX) {
    issues.reason = `Reason must be at most ${DECISION_REASON_MAX} characters.`;
  }
  if (draft.decision === 'APPROVE' && draft.displayName.trim().length > DISPLAY_NAME_MAX) {
    issues.displayName = `Display name must be at most ${DISPLAY_NAME_MAX} characters.`;
  }
  return issues;
}

export function decisionInputFromDraft(draft: DecisionFormDraft, expectedRevision: number): DecisionInput {
  const displayName = draft.decision === 'APPROVE' && draft.displayName.trim().length > 0 ? draft.displayName.trim() : null;
  return { decision: draft.decision ?? '', expectedRevision, reason: draft.reason.trim(), displayName };
}

export function decisionResultMessage(result: DecisionResultRecord): string {
  switch (result.lifecycleState) {
    case 'ACTIVE':
      return 'Decision recorded. This device is actively monitored.';
    case 'PROVISIONING':
      return result.provisioningStatus === 'PENDING_PREFLIGHT'
        ? APPROVED_AWAITING_PREFLIGHT_MESSAGE
        : 'Approved. Monitoring setup has not been requested yet; this device is not actively monitored.';
    case 'UNMANAGED':
      return 'Left unmanaged. This device is not monitored.';
    case 'REJECTED':
      return 'Rejected. This device will not be onboarded.';
    case 'EXCLUDED':
      return 'Excluded permanently. Rediscovery will not propose it again until an administrator reopens it.';
    case 'PENDING_APPROVAL':
      return 'Reopened. The candidate is back in the review queue.';
    default:
      return `Decision recorded. Current state: ${lifecycleLabel(result.lifecycleState)}.`;
  }
}

export interface ActivationFormDraft {
  readonly profileId: string;
  readonly profileVersion: string;
  readonly sensorId: string;
  readonly credentialProfileRef: string;
  readonly reason: string;
}

export type ActivationFormIssues = Partial<Record<
  'profileId' | 'profileVersion' | 'sensorId' | 'credentialProfileRef' | 'reason',
  string
>>;

export const EMPTY_ACTIVATION_DRAFT: ActivationFormDraft = {
  profileId: '',
  profileVersion: '1',
  sensorId: '',
  credentialProfileRef: '',
  reason: '',
};

const ACTIVATION_BLOCKER_LABELS: Readonly<Record<string, string>> = {
  PROVISIONING_AUTHORITY_UNAVAILABLE:
    'Provisioning authority is not available on Core. Activation stays in PREFLIGHT; the device is not monitored.',
  PROVISIONING_AUTHORITY_INCONSISTENT:
    'Provisioning authority returned inconsistent evidence. Activation stays in PREFLIGHT.',
  PREFLIGHT_ENTITLEMENT_UNVERIFIED: 'Licence entitlement could not be verified.',
  PREFLIGHT_MONITORING_PROFILE_UNVERIFIED: 'Monitoring profile could not be verified.',
  PREFLIGHT_CORE_STORAGE_UNVERIFIED: 'Core storage capacity could not be verified.',
  PREFLIGHT_SENSOR_STORAGE_UNVERIFIED: 'Sensor storage capacity could not be verified.',
  PREFLIGHT_SENSOR_CAPACITY_UNVERIFIED: 'Sensor capacity could not be verified.',
  PREFLIGHT_CREDENTIAL_UNVERIFIED: 'Credential authority could not be verified.',
  PREFLIGHT_SENSOR_ASSIGNMENT_UNVERIFIED: 'Sensor assignment could not be verified.',
  PREFLIGHT_DEVICE_PREFLIGHT_UNVERIFIED: 'Device preflight checks could not be verified.',
  // Licence-class denials (commercial) — distinct from technical capacity.
  PREFLIGHT_ENTITLEMENT_LICENCE_EXPIRED:
    'Licence is expired for new activation. Existing polling may continue only within grace; this activation was not applied.',
  PREFLIGHT_ENTITLEMENT_LICENCE_TRUST_UNAVAILABLE:
    'Commercial licence trust is not configured. Activation stays blocked until an authorized grant is admitted.',
  PREFLIGHT_ENTITLEMENT_LICENCE_GRANT_REPLACED:
    'The effective licence grant changed during preflight. Reload and retry activation.',
  PREFLIGHT_ENTITLEMENT_LICENCE_COUNT_EXHAUSTED:
    'Licence count is exhausted for this module/meter. Free capacity or obtain entitlement before retrying.',
  // Technical capacity / evidence (independent of licence).
  PREFLIGHT_SENSOR_CAPACITY_CAPACITY_ENVELOPE_UNAVAILABLE:
    'No current certified Sensor execution envelope for the profile cost-model version. Technical capacity cannot be admitted.',
  PREFLIGHT_SENSOR_CAPACITY_CAPACITY_INSUFFICIENT:
    'Measured technical capacity is insufficient for this profile demand. Reduce demand or free Sensor resources.',
  PREFLIGHT_CORE_STORAGE_CAPACITY_INSUFFICIENT:
    'Core storage admission failed (80% protection). Free Core volume capacity before retrying.',
  PREFLIGHT_SENSOR_STORAGE_CAPACITY_STALE:
    'Sensor storage observation is missing or stale. Wait for a fresh Sensor report, then retry.',
  PREFLIGHT_DEVICE_PREFLIGHT_ENDPOINT_UNAVAILABLE:
    'No active primary management endpoint is bound for this entity. Complete discovery evidence first.',
  PREFLIGHT_DEVICE_PREFLIGHT_ENDPOINT_CHANGED:
    'Management endpoint evidence changed. Reload the candidate and confirm discovery before retrying.',
  PREFLIGHT_MONITORING_PROFILE_PROFILE_UNAVAILABLE:
    'Exact monitoring profile version was not found. Publish or select a known immutable version.',
};

export function activationBlockerLabel(code: string): string {
  return Object.prototype.hasOwnProperty.call(ACTIVATION_BLOCKER_LABELS, code)
    ? ACTIVATION_BLOCKER_LABELS[code]
    : `Preflight blocked: ${codeLabel(code)}.`;
}

export function activationFormIssues(draft: ActivationFormDraft): ActivationFormIssues {
  const issues: ActivationFormIssues = {};
  if (!isUuid(draft.profileId.trim())) {
    issues.profileId = 'Enter the monitoring profile UUID Core should use.';
  }
  const version = Number(draft.profileVersion.trim());
  if (!Number.isInteger(version) || version < 1) {
    issues.profileVersion = 'Profile version must be a positive whole number.';
  }
  if (!SENSOR_ID_PATTERN.test(draft.sensorId.trim())) {
    issues.sensorId = 'Choose or enter a valid Sensor identity.';
  }
  if (draft.credentialProfileRef.trim().length > 0 && !isUuid(draft.credentialProfileRef.trim())) {
    issues.credentialProfileRef = 'Credential profile must be a UUID when provided.';
  }
  if (draft.reason.trim().length === 0) {
    issues.reason = 'Enter a reason for activation. It is recorded in the audit history.';
  } else if (draft.reason.trim().length > DECISION_REASON_MAX) {
    issues.reason = `Reason must be at most ${DECISION_REASON_MAX} characters.`;
  }
  return issues;
}

export function activationInputFromDraft(draft: ActivationFormDraft, expectedRevision: number): ActivationInput {
  const credential = draft.credentialProfileRef.trim();
  return {
    expectedRevision,
    reason: draft.reason.trim(),
    selection: {
      profileId: draft.profileId.trim(),
      profileVersion: Number(draft.profileVersion.trim()),
      sensorId: draft.sensorId.trim(),
      credentialProfileRef: credential.length > 0 ? credential : null,
    },
  };
}

export function activationResultMessage(result: ActivationResultRecord): string {
  if (result.state === 'ACTIVE') {
    return 'Activation completed. This device is now actively monitored.';
  }
  return 'Activation stayed in PREFLIGHT. Core recorded durable blockers; this device is not actively monitored.';
}

export function activationFailure(failure: CoreFailure): CustomerFailure {
  switch (failure.kind) {
    case 'stale':
      return { state: 'stale', title: 'Candidate changed', message: STALE_CANDIDATE_MESSAGE, action: 'reload' };
    case 'forbidden':
    case 'not-found':
      return {
        state: 'permission-restricted',
        title: 'Activation not allowed',
        message: 'Your role does not allow activation, or the candidate no longer exists for your tenant. Nothing was changed.',
        action: 'none',
      };
    case 'unauthenticated':
      return sessionExpired();
    case 'unavailable':
      return {
        state: 'source-unavailable',
        title: 'Server not reachable',
        message: 'The server could not be reached, so activation may not have been recorded. Try again without changing the request; an unchanged retry is recognised and not applied twice.',
        action: 'retry',
      };
    case 'conflict':
      return {
        state: 'error',
        title: 'Activation conflict',
        message: failure.code === 'IDEMPOTENCY_CONFLICT'
          ? 'This activation key was already used with different input. Reload and submit a new request.'
          : 'The activation request conflicted with current Core state. Reload before trying again.',
        action: 'reload',
      };
    case 'validation':
    case 'rejected':
      return {
        state: 'error',
        title: 'Activation rejected',
        message: activationRejectedMessage(failure.code),
        action: 'none',
      };
    case 'invalid-response':
      return unverifiedOutcome('candidate');
    default:
      return {
        state: 'error',
        title: 'Activation failed',
        message: 'Activation could not be completed. Reload the candidate before trying again.',
        action: 'reload',
      };
  }
}

function activationRejectedMessage(code: string | null): string {
  switch (code) {
    case 'INVALID_STATE_TRANSITION':
      return 'Core requires an approved, conflict-free candidate with provisioned inventory before activation.';
    case 'PROFILE_UNAVAILABLE':
      return 'The exact monitoring profile version was not found. Nothing was activated.';
    case 'PROFILE_VERSION_CONFLICT':
      return 'That immutable profile version already exists with different content. Choose another version or reuse the published digest.';
    case 'PREFLIGHT_AUTHORITY_EXPIRED':
    case 'PREFLIGHT_PROFILE_CHANGED':
      return 'Activation prerequisites expired or the profile evidence changed before commit. Reload and retry.';
    case 'LICENCE_GRANT_REPLACED':
      return 'Licence grant evidence changed during activation. Reload and retry; nothing was left half-applied.';
    case 'PROVISIONING_AUTHORITY_UNAVAILABLE':
      return 'Provisioning authority is unavailable on Core. Nothing was activated.';
    default:
      if (code?.startsWith('LICENCE_')) {
        return 'Commercial licence admission denied this activation. Technical capacity was not used as a substitute.';
      }
      if (code?.startsWith('CAPACITY_')) {
        return 'Technical capacity admission denied this activation. Licence entitlement was not used as a substitute.';
      }
      return 'Core rejected the activation request. Check the selection and try again.';
  }
}

function sessionExpired(): CustomerFailure {
  return { state: 'session-expired', ...DATA_STATE_COPY['session-expired'], action: 'none' };
}

function unverifiedOutcome(subject: string): CustomerFailure {
  return {
    state: 'error',
    title: 'Outcome could not be confirmed',
    message: `The server's reply could not be verified, so the outcome is unknown. Reload to see the current state of the ${subject} before trying again.`,
    action: 'reload',
  };
}

export function decisionFailure(failure: CoreFailure, decision: string): CustomerFailure {
  switch (failure.kind) {
    case 'stale':
      return { state: 'stale', title: 'Candidate changed', message: STALE_CANDIDATE_MESSAGE, action: 'reload' };
    case 'forbidden':
    case 'not-found':
      return {
        state: 'permission-restricted',
        title: 'Decision not allowed',
        message: decision === 'REOPEN'
          ? 'Reopening needs the administrative exclusion-reopen permission. Your role may not include it, or the candidate no longer exists for your tenant. Nothing was changed.'
          : 'Your role does not allow this decision, or the candidate no longer exists for your tenant. Nothing was changed.',
        action: 'none',
      };
    case 'unauthenticated':
      return sessionExpired();
    case 'unavailable':
      return {
        state: 'source-unavailable',
        title: 'Server not reachable',
        message: 'The server could not be reached, so the decision may not have been recorded. Try again without changing the decision; an unchanged retry is recognised and not applied twice.',
        action: 'retry',
      };
    case 'conflict':
      return {
        state: 'error',
        title: 'Decision conflict',
        message: 'This decision conflicts with an earlier submission. Reload the candidate and decide again.',
        action: 'reload',
      };
    case 'rejected':
      return {
        state: 'error',
        title: 'Decision not accepted',
        message: 'The server did not allow this decision for the candidate in its current state. Reload to see the latest before deciding.',
        action: 'reload',
      };
    case 'validation':
    case 'invalid-input':
      return {
        state: 'error',
        title: 'Check the decision details',
        message: 'The decision details were not accepted. Check the reason and display name, then try again.',
        action: 'none',
      };
    default:
      return unverifiedOutcome('candidate');
  }
}

export function parseListText(text: string): string[] {
  return text.split(/[\n,]/).map((item) => item.trim()).filter((item) => item.length > 0);
}

export interface DiscoveryFormDraft {
  readonly name: string;
  readonly targetsText: string;
  readonly icmp: boolean;
  readonly snmp: boolean;
  readonly credentialProfileId: string;
  readonly timeoutMs: string;
  readonly maxRetries: string;
  readonly siteId: string;
  readonly sensorPoolId: string;
}

export const EMPTY_DISCOVERY_DRAFT: DiscoveryFormDraft = {
  name: '',
  targetsText: '',
  icmp: true,
  snmp: false,
  credentialProfileId: '',
  timeoutMs: '',
  maxRetries: '',
  siteId: '',
  sensorPoolId: '',
};

export type DiscoveryFormField =
  | 'name' | 'targets' | 'methods' | 'credentialProfile' | 'timeoutMs' | 'maxRetries' | 'siteId' | 'sensorPoolId';

function optionalInteger(text: string): number | null | 'invalid' {
  const trimmed = text.trim();
  if (trimmed === '') return null;
  if (!/^\d+$/.test(trimmed)) return 'invalid';
  return Number(trimmed);
}

function outsideRange(value: number | null | 'invalid', min: number, max: number): boolean {
  return value === 'invalid' || (value !== null && (value < min || value > max));
}

export function discoveryFormIssues(draft: DiscoveryFormDraft): Partial<Record<DiscoveryFormField, string>> {
  const b = DISCOVERY_INPUT_BOUNDS;
  const issues: Partial<Record<DiscoveryFormField, string>> = {};
  const name = draft.name.trim();
  if (name.length === 0) issues.name = 'Enter a name for this discovery.';
  else if (name.length > b.maxNameLength) issues.name = `Name must be at most ${b.maxNameLength} characters.`;
  const targets = parseListText(draft.targetsText);
  if (targets.length === 0) issues.targets = 'Enter at least one IP address, hostname or IPv4 CIDR range.';
  else if (targets.length > b.maxTargets) issues.targets = `Enter at most ${b.maxTargets} targets.`;
  else if (targets.some((target) => target.length > b.maxTargetLength)) issues.targets = `Each target must be at most ${b.maxTargetLength} characters.`;
  if (!draft.icmp && !draft.snmp) issues.methods = 'Choose at least one discovery method.';
  if (draft.snmp && draft.credentialProfileId.trim() === '') {
    issues.credentialProfile = 'SNMP discovery needs a credential profile. Choose one, or use ICMP only.';
  }
  if (outsideRange(optionalInteger(draft.timeoutMs), b.minTimeoutMs, b.maxTimeoutMs)) {
    issues.timeoutMs = `Timeout must be a whole number from ${b.minTimeoutMs} to ${b.maxTimeoutMs} milliseconds.`;
  }
  if (outsideRange(optionalInteger(draft.maxRetries), b.minRetries, b.maxRetries)) {
    issues.maxRetries = `Retries must be a whole number from ${b.minRetries} to ${b.maxRetries}.`;
  }
  if (draft.siteId.trim() !== '' && !isUuid(draft.siteId.trim())) issues.siteId = 'Site ID must be a complete ID in UUID format.';
  if (draft.sensorPoolId.trim() !== '' && !isUuid(draft.sensorPoolId.trim())) issues.sensorPoolId = 'Sensor pool ID must be a complete ID in UUID format.';
  return issues;
}

export function discoveryInputFromDraft(draft: DiscoveryFormDraft): DiscoveryInput {
  const methods: DiscoveryMethod[] = [];
  if (draft.icmp) methods.push('ICMP');
  if (draft.snmp) methods.push('SNMP');
  const asNumber = (text: string): number | null => {
    const value = optionalInteger(text);
    return value === 'invalid' ? null : value;
  };
  const blankToNull = (text: string): string | null => (text.trim() === '' ? null : text.trim());
  return {
    name: draft.name.trim(),
    targets: parseListText(draft.targetsText),
    requestedMethods: methods,
    credentialProfileRef: draft.snmp ? blankToNull(draft.credentialProfileId) : null,
    siteId: blankToNull(draft.siteId),
    sensorPoolId: blankToNull(draft.sensorPoolId),
    timeoutMs: asNumber(draft.timeoutMs),
    maxRetries: asNumber(draft.maxRetries),
  };
}

export interface SnmpAvailability {
  readonly enabled: boolean;
  readonly reason: string | null;
  readonly usable: readonly CredentialProfileRecord[];
}

export function snmpAvailability(profiles: readonly CredentialProfileRecord[] | null): SnmpAvailability {
  if (profiles === null) {
    return {
      enabled: false,
      reason: 'SNMP needs a credential profile, but credential profiles could not be loaded. You can still run ICMP discovery.',
      usable: [],
    };
  }
  const usable = profiles.filter(isProfileUsable);
  if (usable.length === 0) {
    return {
      enabled: false,
      reason: 'SNMP needs an active credential profile. Create one under Credential profiles, or run ICMP discovery.',
      usable,
    };
  }
  return { enabled: true, reason: null, usable };
}

export interface DiscoveryStatusView {
  readonly label: string;
  readonly detail: string;
  readonly waitingForSensor: boolean;
}

export function discoveryStatusView(request: {
  readonly status: string;
  readonly failureReason: string | null;
  readonly assignedSensorId: string | null;
}): DiscoveryStatusView {
  const deferred = request.failureReason !== null
    && (DISCOVERY_PLACEMENT_DEFERRAL_REASONS as readonly string[]).includes(request.failureReason);
  switch (request.status) {
    case 'PENDING':
      return deferred
        ? {
          label: 'Accepted, waiting for an eligible Sensor',
          detail: 'Discovery has not started. It starts when an eligible Sensor is available to run it.',
          waitingForSensor: true,
        }
        : {
          label: 'Accepted, not started',
          detail: request.failureReason ? `Waiting to be placed on a Sensor (${codeLabel(request.failureReason)}).` : 'Waiting to be placed on a Sensor.',
          waitingForSensor: false,
        };
    case 'ASSIGNED':
      return { label: 'Assigned to a Sensor, not started', detail: 'A Sensor has been chosen; results appear once it runs.', waitingForSensor: false };
    case 'RUNNING':
      return { label: 'Running', detail: 'A Sensor is running this discovery.', waitingForSensor: false };
    case 'COMPLETED':
      return { label: 'Completed', detail: 'Discovered devices appear as candidates for review.', waitingForSensor: false };
    case 'FAILED':
      return {
        label: 'Failed',
        detail: request.failureReason ? `Reason: ${codeLabel(request.failureReason)}.` : 'No reason was reported.',
        waitingForSensor: false,
      };
    case 'CANCELLED':
      return { label: 'Cancelled', detail: 'This discovery was cancelled.', waitingForSensor: false };
    default:
      return { label: codeLabel(request.status), detail: '', waitingForSensor: false };
  }
}

type AcceptedSubmit =
  | { readonly kind: 'accepted-placed'; readonly request: Parameters<typeof discoveryStatusView>[0] }
  | { readonly kind: 'accepted-not-placed'; readonly request: Parameters<typeof discoveryStatusView>[0]; readonly reason: string | null };

export function discoverySubmitMessage(result: AcceptedSubmit): string {
  if (result.kind === 'accepted-placed') {
    return 'Accepted and assigned to a Sensor. Its progress appears in the discovery list.';
  }
  const view = discoveryStatusView(result.request);
  return `${view.label}. ${view.detail}`;
}

export function discoveryCancelMessage(request: { readonly name: string }): string {
  return `Discovery “${request.name}” was cancelled. It will not run further probes.`;
}

export function discoveryCancelFailure(failure: CoreFailure): CustomerFailure {
  switch (failure.kind) {
    case 'forbidden':
    case 'not-found':
      return {
        state: 'permission-restricted',
        title: 'Cancellation not allowed',
        message: 'Your role does not allow cancelling this discovery, or it no longer exists for your tenant. Nothing was changed.',
        action: 'none',
      };
    case 'unauthenticated':
      return sessionExpired();
    case 'unavailable':
      return {
        state: 'source-unavailable',
        title: 'Server not reachable',
        message: 'The server could not be reached, so cancellation may not have been recorded. Try again without changing the reason.',
        action: 'retry',
      };
    case 'validation':
    case 'invalid-input':
    case 'conflict':
    case 'rejected':
      return {
        state: 'error',
        title: 'Cancellation rejected',
        message: failure.code === 'INVALID_STATE_TRANSITION'
          ? 'Completed or failed discoveries cannot be cancelled.'
          : 'Core rejected the cancellation. Reload the request and try again.',
        action: 'reload',
      };
    case 'invalid-response':
      return unverifiedOutcome('discovery request');
    default:
      return {
        state: 'error',
        title: 'Cancellation failed',
        message: 'Cancellation could not be completed. Reload the request before trying again.',
        action: 'reload',
      };
  }
}

export function discoveryFailure(failure: CoreFailure): CustomerFailure {
  switch (failure.kind) {
    case 'forbidden':
    case 'not-found':
      return {
        state: 'permission-restricted',
        title: 'Discovery not allowed',
        message: 'Your role does not allow running discovery for your tenant. Nothing was submitted.',
        action: 'none',
      };
    case 'unauthenticated':
      return sessionExpired();
    case 'unavailable':
      return {
        state: 'source-unavailable',
        title: 'Server not reachable',
        message: 'The server could not be reached, so the request may not have been recorded. Try again without changing the form; an unchanged retry is recognised and not applied twice.',
        action: 'retry',
      };
    case 'validation':
    case 'invalid-input':
    case 'rejected':
    case 'conflict':
    case 'stale':
      return {
        state: 'error',
        title: 'Discovery not accepted',
        message: 'The server did not accept this discovery request. Check the targets, methods and credential profile, then try again.',
        action: 'none',
      };
    default:
      return unverifiedOutcome('discovery list');
  }
}

export interface CredentialFormDraft {
  readonly displayName: string;
  readonly sensorIdsText: string;
  readonly version: string;
  readonly community: string;
  readonly username: string;
  readonly securityLevel: string;
  readonly authProtocol: string;
  readonly authSecret: string;
  readonly privacyProtocol: string;
  readonly privacySecret: string;
  readonly contextName: string;
  readonly legacyAcknowledged: boolean;
}

export const EMPTY_CREDENTIAL_DRAFT: CredentialFormDraft = {
  displayName: '',
  sensorIdsText: '',
  version: '3',
  community: '',
  username: '',
  securityLevel: 'AUTH_PRIV',
  authProtocol: 'SHA256',
  authSecret: '',
  privacyProtocol: 'AES',
  privacySecret: '',
  contextName: '',
  legacyAcknowledged: false,
};

export function clearCredentialSecrets(draft: CredentialFormDraft): CredentialFormDraft {
  return { ...draft, community: '', authSecret: '', privacySecret: '' };
}

export function credentialInputFromDraft(draft: CredentialFormDraft): CredentialWriteInput {
  const material: { -readonly [K in keyof SnmpCredentialMaterialInput]: SnmpCredentialMaterialInput[K] } = { version: draft.version };
  if (draft.version === '1' || draft.version === '2c') {
    material.community = draft.community;
  } else {
    material.username = draft.username.trim();
    material.securityLevel = draft.securityLevel;
    if (draft.securityLevel !== 'NO_AUTH_NO_PRIV') {
      material.authProtocol = draft.authProtocol;
      material.authSecret = draft.authSecret;
    }
    if (draft.securityLevel === 'AUTH_PRIV') {
      material.privacyProtocol = draft.privacyProtocol;
      material.privacySecret = draft.privacySecret;
    }
    if (draft.contextName.trim() !== '') {
      material.contextName = draft.contextName.trim();
    }
  }
  material.legacyAcknowledged = draft.legacyAcknowledged;
  return { displayName: draft.displayName.trim(), allowedSensorIds: parseListText(draft.sensorIdsText), material };
}

const CREDENTIAL_FIELD_WORDS: readonly (readonly [RegExp, string])[] = [
  [/material\.community/g, 'community string'],
  [/material\.username/g, 'username'],
  [/material\.securityLevel/g, 'security level'],
  [/material\.authProtocol/g, 'authentication protocol'],
  [/material\.authSecret/g, 'authentication passphrase'],
  [/material\.privacyProtocol/g, 'privacy protocol'],
  [/material\.privacySecret/g, 'privacy passphrase'],
  [/material\.contextName/g, 'context name'],
  [/material\.version/g, 'SNMP version'],
  [/allowedSensorIds/g, 'Allowed Sensor IDs'],
  [/displayName/g, 'name'],
  [/legacyAcknowledged/g, 'the legacy security acknowledgement'],
  [/NO_AUTH_NO_PRIV/g, 'no authentication, no privacy'],
  [/AUTH_NO_PRIV/g, 'authentication without privacy'],
  [/AUTH_PRIV/g, 'authentication and privacy'],
];

function customerCredentialIssue(issue: string): string {
  const text = CREDENTIAL_FIELD_WORDS.reduce((acc, [pattern, words]) => acc.replace(pattern, words), issue);
  return `${text.charAt(0).toUpperCase()}${text.slice(1)}.`;
}

const CREDENTIAL_ISSUE_FIELDS: readonly (readonly [string, string])[] = [
  ['legacyAcknowledged', 'legacy'],
  ['material.community', 'community'],
  ['material.username', 'username'],
  ['material.securityLevel', 'level'],
  ['material.authProtocol', 'auth-protocol'],
  ['material.authSecret', 'auth-secret'],
  ['material.privacyProtocol', 'privacy-protocol'],
  ['material.privacySecret', 'privacy-secret'],
  ['material.contextName', 'context'],
  ['material.version', 'version'],
  ['allowedSensorIds', 'sensors'],
  ['displayName', 'name'],
];

/** Customer issue text keyed by form field id suffix (provisioning-credential-<field>); first issue per field. */
export function credentialFieldIssues(draft: CredentialFormDraft): Readonly<Record<string, string>> {
  const fields: Record<string, string> = {};
  for (const issue of validateCredentialWrite(credentialInputFromDraft(draft))) {
    const match = CREDENTIAL_ISSUE_FIELDS.find(([token]) => issue.includes(token));
    const field = match ? match[1] : 'form';
    if (!(field in fields)) fields[field] = customerCredentialIssue(issue);
  }
  return fields;
}

export function credentialFormIssues(draft: CredentialFormDraft): string[] {
  return validateCredentialWrite(credentialInputFromDraft(draft)).map(customerCredentialIssue);
}

export function credentialFailure(failure: CoreFailure, action: 'create' | 'rotate' | 'revoke' | 'read'): CustomerFailure {
  if (failure.kind === 'invalid-response' && failure.code === 'SECRET_FIELD_PRESENT') {
    return {
      state: 'error',
      title: 'Response discarded',
      message: 'The server reply contained fields that are not expected for a credential profile and was discarded for safety. Reload to see the current profiles.',
      action: 'reload',
    };
  }
  if (action === 'read') {
    return readFailureCopy(failure, 'collection');
  }
  switch (failure.kind) {
    case 'stale':
      return {
        state: 'stale',
        title: 'Profile changed',
        message: 'This profile changed since you opened it. Reload to see the latest before changing it.',
        action: 'reload',
      };
    case 'forbidden':
    case 'not-found':
      return {
        state: 'permission-restricted',
        title: 'Change not allowed',
        message: 'Your role does not allow managing credential profiles, or the profile no longer exists for your tenant. Nothing was changed.',
        action: 'none',
      };
    case 'unauthenticated':
      return sessionExpired();
    case 'unavailable':
      return {
        state: 'source-unavailable',
        title: 'Server not reachable',
        message: action === 'create'
          ? 'The server could not be reached, so the profile may not have been created. Reload the list before trying again.'
          : 'The server could not be reached, so the change may not have been applied. Reload the list before trying again.',
        action: 'reload',
      };
    case 'validation':
    case 'invalid-input':
    case 'rejected':
    case 'conflict':
      return {
        state: 'error',
        title: 'Change not accepted',
        message: 'The server did not accept these profile details. Check the values and try again. Secret values must be entered again.',
        action: 'none',
      };
    default:
      return unverifiedOutcome('credential profiles');
  }
}
