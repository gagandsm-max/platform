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
  allowedDecisions,
  type DecisionInput,
  type DecisionResultRecord,
  type OnboardingDecision,
} from './onboarding-client.js';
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
import { RECURRING_COLLECTION_EXECUTION } from './recurring-assignment-client.js';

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

export function decisionPanelModel(candidate: { readonly lifecycleState: string; readonly identityConflictState: string }): DecisionPanelModel {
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
      ? 'This candidate is approved. Monitoring setup is waiting for pre-activation checks, and it is not yet actively monitored. No review decision is available.'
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

export const RECURRING_UNAVAILABLE = {
  title: 'Recurring monitoring is not available yet',
  message:
    'Recurring monitoring is configured per Sensor, and the server does not yet offer a list of Sensors to choose from, so nothing can be shown or edited here. Scheduled collection is also currently blocked by the server until Sensor poll execution is admitted.',
  evidence: [
    'Choosing a Sensor needs a Sensor list from the server, which is not available yet.',
    'Scheduled polling on Sensors is blocked by the server in this release.',
    'Discovery and candidate review on the other tabs are not affected.',
  ],
  technicalCode: RECURRING_COLLECTION_EXECUTION.code,
} as const;
