/**
 * Customer-facing view model for alert policy authoring and governed lifecycle (Platform_09 UI-059
 * Policies tab, Platform_22 §6 DRAFT -> BACKTEST -> SHADOW -> ACTIVE -> RETIRED).
 * Pure functions: labels, lifecycle steps and evidence gates as AlertPolicyService enforces them,
 * form draft <-> AlertPolicyDefinitionV1, local checks that mirror AlertPolicyValidator, and mapping
 * of the validator's field/path errors onto form fields. Core stays authoritative for every rule.
 */

import type { CoreFailure } from './core-api-http.js';
import { codeLabel } from './customer-labels.js';
import { isUuid } from './metric-observations.js';
import {
  CADENCE_MODES,
  COMPARISON_FIELDS,
  COMPARISON_OPERATORS,
  JAVA_INT_MAX,
  ON_FALSE_ACTIONS,
  ON_UNKNOWN_ACTIONS,
  POLICY_NAME_MAX,
  POLICY_SCHEMA_VERSION,
  RANGE_OPERATORS,
  SCOPE_KINDS,
  SEVERITIES,
  SUBJECT_SELECTOR_FIELDS,
  THRESHOLD_EXPR_FIELDS,
  THRESHOLD_KINDS,
  type AlertPolicyDefinition,
  type AlertPolicyVersion,
  type PolicyLifecycleState,
  type ThresholdExpr,
} from './alert-policy-client.js';
import type { CustomerFailure } from './provisioning-vm.js';

// Labels -----------------------------------------------------------------------------------------

const table = (t: Readonly<Record<string, string>>) => (code: string | null | undefined): string =>
  code && Object.prototype.hasOwnProperty.call(t, code) ? t[code] : codeLabel(code);

export const lifecycleLabel = table({
  DRAFT: 'Draft',
  BACKTEST: 'Backtest',
  SHADOW: 'Shadow (observe only)',
  ACTIVE: 'Active (generates alerts)',
  RETIRED: 'Retired',
});
export const scopeKindLabel = table({
  TENANT: 'Whole tenant', REGION: 'Region', SITE: 'Site', GROUP: 'Group', SERVICE: 'Service', ENTITY: 'Single entity',
});
export const severityLabel = table({ INFO: 'Info', WARNING: 'Warning', MINOR: 'Minor', MAJOR: 'Major', CRITICAL: 'Critical' });
export const onFalseLabel = table({ NO_FIRE: 'Do not raise an alert', CLEAR: 'Clear an open alert' });
export const onUnknownLabel = table({ NO_FIRE: 'Do not raise an alert', PRESERVE_ACTIVE: 'Keep an open alert as it is' });
export const cadenceModeLabel = table({ FIXED_INTERVAL: 'On a fixed interval', ON_EVIDENCE: 'When new evidence arrives' });
export const operatorLabel = table({
  GT: 'greater than', GE: 'greater than or equal to', LT: 'less than', LE: 'less than or equal to',
  EQ: 'equal to', NE: 'not equal to', INSIDE: 'inside the range', OUTSIDE: 'outside the range',
});
export const conditionKindLabel = table({
  STATIC: 'Threshold', DURATION: 'Holds for a duration', CONSECUTIVE: 'Consecutive evaluations', RATE: 'Rate of change',
  BASELINE: 'Baseline deviation', MISSING: 'Missing data', COMPOSITE: 'Combined conditions', GROUP: 'Group of members',
  DEPENDENCY: 'Dependency state', BUSINESS_TIME: 'Business-time window',
});

// Lifecycle --------------------------------------------------------------------------------------

export const LIFECYCLE_STEPS: readonly PolicyLifecycleState[] = ['DRAFT', 'BACKTEST', 'SHADOW', 'ACTIVE'];

export interface LifecycleStep {
  readonly state: PolicyLifecycleState;
  readonly label: string;
  readonly status: 'complete' | 'current' | 'upcoming';
}

export function lifecycleSteps(current: PolicyLifecycleState): readonly LifecycleStep[] {
  const index = LIFECYCLE_STEPS.indexOf(current);
  return LIFECYCLE_STEPS.map((state, i) => ({
    state,
    label: lifecycleLabel(state),
    status: current === 'RETIRED' ? 'upcoming' : i < index ? 'complete' : i === index ? 'current' : 'upcoming',
  }));
}

export type TransitionKind = 'start-backtest' | 'start-shadow' | 'activate' | 'retire';

export interface TransitionOption {
  readonly kind: TransitionKind;
  readonly toState: PolicyLifecycleState;
  readonly label: string;
  /** Evidence reference the operator must enter for this step, sent as evidenceRef. */
  readonly evidenceInput: 'backtest' | 'shadow' | null;
  /** Privileged steps need an explicit confirmation with a reason. */
  readonly confirm: boolean;
  readonly description: string;
}

const START_BACKTEST: TransitionOption = {
  kind: 'start-backtest', toState: 'BACKTEST', label: 'Record backtest', evidenceInput: 'backtest', confirm: false,
  description: 'Records the backtest evidence for this version. The policy still does not raise customer alerts.',
};
const START_SHADOW: TransitionOption = {
  kind: 'start-shadow', toState: 'SHADOW', label: 'Move to shadow', evidenceInput: 'shadow', confirm: false,
  description: 'Records the shadow-run evidence for this version. In shadow the policy is observed only and does not raise customer alerts.',
};
const ACTIVATE: TransitionOption = {
  kind: 'activate', toState: 'ACTIVE', label: 'Activate', evidenceInput: null, confirm: true,
  description: 'The policy starts raising, updating and resolving customer alerts. Activation needs recorded backtest and shadow evidence on this version.',
};
const RETIRE: TransitionOption = {
  kind: 'retire', toState: 'RETIRED', label: 'Retire', evidenceInput: null, confirm: true,
  description: 'The policy stops being used. A retired policy cannot be moved back to another stage from this screen.',
};

/** Next steps AlertPolicyService.advanceLifecycle accepts from each state (re-recording a stage is not offered). */
export function transitionOptions(current: PolicyLifecycleState): readonly TransitionOption[] {
  switch (current) {
    case 'DRAFT': return [START_BACKTEST, RETIRE];
    case 'BACKTEST': return [START_SHADOW, RETIRE];
    case 'SHADOW': return [ACTIVATE, RETIRE];
    case 'ACTIVE': return [RETIRE];
    default: return [];
  }
}

export interface EvidenceGate {
  readonly satisfied: boolean;
  readonly backtestRef: string | null;
  readonly shadowRef: string | null;
  readonly missing: readonly ('backtest' | 'shadow')[];
}

const present = (value: string | null | undefined): value is string => typeof value === 'string' && value.trim().length > 0;

/** Evidence recorded on the version a step will advance; Core re-checks this and answers EVIDENCE_REQUIRED. */
export function evidenceGate(option: TransitionOption, version: AlertPolicyVersion | null): EvidenceGate {
  const backtestRef = version && present(version.backtestRef) ? version.backtestRef : null;
  const shadowRef = version && present(version.shadowRef) ? version.shadowRef : null;
  const missing: ('backtest' | 'shadow')[] = [];
  if (option.toState === 'SHADOW' && !backtestRef) missing.push('backtest');
  if (option.toState === 'ACTIVE') {
    if (!backtestRef) missing.push('backtest');
    if (!shadowRef) missing.push('shadow');
  }
  return { satisfied: missing.length === 0, backtestRef, shadowRef, missing };
}

export const REASON_MAX = 1000;

export interface TransitionDraft {
  readonly evidenceRef: string;
  readonly reason: string;
  readonly acknowledged: boolean;
}

export function transitionIssues(option: TransitionOption, draft: TransitionDraft, gate: EvidenceGate): Partial<Record<'evidenceRef' | 'reason' | 'acknowledged' | 'gate', string>> {
  const issues: Partial<Record<'evidenceRef' | 'reason' | 'acknowledged' | 'gate', string>> = {};
  if (!gate.satisfied) {
    issues.gate = gate.missing.includes('backtest') && gate.missing.includes('shadow')
      ? 'This version has no recorded backtest or shadow evidence.'
      : gate.missing.includes('backtest') ? 'This version has no recorded backtest evidence.' : 'This version has no recorded shadow evidence.';
  }
  if (option.evidenceInput && draft.evidenceRef.trim().length === 0) {
    issues.evidenceRef = option.evidenceInput === 'backtest' ? 'Enter the backtest evidence reference.' : 'Enter the shadow-run evidence reference.';
  }
  if (option.confirm) {
    if (draft.reason.trim().length === 0) issues.reason = 'Enter a reason for this change.';
    else if (draft.reason.length > REASON_MAX) issues.reason = `Keep the reason to ${REASON_MAX} characters or fewer.`;
    if (!draft.acknowledged) {
      issues.acknowledged = option.toState === 'ACTIVE'
        ? 'Confirm that this policy will start raising customer alerts.'
        : 'Confirm that this policy will be retired.';
    }
  }
  return issues;
}

// Failure wording --------------------------------------------------------------------------------

export const STALE_POLICY_MESSAGE = 'This policy changed since you opened it. Nothing was applied. The latest version has been reloaded; review it and try again.';

export type PolicyAction = 'read' | 'create' | 'version' | 'validate' | 'advance' | 'evaluate';

export function policyFailure(failure: CoreFailure, action: PolicyAction): CustomerFailure {
  const nothing = action === 'read' || action === 'validate' ? '' : ' Nothing was applied.';
  switch (failure.kind) {
    case 'stale':
      return { state: 'stale', title: 'Policy changed', message: STALE_POLICY_MESSAGE, action: 'reload' };
    case 'validation':
      if (failure.code === 'EVIDENCE_REQUIRED') {
        return {
          state: 'error', title: 'Evidence required',
          message: `The Core refused this step because the required backtest or shadow evidence is not recorded on this version.${nothing}`,
          action: 'none',
        };
      }
      if (failure.code === 'NESTED_GROUP_NOT_SUPPORTED_V1') {
        return { state: 'error', title: 'Nested groups are not supported', message: `A group condition cannot contain another group condition in this policy format.${nothing}`, action: 'none' };
      }
      return {
        state: 'error',
        title: action === 'validate' ? 'This version is not valid' : 'Check the policy details',
        message: Object.keys(failure.fieldErrors).length > 0
          ? `The Core rejected some values. They are marked below.${nothing}`
          : `The Core rejected this request.${nothing}`,
        action: 'none',
      };
    case 'invalid-input':
      return { state: 'error', title: 'Check the policy details', message: `Some values are missing or invalid.${nothing}`, action: 'none' };
    case 'rejected':
      if (failure.code === 'INVALID_TRANSITION') {
        return action === 'evaluate'
          ? { state: 'error', title: 'Policy is not active', message: 'Only an active policy can be evaluated. Nothing was evaluated.', action: 'reload' }
          : { state: 'error', title: 'Step not allowed', message: `The policy is not in a stage that allows this step.${nothing} Reload to see its current stage.`, action: 'reload' };
      }
      return { state: 'error', title: 'Request refused', message: `The Core refused this request.${nothing}`, action: 'reload' };
    case 'not-found':
      return action === 'read'
        ? { state: 'not-found', title: 'Policy not found', message: 'This policy does not exist for your tenant, or your role does not allow you to see it.', action: 'none' }
        : { state: 'permission-restricted', title: 'Not permitted here', message: `Your account may not be permitted to change alert policies, or this action is not enabled on this Core.${nothing}`, action: 'none' };
    case 'forbidden':
      return { state: 'permission-restricted', title: 'Not permitted', message: `Your role does not allow this.${nothing}`, action: 'none' };
    case 'unauthenticated':
      return { state: 'permission-restricted', title: 'Your session has ended', message: `Sign in again to continue.${nothing}`, action: 'none' };
    case 'unavailable':
      return { state: 'source-unavailable', title: 'The Core could not be reached', message: `Try again shortly.${nothing === '' ? '' : ' The request may not have been applied; reload before retrying.'}`, action: 'retry' };
    default:
      return { state: 'error', title: 'Unexpected response', message: `The Core answered in a way this screen does not understand.${action === 'read' ? '' : ' Reload before retrying.'}`, action: 'retry' };
  }
}

// Form draft -------------------------------------------------------------------------------------

export const CONDITION_MODES = ['STATIC', 'RATE', 'MISSING', 'ADVANCED'] as const;
export type ConditionMode = (typeof CONDITION_MODES)[number];
export const CONDITION_WRAPPERS = ['NONE', 'DURATION', 'CONSECUTIVE'] as const;
export type ConditionWrapper = (typeof CONDITION_WRAPPERS)[number];

export interface PolicyFormDraft {
  readonly name: string;
  readonly scopeKind: string;
  readonly scopeId: string;
  readonly metricRef: string;
  readonly monitorRef: string;
  readonly includeDescendants: boolean;
  readonly evidenceClass: string;
  readonly evidenceContractRef: string;
  readonly onTrue: string;
  readonly onFalse: string;
  readonly onUnknown: string;
  readonly cadenceMode: string;
  readonly intervalSeconds: string;
  readonly maxStalenessSeconds: string;
  /** POC WP-F1: preserve-only (not editable here); '' means absent. */
  readonly recoveryStabilityCount?: string;
  readonly conditionMode: ConditionMode;
  readonly wrapper: ConditionWrapper;
  readonly wrapperExprId: string;
  readonly durationSeconds: string;
  readonly unknownBehavior: string;
  readonly unknownGraceSeconds: string;
  readonly requiredTrueCount: string;
  readonly exprId: string;
  readonly inputRef: string;
  readonly operator: string;
  readonly threshold: string;
  readonly thresholdHigh: string;
  readonly lowerInclusive: boolean;
  readonly upperInclusive: boolean;
  readonly unit: string;
  readonly minimumIntervalSeconds: string;
  readonly expectedCadenceSeconds: string;
  readonly freshnessDeadlineSeconds: string;
  readonly rootConditionJson: string;
  readonly recoveryConditionJson: string;
}

export type PolicyFormField = keyof PolicyFormDraft | 'form';

export const EMPTY_POLICY_DRAFT: PolicyFormDraft = {
  name: '', scopeKind: 'TENANT', scopeId: '', metricRef: '', monitorRef: '', includeDescendants: false,
  evidenceClass: '', evidenceContractRef: '',
  onTrue: 'WARNING', onFalse: 'CLEAR', onUnknown: 'PRESERVE_ACTIVE',
  cadenceMode: 'FIXED_INTERVAL', intervalSeconds: '60', maxStalenessSeconds: '300',
  conditionMode: 'STATIC', wrapper: 'NONE', wrapperExprId: 'hold', durationSeconds: '', unknownBehavior: 'PAUSE', unknownGraceSeconds: '0',
  requiredTrueCount: '', exprId: 'condition', inputRef: '', operator: 'GT', threshold: '', thresholdHigh: '',
  lowerInclusive: true, upperInclusive: true, unit: '', minimumIntervalSeconds: '', expectedCadenceSeconds: '', freshnessDeadlineSeconds: '',
  rootConditionJson: '', recoveryConditionJson: '',
};

const INT_PATTERN = /^-?[0-9]+$/;

function intOf(text: string): number | null {
  const t = text.trim();
  if (!INT_PATTERN.test(t)) return null;
  const n = Number(t);
  return Number.isSafeInteger(n) && Math.abs(n) <= JAVA_INT_MAX ? n : null;
}

function numOf(text: string): number | null {
  const t = text.trim();
  if (t.length === 0) return null;
  const n = Number(t);
  return Number.isFinite(n) ? n : null;
}

const blankToNull = (text: string): string | null => (text.trim().length === 0 ? null : text.trim());

/** Unknown keys in a condition tree; Core's typed records would otherwise drop or reject them. */
export function conditionKeyIssues(raw: unknown, path: string): string[] {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return [`${path} must be a JSON object`];
  const issues: string[] = [];
  const node = raw as Record<string, unknown>;
  for (const key of Object.keys(node)) {
    if (!THRESHOLD_EXPR_FIELDS.has(key)) issues.push(`${path}: "${key}" is not a condition field`);
  }
  if (typeof node.kind !== 'string' || !(THRESHOLD_KINDS as readonly string[]).includes(node.kind)) {
    issues.push(`${path}.kind must be one of ${THRESHOLD_KINDS.join(', ')}`);
  }
  for (const cmp of ['fire', 'clear', 'comparison']) {
    const value = node[cmp];
    if (value == null) continue;
    if (typeof value !== 'object' || Array.isArray(value)) {
      issues.push(`${path}.${cmp} must be a JSON object`);
      continue;
    }
    for (const key of Object.keys(value)) if (!COMPARISON_FIELDS.has(key)) issues.push(`${path}.${cmp}: "${key}" is not a comparison field`);
  }
  if (node.member_selector != null) {
    if (typeof node.member_selector !== 'object' || Array.isArray(node.member_selector)) issues.push(`${path}.member_selector must be a JSON object`);
    else for (const key of Object.keys(node.member_selector)) if (!SUBJECT_SELECTOR_FIELDS.has(key)) issues.push(`${path}.member_selector: "${key}" is not a selector field`);
  }
  if (node.child != null) issues.push(...conditionKeyIssues(node.child, `${path}.child`));
  if (node.children != null) {
    if (!Array.isArray(node.children)) issues.push(`${path}.children must be a JSON array`);
    else node.children.forEach((c, i) => issues.push(...conditionKeyIssues(c, `${path}.children[${i}]`)));
  }
  return issues;
}

function parseConditionJson(text: string): { value: ThresholdExpr | null; issue: string | null } {
  try {
    const value: unknown = JSON.parse(text);
    if (!value || typeof value !== 'object' || Array.isArray(value)) return { value: null, issue: 'Enter the condition as a JSON object.' };
    return { value: value as ThresholdExpr, issue: null };
  } catch {
    return { value: null, issue: 'This is not valid JSON.' };
  }
}

/** Local checks that mirror AlertPolicyValidator, keyed by form field. Core re-validates everything. */
export function policyFormIssues(draft: PolicyFormDraft, options: { readonly requireName: boolean }): Partial<Record<PolicyFormField, string>> {
  const issues: Partial<Record<PolicyFormField, string>> = {};
  const name = draft.name.trim();
  if (options.requireName && (name.length === 0 || name.length > POLICY_NAME_MAX)) issues.name = `Enter a name of 1 to ${POLICY_NAME_MAX} characters.`;
  if (!(SCOPE_KINDS as readonly string[]).includes(draft.scopeKind)) issues.scopeKind = 'Choose a scope type.';
  else if (draft.scopeKind === 'TENANT') {
    if (draft.scopeId.trim().length > 0) issues.scopeId = 'Leave the scope ID empty for a whole-tenant policy.';
  } else if (!isUuid(draft.scopeId.trim())) issues.scopeId = `Enter the ${scopeKindLabel(draft.scopeKind).toLowerCase()} ID (a UUID).`;
  if (draft.evidenceClass.trim().length === 0) issues.evidenceClass = 'Enter the evidence class.';
  if (draft.evidenceContractRef.trim().length === 0) issues.evidenceContractRef = 'Enter the evidence contract reference.';
  if (!(SEVERITIES as readonly string[]).includes(draft.onTrue)) issues.onTrue = 'Choose a severity.';
  if (!(ON_FALSE_ACTIONS as readonly string[]).includes(draft.onFalse)) issues.onFalse = 'Choose what happens when the condition is false.';
  if (!(ON_UNKNOWN_ACTIONS as readonly string[]).includes(draft.onUnknown)) issues.onUnknown = 'Choose what happens when evidence is unknown.';
  if (!(CADENCE_MODES as readonly string[]).includes(draft.cadenceMode)) issues.cadenceMode = 'Choose when the policy is evaluated.';
  else if (draft.cadenceMode === 'FIXED_INTERVAL') {
    const n = intOf(draft.intervalSeconds);
    if (n === null || n <= 0) issues.intervalSeconds = 'Enter an interval in whole seconds greater than 0.';
  } else if (draft.intervalSeconds.trim().length > 0) issues.intervalSeconds = 'Leave the interval empty when evaluating on new evidence.';
  const staleness = intOf(draft.maxStalenessSeconds);
  if (staleness === null || staleness <= 0) issues.maxStalenessSeconds = 'Enter a maximum evidence age in whole seconds greater than 0.';

  if (draft.conditionMode === 'ADVANCED') {
    if (draft.rootConditionJson.trim().length === 0) issues.rootConditionJson = 'Enter the condition JSON.';
    else {
      const parsed = parseConditionJson(draft.rootConditionJson);
      const keyIssues = parsed.value ? conditionKeyIssues(parsed.value, 'root_condition') : [];
      if (parsed.issue) issues.rootConditionJson = parsed.issue;
      else if (keyIssues.length > 0) issues.rootConditionJson = keyIssues.slice(0, 3).join('; ');
    }
  } else {
    if (draft.wrapper !== 'NONE') {
      if (draft.wrapperExprId.trim().length === 0) issues.wrapperExprId = 'Enter an ID for the outer condition.';
      else if (draft.wrapperExprId.trim() === draft.exprId.trim()) issues.wrapperExprId = 'The outer and inner condition IDs must differ.';
      if (draft.wrapper === 'DURATION') {
        const d = intOf(draft.durationSeconds);
        if (d === null || d <= 0) issues.durationSeconds = 'Enter a duration in whole seconds greater than 0.';
        const g = intOf(draft.unknownGraceSeconds);
        if (draft.unknownBehavior === 'RESET') {
          if (g !== 0) issues.unknownGraceSeconds = 'With "Restart the timer", the grace period must be 0.';
        } else if (draft.unknownBehavior === 'PAUSE') {
          if (g === null || g < 0) issues.unknownGraceSeconds = 'Enter a grace period in whole seconds (0 or more).';
        } else issues.unknownBehavior = 'Choose what happens when evidence is unknown.';
      } else {
        const c = intOf(draft.requiredTrueCount);
        if (c === null || c < 1) issues.requiredTrueCount = 'Enter how many consecutive evaluations (1 or more).';
        if (draft.unknownBehavior !== 'RESET' && draft.unknownBehavior !== 'SKIP') issues.unknownBehavior = 'Choose what happens when evidence is unknown.';
      }
    }
    if (draft.exprId.trim().length === 0) issues.exprId = 'Enter an ID for the condition.';
    if (draft.inputRef.trim().length === 0) issues.inputRef = 'Enter the metric or signal the condition reads.';
    if (draft.conditionMode === 'STATIC' || draft.conditionMode === 'RATE') {
      const range = (RANGE_OPERATORS as readonly string[]).includes(draft.operator);
      if (!(COMPARISON_OPERATORS as readonly string[]).includes(draft.operator)) issues.operator = 'Choose a comparison.';
      else if (range && draft.conditionMode === 'RATE') issues.operator = 'Range comparisons are not supported for a rate of change.';
      const low = numOf(draft.threshold);
      if (low === null) issues.threshold = 'Enter a number.';
      if (range && draft.conditionMode === 'STATIC') {
        const high = numOf(draft.thresholdHigh);
        if (high === null) issues.thresholdHigh = 'Enter the upper bound.';
        else if (low !== null && low >= high) issues.thresholdHigh = 'The upper bound must be greater than the lower bound.';
      }
    }
    if (draft.conditionMode === 'RATE') {
      const m = intOf(draft.minimumIntervalSeconds);
      if (m === null || m <= 0) issues.minimumIntervalSeconds = 'Enter a minimum interval in whole seconds greater than 0.';
    }
    if (draft.conditionMode === 'MISSING') {
      const e = intOf(draft.expectedCadenceSeconds);
      if (e === null || e <= 0) issues.expectedCadenceSeconds = 'Enter the expected reporting interval in whole seconds greater than 0.';
      const f = intOf(draft.freshnessDeadlineSeconds);
      if (f === null || f <= 0) issues.freshnessDeadlineSeconds = 'Enter the freshness deadline in whole seconds greater than 0.';
    }
  }
  if (draft.recoveryConditionJson.trim().length > 0) {
    const parsed = parseConditionJson(draft.recoveryConditionJson);
    const keyIssues = parsed.value ? conditionKeyIssues(parsed.value, 'recovery_condition') : [];
    if (parsed.issue) issues.recoveryConditionJson = parsed.issue;
    else if (keyIssues.length > 0) issues.recoveryConditionJson = keyIssues.slice(0, 3).join('; ');
  }
  return issues;
}

function innerExpr(draft: PolicyFormDraft): ThresholdExpr {
  const base = { expr_id: draft.exprId.trim(), kind: draft.conditionMode, input_ref: draft.inputRef.trim() };
  const unit = blankToNull(draft.unit);
  if (draft.conditionMode === 'MISSING') {
    return { ...base, expected_cadence_seconds: intOf(draft.expectedCadenceSeconds), freshness_deadline_seconds: intOf(draft.freshnessDeadlineSeconds) };
  }
  const range = (RANGE_OPERATORS as readonly string[]).includes(draft.operator);
  const comparison: Record<string, unknown> = { operator: draft.operator, threshold: numOf(draft.threshold) };
  if (range) {
    comparison.threshold_high = numOf(draft.thresholdHigh);
    comparison.lower_inclusive = draft.lowerInclusive;
    comparison.upper_inclusive = draft.upperInclusive;
  }
  if (unit) comparison.unit = unit;
  if (draft.conditionMode === 'RATE') {
    return { ...base, comparison, minimum_interval_seconds: intOf(draft.minimumIntervalSeconds) };
  }
  return { ...base, fire: comparison };
}

export function rootConditionFromDraft(draft: PolicyFormDraft): ThresholdExpr {
  if (draft.conditionMode === 'ADVANCED') return parseConditionJson(draft.rootConditionJson).value ?? {};
  const inner = innerExpr(draft);
  if (draft.wrapper === 'DURATION') {
    return {
      expr_id: draft.wrapperExprId.trim(), kind: 'DURATION', child: inner, duration_seconds: intOf(draft.durationSeconds),
      unknown_behavior: draft.unknownBehavior, unknown_grace_seconds: intOf(draft.unknownGraceSeconds),
    };
  }
  if (draft.wrapper === 'CONSECUTIVE') {
    return { expr_id: draft.wrapperExprId.trim(), kind: 'CONSECUTIVE', child: inner, required_true_count: intOf(draft.requiredTrueCount), unknown_behavior: draft.unknownBehavior };
  }
  return inner;
}

/** AlertPolicyDefinitionV1 exactly as the Java record expects it (snake_case, schema 1.0). */
export function definitionFromDraft(draft: PolicyFormDraft): AlertPolicyDefinition {
  const recovery = draft.recoveryConditionJson.trim().length > 0 ? parseConditionJson(draft.recoveryConditionJson).value : null;
  return {
    schema_version: POLICY_SCHEMA_VERSION,
    subject_selector: {
      scope_kind: draft.scopeKind,
      scope_id: draft.scopeKind === 'TENANT' ? null : blankToNull(draft.scopeId),
      metric_ref: blankToNull(draft.metricRef),
      monitor_ref: blankToNull(draft.monitorRef),
      include_descendants: draft.includeDescendants,
    },
    evidence_class: draft.evidenceClass.trim(),
    root_condition: rootConditionFromDraft(draft),
    recovery_condition: recovery,
    severity_mapping: { on_true: draft.onTrue, on_false: draft.onFalse, on_unknown: draft.onUnknown },
    evaluation_cadence: {
      mode: draft.cadenceMode,
      interval_seconds: draft.cadenceMode === 'FIXED_INTERVAL' ? intOf(draft.intervalSeconds) : null,
      max_staleness_seconds: intOf(draft.maxStalenessSeconds),
      ...(intOf(draft.recoveryStabilityCount ?? '') !== null
        ? { recovery_stability_count: intOf(draft.recoveryStabilityCount ?? '') as number } : {}),
    },
    evidence_contract_ref: draft.evidenceContractRef.trim(),
    metadata: null,
  };
}

const str = (v: unknown): string => (v == null ? '' : String(v));
const BUILDER_KEYS: Readonly<Record<string, readonly string[]>> = {
  STATIC: ['expr_id', 'kind', 'input_ref', 'fire'],
  RATE: ['expr_id', 'kind', 'input_ref', 'comparison', 'minimum_interval_seconds'],
  MISSING: ['expr_id', 'kind', 'input_ref', 'expected_cadence_seconds', 'freshness_deadline_seconds'],
  DURATION: ['expr_id', 'kind', 'child', 'duration_seconds', 'unknown_behavior', 'unknown_grace_seconds'],
  CONSECUTIVE: ['expr_id', 'kind', 'child', 'required_true_count', 'unknown_behavior'],
};

function fitsBuilder(node: ThresholdExpr): boolean {
  const kind = typeof node.kind === 'string' ? node.kind : '';
  const allowed = BUILDER_KEYS[kind];
  if (!allowed) return false;
  return Object.entries(node).every(([k, v]) => v == null || allowed.includes(k));
}

/** Pre-fills the form from a persisted version; conditions the guided builder cannot show stay as JSON. */
export function draftFromDefinition(definition: AlertPolicyDefinition, name = ''): PolicyFormDraft {
  const d = definition;
  const base: PolicyFormDraft = {
    ...EMPTY_POLICY_DRAFT,
    name,
    scopeKind: d.subject_selector.scope_kind,
    scopeId: d.subject_selector.scope_id ?? '',
    metricRef: d.subject_selector.metric_ref ?? '',
    monitorRef: d.subject_selector.monitor_ref ?? '',
    includeDescendants: d.subject_selector.include_descendants,
    evidenceClass: d.evidence_class,
    evidenceContractRef: d.evidence_contract_ref,
    onTrue: d.severity_mapping.on_true,
    onFalse: d.severity_mapping.on_false,
    onUnknown: d.severity_mapping.on_unknown,
    cadenceMode: d.evaluation_cadence.mode,
    intervalSeconds: str(d.evaluation_cadence.interval_seconds),
    maxStalenessSeconds: str(d.evaluation_cadence.max_staleness_seconds),
    recoveryStabilityCount: str(d.evaluation_cadence.recovery_stability_count),
    recoveryConditionJson: d.recovery_condition ? JSON.stringify(d.recovery_condition, null, 2) : '',
  };
  const root = d.root_condition;
  const advanced = { ...base, conditionMode: 'ADVANCED' as const, rootConditionJson: JSON.stringify(root, null, 2) };
  if (!fitsBuilder(root)) return advanced;
  let wrapperPart: Partial<PolicyFormDraft> = { wrapper: 'NONE' };
  let inner = root;
  if (root.kind === 'DURATION' || root.kind === 'CONSECUTIVE') {
    const child = root.child;
    if (!child || typeof child !== 'object' || Array.isArray(child)) return advanced;
    inner = child as ThresholdExpr;
    if (inner.kind === 'DURATION' || inner.kind === 'CONSECUTIVE' || !fitsBuilder(inner)) return advanced;
    wrapperPart = {
      wrapper: root.kind as ConditionWrapper, wrapperExprId: str(root.expr_id), unknownBehavior: str(root.unknown_behavior),
      durationSeconds: str(root.duration_seconds), unknownGraceSeconds: root.kind === 'DURATION' ? str(root.unknown_grace_seconds) : EMPTY_POLICY_DRAFT.unknownGraceSeconds,
      requiredTrueCount: str(root.required_true_count),
    };
  }
  const cmpRaw = inner.kind === 'RATE' ? inner.comparison : inner.fire;
  const cmp = cmpRaw && typeof cmpRaw === 'object' && !Array.isArray(cmpRaw) ? cmpRaw as Record<string, unknown> : {};
  if (Object.keys(cmp).some((k) => !COMPARISON_FIELDS.has(k))) return advanced;
  return {
    ...base,
    ...wrapperPart,
    conditionMode: inner.kind as ConditionMode,
    exprId: str(inner.expr_id),
    inputRef: str(inner.input_ref),
    operator: inner.kind === 'MISSING' ? EMPTY_POLICY_DRAFT.operator : str(cmp.operator),
    threshold: str(cmp.threshold),
    thresholdHigh: str(cmp.threshold_high),
    lowerInclusive: cmp.lower_inclusive !== false,
    upperInclusive: cmp.upper_inclusive !== false,
    unit: str(cmp.unit),
    minimumIntervalSeconds: str(inner.minimum_interval_seconds),
    expectedCadenceSeconds: str(inner.expected_cadence_seconds),
    freshnessDeadlineSeconds: str(inner.freshness_deadline_seconds),
  };
}

// Server field errors ----------------------------------------------------------------------------

const TOP_LEVEL_PATHS: Readonly<Record<string, PolicyFormField>> = {
  evidence_class: 'evidenceClass',
  evidence_contract_ref: 'evidenceContractRef',
  subject_selector: 'scopeKind',
  'subject_selector.scope_kind': 'scopeKind',
  'subject_selector.scope_id': 'scopeId',
  severity_mapping: 'onTrue',
  'severity_mapping.on_true': 'onTrue',
  'severity_mapping.on_false': 'onFalse',
  'severity_mapping.on_unknown': 'onUnknown',
  evaluation_cadence: 'cadenceMode',
  'evaluation_cadence.mode': 'cadenceMode',
  'evaluation_cadence.interval_seconds': 'intervalSeconds',
  'evaluation_cadence.max_staleness_seconds': 'maxStalenessSeconds',
};

const WRAPPER_SUFFIX: Readonly<Record<string, PolicyFormField>> = {
  expr_id: 'wrapperExprId', kind: 'wrapper', duration_seconds: 'durationSeconds', unknown_behavior: 'unknownBehavior',
  unknown_grace_seconds: 'unknownGraceSeconds', required_true_count: 'requiredTrueCount', child: 'exprId',
};

const INNER_SUFFIX: Readonly<Record<string, PolicyFormField>> = {
  expr_id: 'exprId', kind: 'conditionMode', input_ref: 'inputRef',
  fire: 'operator', 'fire.operator': 'operator', 'fire.threshold': 'threshold', 'fire.threshold_high': 'thresholdHigh',
  comparison: 'operator', 'comparison.operator': 'operator', 'comparison.threshold': 'threshold', 'comparison.threshold_high': 'thresholdHigh',
  minimum_interval_seconds: 'minimumIntervalSeconds', expected_cadence_seconds: 'expectedCadenceSeconds',
  freshness_deadline_seconds: 'freshnessDeadlineSeconds',
};

/** Maps one AlertPolicyValidator field/path onto the form field that produced it. */
export function formFieldForPath(path: string, draft: Pick<PolicyFormDraft, 'conditionMode' | 'wrapper'>): PolicyFormField {
  if (Object.prototype.hasOwnProperty.call(TOP_LEVEL_PATHS, path)) return TOP_LEVEL_PATHS[path];
  if (path === 'recovery_condition' || path.startsWith('recovery_condition.')) return 'recoveryConditionJson';
  if (path === 'root_condition' || path.startsWith('root_condition.')) {
    if (draft.conditionMode === 'ADVANCED') return 'rootConditionJson';
    const rest = path === 'root_condition' ? '' : path.slice('root_condition.'.length);
    if (rest === '') return 'exprId';
    if (draft.wrapper !== 'NONE') {
      if (rest.startsWith('child.')) return INNER_SUFFIX[rest.slice('child.'.length)] ?? 'form';
      return WRAPPER_SUFFIX[rest] ?? 'form';
    }
    return INNER_SUFFIX[rest] ?? 'form';
  }
  return 'form';
}

const DESCRIPTIVE_PATHS = new Set<PolicyFormField>(['rootConditionJson', 'recoveryConditionJson', 'form']);

/** Groups server field errors per form field; JSON and unmatched paths keep their path so the user can find them. */
export function formIssuesFromServer(
  fieldErrors: Readonly<Record<string, string>>,
  draft: Pick<PolicyFormDraft, 'conditionMode' | 'wrapper'>,
): Partial<Record<PolicyFormField, string>> {
  const grouped: Partial<Record<PolicyFormField, string[]>> = {};
  for (const [path, message] of Object.entries(fieldErrors)) {
    const field = formFieldForPath(path, draft);
    const text = DESCRIPTIVE_PATHS.has(field) ? `${path}: ${message}` : message;
    (grouped[field] ??= []).push(text);
  }
  const out: Partial<Record<PolicyFormField, string>> = {};
  for (const [field, messages] of Object.entries(grouped) as [PolicyFormField, string[]][]) {
    out[field] = `Rejected by the Core: ${messages.join('; ')}`;
  }
  return out;
}

/** Field errors from validating a persisted version, listed by readable path. */
export function versionIssueList(fieldErrors: Readonly<Record<string, string>>): readonly { path: string; message: string }[] {
  return Object.entries(fieldErrors).map(([path, message]) => ({ path, message }));
}

// Definition summary -----------------------------------------------------------------------------

export function scopeSummary(selector: AlertPolicyDefinition['subject_selector']): string {
  if (selector.scope_kind === 'TENANT') return 'Whole tenant';
  const base = `${scopeKindLabel(selector.scope_kind)} ${selector.scope_id ?? '(no ID)'}`;
  return selector.include_descendants ? `${base}, including everything below it` : base;
}

export function cadenceSummary(cadence: AlertPolicyDefinition['evaluation_cadence']): string {
  const when = cadence.mode === 'FIXED_INTERVAL'
    ? `Every ${cadence.interval_seconds ?? '?'} s`
    : cadenceModeLabel(cadence.mode);
  return cadence.max_staleness_seconds != null
    ? `${when}; evidence older than ${cadence.max_staleness_seconds} s is treated as out of date`
    : when;
}

function comparisonText(raw: unknown): string {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return 'no comparison';
  const c = raw as Record<string, unknown>;
  const unit = typeof c.unit === 'string' && c.unit.length > 0 ? ` ${c.unit}` : '';
  if (c.operator === 'INSIDE' || c.operator === 'OUTSIDE') {
    return `${operatorLabel(str(c.operator))} ${str(c.threshold)}${c.lower_inclusive === false ? ' (exclusive)' : ''} to ${str(c.threshold_high)}${c.upper_inclusive === false ? ' (exclusive)' : ''}${unit}`;
  }
  return `${operatorLabel(str(c.operator))} ${str(c.threshold)}${unit}`;
}

/** One readable line for a condition node; children are rendered by the caller. */
export function conditionLine(node: ThresholdExpr): string {
  const kind = str(node.kind);
  const input = node.input_ref ? `"${str(node.input_ref)}"` : '';
  switch (kind) {
    case 'STATIC': return `${input} is ${comparisonText(node.fire)}${node.clear ? `; clears when ${comparisonText(node.clear)}` : ''}`;
    case 'RATE': return `Rate of ${input} is ${comparisonText(node.comparison)} (minimum interval ${str(node.minimum_interval_seconds)} s)`;
    case 'MISSING': return `${input} has not reported within ${str(node.freshness_deadline_seconds)} s (expected every ${str(node.expected_cadence_seconds)} s)`;
    case 'DURATION': return `Holds for ${str(node.duration_seconds)} s (when unknown: ${node.unknown_behavior === 'RESET' ? 'restart the timer' : `pause, grace ${str(node.unknown_grace_seconds)} s`})`;
    case 'CONSECUTIVE': return `True for ${str(node.required_true_count)} consecutive evaluations (when unknown: ${node.unknown_behavior === 'SKIP' ? 'skip' : 'restart the count'})`;
    case 'COMPOSITE': return `${str(node.operator) === 'NOT' ? 'Not' : str(node.operator) === 'OR' ? 'Any of' : 'All of'} the following`;
    case 'GROUP': return `Group: ${codeLabel(str(node.aggregation))} of members qualify (minimum ${str(node.min_qualified_members)} members, window ${str(node.evaluation_window_seconds)} s)`;
    default: return conditionKindLabel(kind);
  }
}

/** DURATION/CONSECUTIVE anywhere in the tree; the reviewed Core build never fires these. */
export function usesTimeBasedCondition(node: ThresholdExpr | null | undefined): boolean {
  if (!node) return false;
  if (node.kind === 'DURATION' || node.kind === 'CONSECUTIVE') return true;
  return conditionChildren(node).some(usesTimeBasedCondition);
}

export const TIME_BASED_CAVEAT = 'This version uses a time-based condition (holds for a duration or consecutive evaluations). This Core build does not fire time-based conditions yet, so no raised alerts here does not mean the condition is false.';

export const ACTIVE_NEW_VERSION_BLOCKED = 'New versions cannot be created while the policy is active. In this Core build a new version of an active policy would go live immediately, without backtest or shadow. Retire this policy and create a new one instead.';

/** BACKTEST/SHADOW: creating a next version clears evidence refs while transitionOptions offers no re-record path. */
export const LIFECYCLE_NEW_VERSION_BLOCKED = 'A new version is not offered while this policy is in backtest or shadow. Creating one would clear backtest and shadow evidence on the new current version, and this screen does not offer a path to record that evidence again. Finish activation on the current version, or retire and create a new policy.';

export function conditionChildren(node: ThresholdExpr): readonly ThresholdExpr[] {
  const out: ThresholdExpr[] = [];
  if (node.child && typeof node.child === 'object' && !Array.isArray(node.child)) out.push(node.child as ThresholdExpr);
  if (Array.isArray(node.children)) {
    for (const c of node.children) if (c && typeof c === 'object' && !Array.isArray(c)) out.push(c as ThresholdExpr);
  }
  return out;
}
