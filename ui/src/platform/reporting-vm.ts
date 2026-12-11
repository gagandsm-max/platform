/**
 * Customer-facing view model for operational reporting. Pure functions only.
 * Report values (availability percentages, MTTA/MTTR) live in the generated PDF/CSV; this layer
 * only describes what the Core says about how each run was evaluated. Nothing here computes,
 * estimates or fills a value the server did not evaluate.
 */

import type { CoreFailure } from './core-api-http.js';
import { codeLabel, coverageLabel, freshnessLabel, qualityReasonLabel } from './customer-labels.js';
import { isUuid } from './metric-observations.js';
import type { CustomerFailure } from './provisioning-vm.js';
import {
  REPORT_TYPES,
  RUN_WINDOW_MAX_DAYS,
  type ArtifactDownloadResult,
  type ObligationState,
  type ObligationTransition,
  type ReportDefinitionInput,
  type ReportFormat,
  type ReportRunRecord,
  type ReportScalar,
  type ReportScope,
  type ReportType,
  type RunState,
  isTerminalRunState,
  reportNameIssues,
  rruleIssues,
  runWindowIssues,
  timezoneIssues,
} from './reporting-client.js';

export const REPORT_TYPE_LABELS: Readonly<Record<ReportType, string>> = {
  HEALTH_SUMMARY: 'Health summary',
  ALERT_INCIDENT_SUMMARY: 'Alerts and incidents summary',
  AVAILABILITY: 'Availability',
  MONITORING_COVERAGE: 'Monitoring coverage',
  HISTORICAL_PERFORMANCE: 'Historical alert and incident activity',
  RCA_EVIDENCE: 'Root-cause analysis evidence',
  RESPONSE_RESOLUTION: 'Response and resolution times (MTTA / MTTR)',
  OPERATIONAL_EXECUTIVE: 'Operational executive summary',
};

export const REPORT_TYPE_DESCRIPTIONS: Readonly<Record<ReportType, string>> = {
  HEALTH_SUMMARY: 'Current health state of the scope and each monitored entity when the report runs, with collector health and freshness. It does not cover the report period.',
  ALERT_INCIDENT_SUMMARY: 'Alerts by severity and lifecycle, and incidents by state and priority, as stored when the report runs.',
  AVAILABILITY: 'Share of entities in an available state when the report runs. It is a current-state snapshot, not availability over the report period. Entities without evaluable evidence are counted as not evaluated, not as available or down.',
  MONITORING_COVERAGE: 'Current collector health, telemetry freshness and active alert policies when the report runs.',
  HISTORICAL_PERFORMANCE: 'Alerts fired and incidents opened in the report period.',
  RCA_EVIDENCE: 'Root-cause investigations with outcome, confidence and supporting, contradicting and missing evidence. Inconclusive is a valid outcome.',
  RESPONSE_RESOLUTION: 'Mean time to acknowledge and resolve, from observed timestamps only, with the sample size used. Not evaluated when there is no sample.',
  OPERATIONAL_EXECUTIVE: 'All of the above sections in one report. Health, availability and coverage sections are current-state snapshots.',
};

export const REPORT_FORMAT_LABELS: Readonly<Record<ReportFormat, string>> = {
  PDF: 'PDF document',
  CSV: 'CSV table',
};

export const REPORT_DOMAIN_LABELS: Readonly<Record<string, string>> = {
  network: 'Network',
  infra: 'Infrastructure',
};

export function reportTypeLabel(type: string): string {
  return (REPORT_TYPES as readonly string[]).includes(type) ? REPORT_TYPE_LABELS[type as ReportType] : codeLabel(type);
}

const RUN_STATE_LABELS: Readonly<Record<RunState, string>> = {
  QUEUED: 'Queued',
  RUNNING: 'Generating',
  SUCCEEDED: 'Ready',
  PARTIAL: 'Ready, with missing evidence',
  FAILED: 'Failed',
  CANCELLED: 'Cancelled',
  EXPIRED: 'Expired',
};

export function runStateLabel(state: RunState): string {
  return RUN_STATE_LABELS[state];
}

const OBLIGATION_STATE_LABELS: Readonly<Record<ObligationState, string>> = {
  ACTIVE: 'Active',
  PAUSED: 'Paused',
  CANCELLED: 'Cancelled',
};

export function obligationStateLabel(state: ObligationState): string {
  return OBLIGATION_STATE_LABELS[state];
}

export const OBLIGATION_TRANSITION_LABELS: Readonly<Record<ObligationTransition, string>> = {
  pause: 'Pause',
  resume: 'Resume',
  cancel: 'Cancel schedule',
};

/** Download is offered only for runs the Core reports as rendered. */
export function runHasArtifact(run: ReportRunRecord): boolean {
  if (run.state !== 'SUCCEEDED' && run.state !== 'PARTIAL') return false;
  return run.artifact === null || run.artifact.state === 'AVAILABLE';
}

export function runIsCancellable(run: ReportRunRecord): boolean {
  return !isTerminalRunState(run.state);
}

export function formatBytes(size: number): string {
  if (size < 1024) return `${size} bytes`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  return `${(size / (1024 * 1024)).toFixed(1)} MB`;
}

export function formatTimestamp(iso: string | null): string {
  if (!iso) return 'Not reported';
  const ms = Date.parse(iso);
  if (Number.isNaN(ms)) return 'Not reported';
  return `${new Date(ms).toISOString().slice(0, 16).replace('T', ' ')} UTC`;
}

export interface QualityFact {
  readonly key: string;
  readonly label: string;
  readonly value: string;
  /** True when the Core said the value could not be evaluated. */
  readonly unevaluated: boolean;
}

const num = (q: Readonly<Record<string, ReportScalar>>, key: string): number | null => {
  const v = q[key];
  return typeof v === 'number' && Number.isSafeInteger(v) && v >= 0 ? v : null;
};
const str = (q: Readonly<Record<string, ReportScalar>>, key: string): string | null => {
  const v = q[key];
  return typeof v === 'string' && v.length > 0 ? v : null;
};

const plural = (n: number, one: string, many: string): string => `${n} ${n === 1 ? one : many}`;

/**
 * How the Core evaluated a run, in customer words. Only keys the server reported are shown;
 * a missing key is never filled in. Counts are the server's sample sizes, not report results.
 */
export function runQualityFacts(run: ReportRunRecord): QualityFact[] {
  const q = run.quality;
  const facts: QualityFact[] = [];
  const from = str(q, 'periodFrom');
  const to = str(q, 'periodTo');
  if (from || to) {
    facts.push({ key: 'period', label: 'Requested period (alert, incident and response sections)', value: `${formatTimestamp(from)} to ${formatTimestamp(to)}`, unevaluated: false });
  }
  const evaluatedAt = str(q, 'evaluatedAt');
  if (evaluatedAt) facts.push({ key: 'evaluatedAt', label: 'Evaluated', value: formatTimestamp(evaluatedAt), unevaluated: false });

  const coverage = str(q, 'healthCoverage');
  if (coverage) {
    const parts = [coverageLabel(coverage)];
    const freshness = str(q, 'healthFreshness');
    if (freshness) parts.push(`freshness: ${freshnessLabel(freshness).toLowerCase()}`);
    const reason = str(q, 'healthQualityReason');
    if (reason) parts.push(qualityReasonLabel(reason).toLowerCase());
    facts.push({ key: 'healthCoverage', label: 'Health evidence', value: parts.join('; '), unevaluated: coverage !== 'FULL' && coverage !== 'COMPLETE' });
  }

  const measured = num(q, 'availabilityMeasuredEntities');
  const unevaluatedEntities = num(q, 'availabilityUnevaluatedEntities');
  if (measured !== null || unevaluatedEntities !== null) {
    if (measured === 0) {
      facts.push({
        key: 'availability',
        label: 'Availability',
        value: 'Not evaluated: no entity had a measurable state when the report ran. The report shows it as not evaluated, not as a percentage.',
        unevaluated: true,
      });
    } else {
      const parts: string[] = [];
      if (measured !== null) parts.push(`current state measured for ${plural(measured, 'entity', 'entities')} when the report ran (not over the report period)`);
      if (unevaluatedEntities !== null && unevaluatedEntities > 0) {
        parts.push(`${plural(unevaluatedEntities, 'entity', 'entities')} not evaluated (no data, stale, unknown or monitoring degraded) and left out rather than counted as down`);
      }
      const text = parts.join('; ');
      facts.push({ key: 'availability', label: 'Availability', value: text.charAt(0).toUpperCase() + text.slice(1), unevaluated: (unevaluatedEntities ?? 0) > 0 });
    }
  }

  const sample = (key: string, label: string, subject: string) => {
    const n = num(q, key);
    if (n === null) return;
    facts.push(n === 0
      ? { key, label, value: `Not evaluated: no ${subject} in this report's sample.`, unevaluated: true }
      : { key, label, value: `Measured from ${plural(n, subject.replace(/s$/, ''), subject)}.`, unevaluated: false });
  };
  sample('mttaSampleCount', 'Mean time to acknowledge (alerts)', 'acknowledged alerts');
  sample('alertMttrSampleCount', 'Mean time to resolve (alerts)', 'resolved alerts');
  sample('incidentMttrSampleCount', 'Mean time to resolve (incidents)', 'resolved incidents');
  const methodology = str(q, 'responseMethodology');
  if (methodology) {
    facts.push({
      key: 'responseMethodology',
      label: 'Response time method',
      value: methodology === 'OBSERVED_TIMESTAMP_DELTAS_ONLY'
        ? 'Observed timestamp differences only. No estimate, baseline or savings figure is included.'
        : codeLabel(methodology),
      unevaluated: false,
    });
  }

  const policies = num(q, 'activePolicyCount');
  if (policies !== null) facts.push({ key: 'activePolicyCount', label: 'Active alert policies', value: String(policies), unevaluated: false });
  const evaluatedStates = num(q, 'evaluatedStateCount');
  if (evaluatedStates !== null) facts.push({ key: 'evaluatedStateCount', label: 'Evaluated alert states', value: String(evaluatedStates), unevaluated: false });
  const rca = num(q, 'rcaInvestigationCount');
  if (rca !== null) facts.push({ key: 'rcaInvestigationCount', label: 'Root-cause investigations included', value: String(rca), unevaluated: false });
  return facts;
}

export function runEvidenceNote(run: ReportRunRecord): string | null {
  if (run.state === 'PARTIAL' || run.failureCode === 'PARTIAL_EVIDENCE_COVERAGE') {
    return 'Some evidence was missing or could not be evaluated. The report marks those values as not evaluated instead of estimating them.';
  }
  if (run.state === 'FAILED') return 'The Core could not produce this report. No file is available.';
  if (run.state === 'CANCELLED') return 'This run was cancelled. No file is available.';
  if (run.state === 'EXPIRED') return 'This report file has expired. Run the report again to create a new file.';
  return null;
}

// ---------------------------------------------------------------- failures

const NOTHING_CHANGED = 'Nothing was changed.';

export type ReportingAction =
  | 'read'
  | 'create-definition'
  | 'update-definition'
  | 'create-schedule'
  | 'update-schedule'
  | ObligationTransition
  | 'start-run'
  | 'cancel-run'
  | 'revoke-artifact';

const ACTION_PERMISSION: Readonly<Record<ReportingAction, string>> = {
  read: 'view reports',
  'create-definition': 'manage reports',
  'update-definition': 'manage reports',
  'create-schedule': 'manage reports',
  'update-schedule': 'manage reports',
  pause: 'manage reports',
  resume: 'manage reports',
  cancel: 'manage reports',
  'start-run': 'run reports',
  'cancel-run': 'run reports',
  'revoke-artifact': 'manage reports',
};

export function reportingFailure(failure: CoreFailure, action: ReportingAction): CustomerFailure {
  const permission = ACTION_PERMISSION[action];
  switch (failure.kind) {
    case 'stale':
      return {
        state: 'stale',
        title: 'Changed by someone else',
        message: `This item changed since you opened it, so nothing was applied. The latest version has been reloaded; review it and try again.`,
        action: 'reload',
      };
    case 'not-found':
      return {
        state: 'not-found',
        title: 'Not available',
        message: `Your Core did not accept this. The item may no longer exist, reporting may not be enabled for your browser session, or your role may not allow you to ${permission}. ${NOTHING_CHANGED}`,
        action: 'reload',
      };
    case 'forbidden':
      return { state: 'permission-restricted', title: 'Permission needed', message: `Your role does not allow you to ${permission}. ${NOTHING_CHANGED}`, action: 'none' };
    case 'unauthenticated':
      return { state: 'session-expired', title: 'Your session has ended', message: `Sign in again to continue. ${NOTHING_CHANGED}`, action: 'none' };
    case 'invalid-input':
      return { state: 'error', title: 'Check these details', message: `${failure.issues.join('; ')}. ${NOTHING_CHANGED}`, action: 'none' };
    case 'unavailable':
      return { state: 'source-unavailable', title: 'Core could not be reached', message: `Try again without changing anything. ${action === 'read' ? '' : 'If you retry, check the list first: the request may have been applied.'}`.trim(), action: 'retry' };
    case 'invalid-response':
      return { state: 'error', title: 'Unexpected response', message: 'The Core answered in a form this screen does not accept, so nothing is shown from it. Reload to see the current state.', action: 'reload' };
    default:
      break;
  }
  switch (failure.code) {
    case 'UNSUPPORTED_FORMAT':
      return { state: 'error', title: 'Format not supported', message: `Reports can only be PDF or CSV. ${NOTHING_CHANGED}`, action: 'none' };
    case 'QUERY_LIMITED':
      return { state: 'error', title: 'Period too long', message: `A report period can be at most ${RUN_WINDOW_MAX_DAYS} days. Choose a shorter period. ${NOTHING_CHANGED}`, action: 'none' };
    case 'RESOURCE_CONFLICT':
      return { state: 'error', title: 'Name already in use', message: `Another report already uses this name. Choose a different name. ${NOTHING_CHANGED}`, action: 'none' };
    case 'INVALID_TRANSITION':
      return {
        state: 'stale',
        title: 'No longer possible',
        message: `This item is no longer in a state that allows this, so nothing was applied. The latest version has been reloaded.`,
        action: 'reload',
      };
    case 'VERSION_NOT_FOUND':
      return { state: 'error', title: 'Report version not found', message: `The report changed. Reload and try again. ${NOTHING_CHANGED}`, action: 'reload' };
    case 'RENDER_FAILED':
      return { state: 'error', title: 'Report could not be produced', message: 'The Core could not render this report. Try again later; no file was created.', action: 'retry' };
    case 'VALIDATION_FAILED':
      return { state: 'error', title: 'Not accepted', message: `The Core did not accept these details. Check them and try again. ${NOTHING_CHANGED}`, action: 'none' };
    default:
      return { state: 'error', title: 'Not completed', message: `The Core did not complete this request. ${NOTHING_CHANGED}`, action: 'none' };
  }
}

export interface DownloadOutcomeCopy {
  readonly tone: 'success' | 'error';
  readonly title: string;
  readonly message: string;
}

/** Outcome copy for a download. Bytes are never part of it. */
export function downloadOutcome(result: ArtifactDownloadResult): DownloadOutcomeCopy {
  if (result.kind === 'ok') {
    const integrity = result.checksum === 'verified'
      ? 'Its checksum matches the one reported by your Core.'
      : result.checksum === 'unverifiable'
        ? 'This browser could not check the file against the checksum reported by your Core.'
        : 'Your Core did not report a checksum for this file, so it could not be checked.';
    return { tone: 'success', title: 'Report downloaded', message: `Saved ${result.filename} (${formatBytes(result.sizeBytes)}). ${integrity}` };
  }
  if (result.kind === 'checksum-mismatch') {
    return {
      tone: 'error',
      title: 'Download did not match its checksum',
      message: 'The file received does not match the checksum your Core reported, so it was not saved. Try again; if this repeats, contact your administrator.',
    };
  }
  if (result.kind === 'unsupported-type') {
    return { tone: 'error', title: 'Unexpected file type', message: 'The Core returned a file that is not PDF or CSV, so it was not saved.' };
  }
  if (result.kind === 'rejected' && (result.code === 'ARTIFACT_EXPIRED' || result.httpStatus === 410)) {
    return {
      tone: 'error',
      title: 'Report file has expired',
      message: 'Report files are kept for a limited time and this one is no longer available. Run the report again to create a new file.',
    };
  }
  if (result.kind === 'not-found') {
    return {
      tone: 'error',
      title: 'Report file not available',
      message: 'Your Core did not provide this file. It may not exist yet, downloads may not be enabled for your browser session, or your role may not allow you to download reports.',
    };
  }
  if (result.kind === 'forbidden') {
    return { tone: 'error', title: 'Permission needed', message: 'Your role does not allow you to download reports.' };
  }
  if (result.kind === 'unauthenticated') {
    return { tone: 'error', title: 'Your session has ended', message: 'Sign in again to download this report.' };
  }
  if (result.kind === 'unavailable') {
    return { tone: 'error', title: 'Core could not be reached', message: 'The file was not downloaded. Try again.' };
  }
  return { tone: 'error', title: 'Download failed', message: 'The file was not downloaded. Try again.' };
}

// ---------------------------------------------------------------- forms

export interface DefinitionFormDraft {
  readonly name: string;
  readonly type: string;
  readonly format: string;
  readonly domain: string;
  readonly siteId: string;
  readonly groupId: string;
}

export const EMPTY_DEFINITION_DRAFT: DefinitionFormDraft = {
  name: '',
  type: 'HEALTH_SUMMARY',
  format: 'PDF',
  domain: '',
  siteId: '',
  groupId: '',
};

export type DefinitionField = 'name' | 'type' | 'format' | 'domain' | 'siteId' | 'groupId';

export function definitionDraftScope(draft: DefinitionFormDraft): ReportScope {
  const t = (v: string) => (v.trim().length === 0 ? null : v.trim());
  return { siteId: t(draft.siteId), groupId: t(draft.groupId), domain: t(draft.domain) };
}

export function definitionFieldIssues(draft: DefinitionFormDraft): Partial<Record<DefinitionField, string>> {
  const issues: Partial<Record<DefinitionField, string>> = {};
  if (reportNameIssues(draft.name).length > 0) issues.name = 'Enter a name of 1 to 160 characters.';
  if (!(REPORT_TYPES as readonly string[]).includes(draft.type)) issues.type = 'Choose a report type.';
  if (draft.format !== 'PDF' && draft.format !== 'CSV') issues.format = 'Choose PDF or CSV.';
  const scope = definitionDraftScope(draft);
  if (scope.domain !== null && scope.domain !== 'network' && scope.domain !== 'infra') issues.domain = 'Choose network, infrastructure or all.';
  if (scope.siteId !== null && !isUuid(scope.siteId)) issues.siteId = 'Enter a site ID in UUID form, or leave it empty.';
  if (scope.groupId !== null && !isUuid(scope.groupId)) issues.groupId = 'Enter a group ID in UUID form, or leave it empty.';
  return issues;
}

export function definitionInputFromDraft(draft: DefinitionFormDraft): ReportDefinitionInput {
  return { name: draft.name.trim(), type: draft.type, format: draft.format, scope: definitionDraftScope(draft) };
}

export interface ScheduleFormDraft {
  readonly reportDefId: string;
  readonly rrule: string;
  readonly timezone: string;
}

export const EMPTY_SCHEDULE_DRAFT: ScheduleFormDraft = { reportDefId: '', rrule: 'FREQ=WEEKLY;BYDAY=MO;BYHOUR=7', timezone: 'UTC' };

export type ScheduleField = 'reportDefId' | 'rrule' | 'timezone';

export function scheduleFieldIssues(draft: ScheduleFormDraft, requireDefinition: boolean): Partial<Record<ScheduleField, string>> {
  const issues: Partial<Record<ScheduleField, string>> = {};
  if (requireDefinition && !isUuid(draft.reportDefId)) issues.reportDefId = 'Choose a report.';
  const rrule = rruleIssues(draft.rrule);
  if (rrule.length > 0) issues.rrule = 'Enter a recurrence rule that includes FREQ=, for example FREQ=WEEKLY;BYDAY=MO;BYHOUR=7.';
  if (timezoneIssues(draft.timezone).length > 0) issues.timezone = 'Enter a time zone such as UTC or Europe/London.';
  return issues;
}

export interface RunFormDraft {
  readonly definitionId: string;
  /** datetime-local values in the user's local time; empty means the Core default. */
  readonly from: string;
  readonly to: string;
}

export type RunField = 'definitionId' | 'from' | 'to';

export function localInputToIso(value: string): string | null {
  if (value.trim().length === 0) return null;
  const ms = Date.parse(value);
  return Number.isNaN(ms) ? 'invalid' : new Date(ms).toISOString();
}

export function runFieldIssues(draft: RunFormDraft, now: number = Date.now()): Partial<Record<RunField, string>> {
  const issues: Partial<Record<RunField, string>> = {};
  if (!isUuid(draft.definitionId)) issues.definitionId = 'Choose a report to run.';
  const from = localInputToIso(draft.from);
  const to = localInputToIso(draft.to);
  if (from === 'invalid') issues.from = 'Enter a valid start date and time.';
  if (to === 'invalid') issues.to = 'Enter a valid end date and time.';
  if (!issues.from && !issues.to) {
    const window = runWindowIssues(from, to, now);
    if (window.some((i) => i.includes('after'))) issues.to = 'The end must be after the start.';
    else if (window.length > 0) issues.to = `The period can be at most ${RUN_WINDOW_MAX_DAYS} days.`;
  }
  return issues;
}

export function technicalRunSummary(run: ReportRunRecord): string {
  const parts = [`run ${run.runId}`, `state ${run.state}`, `version ${run.version}`, `definition version ${run.definitionVersionNo}`];
  if (run.failureCode) parts.push(`failure ${run.failureCode}`);
  if (run.artifact) parts.push(`artifact ${run.artifact.artifactId} ${run.artifact.state} sha256 ${run.artifact.sha256}`);
  const raw = Object.entries(run.quality).map(([k, v]) => `${k}=${String(v)}`);
  if (raw.length > 0) parts.push(`quality ${raw.join(', ')}`);
  return parts.join(' · ');
}
