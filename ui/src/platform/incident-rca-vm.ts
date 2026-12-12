/**
 * Customer-facing view model for incidents, RCA, topology and service impact (UI-056/057/058, UI-005).
 * Pure functions only. Core remains the authority for state, version and permission; the action
 * lists here are presentation hints and never grant access.
 * RCA output is evidence and hypothesis: no label here states a hypothesis as a confirmed cause.
 */

import type { CoreFailure } from './core-api-http.js';
import { codeLabel } from './customer-labels.js';
import { isUuid } from './metric-observations.js';
import type {
  DependencyEdgeRecord,
  IncidentAction,
  IncidentEventRecord,
  IncidentRecord,
  RcaRevisionRecord,
} from './incident-rca-client.js';

const lookup = (table: Readonly<Record<string, string>>, code: string | null | undefined): string =>
  code && Object.prototype.hasOwnProperty.call(table, code) ? table[code] : codeLabel(code);

const INCIDENT_STATE_LABELS: Readonly<Record<string, string>> = {
  OPEN: 'Open',
  ACKNOWLEDGED: 'Acknowledged',
  INVESTIGATING: 'Investigating',
  RESOLVED: 'Resolved',
  CLOSED: 'Closed',
};

const PRIORITY_LABELS: Readonly<Record<string, string>> = {
  P1: 'P1 (highest)',
  P2: 'P2',
  P3: 'P3',
  P4: 'P4 (lowest)',
};

const RCA_STATUS_LABELS: Readonly<Record<string, string>> = {
  PENDING: 'Not analysed yet',
  CONCLUDED: 'Likely cause found',
  INCONCLUSIVE: 'Inconclusive',
  PARTIAL_EVIDENCE: 'Partial evidence',
};

const OUTCOME_LABELS: Readonly<Record<string, string>> = {
  CONCLUDED: 'Likely cause found',
  INCONCLUSIVE: 'Inconclusive',
  PARTIAL_EVIDENCE: 'Partial evidence',
};

const OUTCOME_EXPLANATIONS: Readonly<Record<string, string>> = {
  CONCLUDED:
    'The evidence supports one likely cause and nothing collected contradicts it. It is still a hypothesis: confirm it before acting.',
  INCONCLUSIVE:
    'The evidence does not support a single cause. This is a valid result, not a failure: collector problems, missing signals or contradicting evidence prevent a conclusion.',
  PARTIAL_EVIDENCE:
    'Some expected evidence is missing, so the analysis is incomplete. Treat any likely cause as provisional.',
};

const CONFIDENCE_LABELS: Readonly<Record<string, string>> = {
  HIGH: 'High',
  MEDIUM: 'Medium',
  LOW: 'Low',
  UNKNOWN: 'Unknown',
};

const CAUSAL_ROLE_LABELS: Readonly<Record<string, string>> = {
  PRIMARY_CAUSE: 'Possible primary cause',
  CONTRIBUTING_CAUSE: 'Possible contributing cause',
  SYMPTOM: 'Likely a symptom of another fault',
  MONITORING_FAILURE: 'Possible monitoring problem, not a confirmed device fault',
};

const HYPOTHESIS_STATUS_LABELS: Readonly<Record<string, string>> = {
  ACCEPTED: 'Best supported by the evidence',
  ACTIVE: 'Still under consideration',
  INCONCLUSIVE: 'Inconclusive',
  REJECTED: 'Ruled out',
};

const REDUNDANCY_LABELS: Readonly<Record<string, string>> = {
  HEALTHY: 'Service healthy',
  COMPONENT_FAILURE_REDUNDANCY_HEALTHY: 'A component has a problem; redundancy is covering it, so the service is not affected',
  COMPONENT_FAILURE_REDUNDANCY_DEGRADED: 'A component has a problem and redundancy is reduced; the service is still running',
  FAILOVER_FAILURE: 'Failover did not protect the service; the service is affected',
  SERVICE_IMPACT: 'Service affected: too few healthy members',
};

const REDUNDANCY_TONE: Readonly<Record<string, 'ok' | 'warning' | 'danger'>> = {
  HEALTHY: 'ok',
  COMPONENT_FAILURE_REDUNDANCY_HEALTHY: 'warning',
  COMPONENT_FAILURE_REDUNDANCY_DEGRADED: 'warning',
  FAILOVER_FAILURE: 'danger',
  SERVICE_IMPACT: 'danger',
};

const SERVICE_STATE_LABELS: Readonly<Record<string, string>> = {
  UP: 'Up',
  REDUNDANCY_LOST: 'Redundancy lost',
  SLA_DEGRADED: 'Service level degraded',
};

const RELATIONSHIP_LABELS: Readonly<Record<string, string>> = {
  DEPENDS_ON: 'depends on',
  HOSTED_ON: 'is hosted on',
  UPSTREAM_OF: 'is upstream of',
  SERVES: 'serves',
};

const EVENT_LABELS: Readonly<Record<string, string>> = {
  CREATED: 'Incident created',
  ALERT_LINKED: 'Alert linked',
  ALERT_UNLINKED: 'Alert unlinked',
  ACKNOWLEDGED: 'Acknowledged',
  ASSIGNED: 'Assigned',
  PRIORITY_CHANGED: 'Priority changed',
  NOTE: 'Note added',
  RESOLVED: 'Resolved',
  CLOSED: 'Closed',
  REOPENED: 'Reopened',
  MERGED_INTO: 'Merged into another incident',
  MERGE_RECEIVED: 'Other incidents merged in',
  SPLIT_CREATED: 'Alerts split into a new incident',
  CREATED_FROM_SPLIT: 'Created by splitting another incident',
};

const VERDICT_LABELS: Readonly<Record<string, string>> = {
  ACCEPT: 'The analysis is right',
  PARTIAL: 'The analysis is partly right',
  REJECT: 'The analysis is wrong',
};

export const incidentStateLabel = (code: string | null | undefined): string => lookup(INCIDENT_STATE_LABELS, code);
export const priorityLabel = (code: string | null | undefined): string => lookup(PRIORITY_LABELS, code);
export const rcaStatusLabel = (code: string | null | undefined): string => lookup(RCA_STATUS_LABELS, code);
export const rcaOutcomeLabel = (code: string | null | undefined): string => lookup(OUTCOME_LABELS, code);
export const confidenceLabel = (code: string | null | undefined): string => lookup(CONFIDENCE_LABELS, code);
export const causalRoleLabel = (code: string | null | undefined): string => lookup(CAUSAL_ROLE_LABELS, code);
export const hypothesisStatusLabel = (code: string | null | undefined): string => lookup(HYPOTHESIS_STATUS_LABELS, code);
export const redundancyLabel = (code: string | null | undefined): string => lookup(REDUNDANCY_LABELS, code);
export const serviceStateLabel = (code: string | null | undefined): string => lookup(SERVICE_STATE_LABELS, code);
export const eventLabel = (code: string | null | undefined): string => lookup(EVENT_LABELS, code);
export const verdictLabel = (code: string | null | undefined): string => lookup(VERDICT_LABELS, code);
export const relationshipLabel = (code: string | null | undefined): string =>
  code && Object.prototype.hasOwnProperty.call(RELATIONSHIP_LABELS, code) ? RELATIONSHIP_LABELS[code] : codeLabel(code).toLowerCase();

export function redundancyTone(code: string): 'ok' | 'warning' | 'danger' | 'unknown' {
  return Object.prototype.hasOwnProperty.call(REDUNDANCY_TONE, code) ? REDUNDANCY_TONE[code] : 'unknown';
}

export function rcaOutcomeExplanation(code: string): string {
  return Object.prototype.hasOwnProperty.call(OUTCOME_EXPLANATIONS, code)
    ? OUTCOME_EXPLANATIONS[code]
    : 'The analysis returned an outcome this console does not recognise. Review the evidence directly.';
}

/** The engine's verdict for this revision is a confirmed-looking cause only when CONCLUDED. */
export function isConclusive(revision: RcaRevisionRecord): boolean {
  return revision.outcome === 'CONCLUDED';
}

// ---------------------------------------------------------------------------------------------
// Incident actions (presentation hints mirroring IncidentCorrelationService transitions)

export type IncidentUiAction = IncidentAction | 'split';

export function availableIncidentActions(state: string): readonly IncidentUiAction[] {
  switch (state) {
    case 'OPEN':
    case 'ACKNOWLEDGED':
    case 'INVESTIGATING':
      return [
        ...(state === 'ACKNOWLEDGED' || state === 'INVESTIGATING' ? [] : ['acknowledge' as const]),
        'assign', 'priority', 'note', 'link-alert', 'unlink-alert', 'resolve', 'merge', 'split',
      ];
    case 'RESOLVED':
      return ['assign', 'priority', 'note', 'link-alert', 'unlink-alert', 'close', 'reopen', 'merge', 'split'];
    case 'CLOSED':
      return ['note', 'unlink-alert', 'reopen'];
    default:
      return ['note'];
  }
}

export const ACTION_LABELS: Readonly<Record<IncidentUiAction, string>> = {
  acknowledge: 'Acknowledge',
  assign: 'Assign',
  priority: 'Change priority',
  note: 'Add note',
  'link-alert': 'Link alert',
  'unlink-alert': 'Unlink alert',
  resolve: 'Resolve',
  close: 'Close',
  reopen: 'Reopen',
  merge: 'Merge incidents',
  split: 'Split alerts',
};

/** Actions that change an incident's lifecycle or ownership of other records need a confirmation step. */
export const CONFIRMED_ACTIONS: ReadonlySet<IncidentUiAction> = new Set(['resolve', 'close', 'reopen', 'merge', 'split']);

/** Actions whose Java service rejects a blank reason. */
export const REASON_REQUIRED_ACTIONS: ReadonlySet<IncidentUiAction> = new Set(['resolve', 'close', 'reopen', 'merge', 'split']);

export const STALE_INCIDENT_MESSAGE =
  'This incident changed since you opened it. Nothing was applied. The latest version has been loaded; review it and try again.';

export interface ActionFailureCopy {
  readonly title: string;
  readonly message: string;
  /** reload: the incident was re-read; override: resolve may be retried with a manual override. */
  readonly follow: 'reload' | 'override' | 'retry' | 'none';
}

export function incidentActionFailure(failure: CoreFailure, action: IncidentUiAction): ActionFailureCopy {
  if (failure.kind === 'stale') {
    return { title: 'Incident changed', message: STALE_INCIDENT_MESSAGE, follow: 'reload' };
  }
  switch (failure.code) {
    case 'RECOVERY_NOT_QUALIFIED':
      return {
        title: 'Not resolved: alerts have not recovered',
        message: 'At least one linked alert has not recovered, so the incident was not resolved. Nothing was applied. Wait for recovery, or resolve with a manual override and a reason that will be recorded.',
        follow: 'override',
      };
    case 'REOPEN_WINDOW_EXPIRED':
      return {
        title: 'Reopen window has passed',
        message: 'Incidents can be reopened for 7 days after they are resolved or closed. Nothing was applied. Create a new incident instead.',
        follow: 'none',
      };
    case 'INVALID_TRANSITION':
      return {
        title: 'Not allowed in the current state',
        message: 'This action is not allowed for the incident in its current state. Nothing was applied. The latest version has been loaded.',
        follow: 'reload',
      };
    case 'ALERT_ALREADY_LINKED_ELSEWHERE':
      return { title: 'Alert belongs to another incident', message: 'That alert is linked to a different active incident. Nothing was applied.', follow: 'none' };
    case 'LINK_NOT_FOUND':
      return { title: 'Alert is not linked', message: 'That alert is not linked to this incident. Nothing was applied.', follow: 'none' };
    case 'MERGE_SOURCE_INVALID':
      return { title: 'Cannot merge those incidents', message: 'One of the selected incidents cannot be merged (it may be closed, missing or this incident itself). Nothing was applied.', follow: 'none' };
    case 'SPLIT_ALERT_NOT_LINKED':
      return { title: 'Alert is not linked', message: 'One of the selected alerts is not linked to this incident, so nothing was split. Nothing was applied.', follow: 'reload' };
    default:
      break;
  }
  switch (failure.kind) {
    case 'invalid-input':
    case 'validation':
      return { title: 'Check the details', message: `The ${ACTION_LABELS[action].toLowerCase()} request was not accepted as entered. Nothing was applied.`, follow: 'none' };
    case 'unauthenticated':
      return { title: 'Session ended', message: 'Your session has ended. Sign in again; nothing was applied.', follow: 'none' };
    case 'forbidden':
    case 'not-found':
      return { title: 'Not permitted or not available', message: 'Your account may not be permitted to change incidents, or this incident is no longer available. Nothing was applied.', follow: 'none' };
    case 'unavailable':
      return { title: 'Core did not answer', message: 'The request could not be confirmed. Reload the incident to see whether it was applied before trying again.', follow: 'retry' };
    default:
      return { title: 'Not applied', message: 'The Core did not confirm the change. Reload the incident to see its current state.', follow: 'reload' };
  }
}

export function actionSuccessMessage(action: IncidentUiAction, incident: IncidentRecord): string {
  switch (action) {
    case 'acknowledge': return `Acknowledged. Incident is now ${incidentStateLabel(incident.state).toLowerCase()}.`;
    case 'assign': return `Assigned to ${incident.ownerRef ?? 'the selected owner'}. Incident is now ${incidentStateLabel(incident.state).toLowerCase()}.`;
    case 'priority': return `Priority is now ${priorityLabel(incident.priority)}.`;
    case 'note': return 'Note added to the incident history.';
    case 'link-alert': return 'Alert linked to this incident.';
    case 'unlink-alert': return 'Alert unlinked from this incident.';
    case 'resolve': return 'Incident resolved. The reason is recorded in its history.';
    case 'close': return 'Incident closed. The reason is recorded in its history.';
    case 'reopen': return `Incident reopened and is now ${incidentStateLabel(incident.state).toLowerCase()}.`;
    case 'merge': return 'Incidents merged. The merged incidents are now closed and their alerts belong to this incident.';
    case 'split': return 'Alerts split into a new incident.';
    default: return 'Change applied.';
  }
}

// ---------------------------------------------------------------------------------------------
// Evidence wording

/** Customer wording for an RCA evidence reference; the raw reference stays available separately. */
export function evidenceRefLabel(ref: string | null, names: Readonly<Record<string, string>> = {}): string {
  if (ref === null || ref.length === 0) {
    return 'Alert without a recorded evidence reference';
  }
  const collector = /^collector:([0-9a-f-]{36}):(.*)$/i.exec(ref);
  if (collector) {
    const known = names[collector[1].toLowerCase()];
    const who = known && known !== ENTITY_NAME_LOADING ? known : 'an entity';
    return `Collector for ${who} is not healthy (${codeLabel(collector[2]).toLowerCase()}), so its data cannot be trusted`;
  }
  if (ref === 'incident:no_linked_alerts') {
    return 'No alerts are linked to this incident, so there is nothing to analyse';
  }
  const counter = /^counterfactual:healthy_downstream_members:(\d+)$/.exec(ref);
  if (counter) {
    const n = Number(counter[1]);
    return `${n} dependent component${n === 1 ? ' is' : 's are'} still healthy, although a failure of the suspected cause should affect ${n === 1 ? 'it' : 'them'}`;
  }
  if (ref === 'telemetry_gap_on_collector') {
    return 'A gap in telemetry from the collector';
  }
  return 'Alert evidence record';
}

/** Shown while an entity's display name is still being read; never a claim that it is unavailable. */
export const ENTITY_NAME_LOADING = 'Loading name…';

export function entityLabel(entityId: string | null, names: Readonly<Record<string, string>>): string {
  if (!entityId) return 'Not reported';
  return names[entityId.toLowerCase()] ?? 'Entity (name not available)';
}

/**
 * Next validation steps derived by the console from the revision's missing and contradicting
 * evidence. The RCA engine returns no recommendation field; these are labelled as derived.
 */
export function suggestedNextChecks(revision: RcaRevisionRecord, names: Readonly<Record<string, string>> = {}): string[] {
  const checks: string[] = [];
  for (const ref of revision.missingRefs) {
    if (ref === 'incident:no_linked_alerts') {
      checks.push('Link the alerts that belong to this incident, then run the analysis again.');
    }
    const collector = ref ? /^collector:([0-9a-f-]{36}):/i.exec(ref) : null;
    if (collector) {
      checks.push(`Check the collector that monitors ${entityLabel(collector[1], names)} and confirm reachability with an independent check before treating it as down.`);
    }
  }
  for (const ref of revision.contradictingRefs) {
    if (ref && ref.startsWith('counterfactual:healthy_downstream_members:')) {
      checks.push('Find out why dependent components are still healthy: the suspected cause may be wrong, or redundancy may be covering it.');
    }
  }
  if (revision.hypotheses.some((h) => h.causalRole === 'MONITORING_FAILURE')) {
    checks.push('Treat these alerts as possible monitoring problems until another source confirms the device is affected.');
  }
  if (revision.outcome === 'CONCLUDED' && revision.likelyCause) {
    checks.push(`Confirm the likely cause on ${entityLabel(revision.likelyCause.entityId, names)} before acting; it is supported by evidence but not confirmed.`);
  }
  if (checks.length === 0) {
    checks.push('Review the supporting evidence, then run the analysis again after new alerts or recovery.');
  }
  return [...new Set(checks)];
}

// ---------------------------------------------------------------------------------------------
// Linked alerts (derived)

/**
 * Alert IDs linked through recorded events (ALERT_LINKED minus later ALERT_UNLINKED).
 * Incidents do not expose their linked alerts; alerts grouped at creation by correlation have no
 * link event, so this list can be incomplete and is labelled as derived from history.
 */
export function alertsLinkedByHistory(events: readonly IncidentEventRecord[]): string[] {
  const linked = new Set<string>();
  for (const event of [...events].sort((a, b) => a.seq - b.seq)) {
    const alertId = event.detail.alertId;
    if (typeof alertId !== 'string' || !isUuid(alertId)) continue;
    if (event.type === 'ALERT_LINKED') linked.add(alertId.toLowerCase());
    if (event.type === 'ALERT_UNLINKED') linked.delete(alertId.toLowerCase());
  }
  return [...linked];
}

// ---------------------------------------------------------------------------------------------
// Topology

export interface DependencyRow {
  readonly edgeId: string;
  readonly from: string;
  readonly relationship: string;
  readonly to: string;
  readonly confidence: string;
  readonly provenance: string;
  readonly observedAt: string | null;
  readonly freshUntil: string | null;
}

export function dependencyRows(edges: readonly DependencyEdgeRecord[], names: Readonly<Record<string, string>>): DependencyRow[] {
  return edges.map((edge) => {
    const observed = edge.observedAt ? Date.parse(edge.observedAt) : Number.NaN;
    return {
      edgeId: edge.edgeId,
      from: entityLabel(edge.srcEntityId, names),
      relationship: relationshipLabel(edge.relationship),
      to: entityLabel(edge.dstEntityId, names),
      confidence: confidenceLabel(edge.confidence),
      provenance: codeLabel(edge.provenance),
      observedAt: edge.observedAt,
      freshUntil: Number.isNaN(observed) ? null : new Date(observed + edge.freshnessTtlSeconds * 1000).toISOString(),
    };
  });
}

// ---------------------------------------------------------------------------------------------
// Deep links preserve incident and console filter context across workspaces.

/** Console filters carried through drill-down; the lifecycle state is the console's tab. */
export const CONSOLE_CONTEXT_KEYS = ['priority', 'owner'] as const;

export interface IncidentContext {
  readonly incidentId: string | null;
  readonly priority: string;
  readonly owner: string;
}

export function readIncidentContext(search: string): IncidentContext {
  const params = new URLSearchParams(search);
  const incident = params.get('incident');
  const priority = params.get('priority') ?? '';
  return {
    incidentId: incident && isUuid(incident) ? incident.toLowerCase() : null,
    priority: /^P[1-4]$/.test(priority) ? priority : '',
    owner: (params.get('owner') ?? '').trim().slice(0, 255),
  };
}

export function incidentContextHref(path: string, context: Partial<IncidentContext>): string {
  const params = new URLSearchParams();
  if (context.incidentId) params.set('incident', context.incidentId);
  for (const key of CONSOLE_CONTEXT_KEYS) {
    const value = context[key];
    if (value) params.set(key, value);
  }
  const query = params.toString();
  return query ? `${path}?${query}` : path;
}

export function formatWhen(iso: string | null): string {
  if (!iso) return 'Not reported';
  const parsed = Date.parse(iso);
  return Number.isNaN(parsed) ? iso : new Date(parsed).toLocaleString();
}
