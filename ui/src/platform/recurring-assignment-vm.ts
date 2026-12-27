/**
 * Customer-facing view model for Sensor recurring monitoring assignments (Core b9ebf393).
 * Pure functions only: form fields and validation, the working list against the saved list,
 * rebasing unsaved edits after a generation conflict, sync-state wording, credential profile
 * eligibility and save-failure mapping. Core remains the authority; saved assignments are not
 * collection, which stays blocked at SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE.
 */

import type { CredentialProfileRecord } from './credential-profile-client.js';
import { codeLabel } from './customer-labels.js';
import { isUuid } from './metric-observations.js';
import {
  JAVA_INT_MAX,
  RECURRING_BOUNDS,
  RECURRING_SNMP_OPERATIONS,
  RECURRING_SNMP_VERSIONS,
  SCHEDULING_CLASSES,
  assignmentSyncState,
  isValidSensorId,
  validateAssignmentDraft,
  type AssignmentDraft,
  type AssignmentRecord,
  type AssignmentSyncState,
  type AssignmentsResponseRecord,
  type RecurringFailure,
  type RecurringProtocol,
} from './recurring-assignment-client.js';

export const SCHEDULING_CLASS_LABELS: Readonly<Record<(typeof SCHEDULING_CLASSES)[number], string>> = {
  LIVENESS: 'Liveness',
  OPERATIONAL_CRITICAL: 'Operational (critical)',
  OPERATIONAL_DETAIL: 'Operational (detail)',
  STATE_TOPOLOGY: 'State and topology',
  INVENTORY: 'Inventory',
  LIFECYCLE: 'Lifecycle',
  EVENT_STREAM: 'Event stream',
  INVESTIGATION: 'Investigation',
};

export const PROTOCOL_LABELS: Readonly<Record<RecurringProtocol, string>> = { ICMP: 'ICMP reachability', SNMP: 'SNMP polling' };

export function schedulingClassLabel(code: string): string {
  return Object.prototype.hasOwnProperty.call(SCHEDULING_CLASS_LABELS, code)
    ? SCHEDULING_CLASS_LABELS[code as keyof typeof SCHEDULING_CLASS_LABELS]
    : codeLabel(code);
}

export type RowField =
  | 'protocol' | 'entity' | 'assignmentId' | 'monitorDefinitionId' | 'schedulingClass'
  | 'cadenceMs' | 'freshnessMs' | 'phaseVersion' | 'executionTimeoutMs'
  | 'credentialProfileRef' | 'target' | 'ipVersion' | 'samples' | 'icmpTimeoutMs'
  | 'port' | 'snmpVersion' | 'operation' | 'oids' | 'snmpTimeoutMs'
  | 'maxOids' | 'maxWalkEntries' | 'maxBulkRepetitions' | 'maxResults' | 'maxResultBytes';

export type RowIssues = Partial<Record<RowField | 'form', string>>;

/** Order used to focus the first invalid field. */
export const ROW_FIELD_ORDER: readonly RowField[] = [
  'protocol', 'entity', 'assignmentId', 'monitorDefinitionId', 'schedulingClass', 'cadenceMs', 'freshnessMs', 'phaseVersion',
  'executionTimeoutMs', 'credentialProfileRef', 'target', 'ipVersion', 'samples', 'icmpTimeoutMs', 'port', 'snmpVersion',
  'operation', 'oids', 'snmpTimeoutMs', 'maxOids', 'maxWalkEntries', 'maxBulkRepetitions', 'maxResults', 'maxResultBytes',
];

/** Text form of one assignment; numbers stay strings until validated. */
export interface RowForm {
  readonly protocol: RecurringProtocol;
  readonly entityId: string;
  readonly assignmentId: string;
  readonly monitorDefinitionId: string;
  readonly schedulingClass: string;
  readonly cadenceMs: string;
  readonly freshnessMs: string;
  readonly phaseVersion: string;
  readonly executionTimeoutMs: string;
  readonly credentialProfileRef: string;
  readonly target: string;
  readonly ipVersion: string;
  readonly samples: string;
  readonly icmpTimeoutMs: string;
  readonly port: string;
  readonly snmpVersion: string;
  readonly operation: string;
  readonly oidsText: string;
  readonly snmpTimeoutMs: string;
  readonly maxOids: string;
  readonly maxWalkEntries: string;
  readonly maxBulkRepetitions: string;
  readonly maxResults: string;
  readonly maxResultBytes: string;
}

export function newRowForm(protocol: RecurringProtocol, assignmentId: string): RowForm {
  return {
    protocol,
    entityId: '',
    assignmentId,
    monitorDefinitionId: '',
    schedulingClass: protocol === 'ICMP' ? 'LIVENESS' : 'OPERATIONAL_DETAIL',
    cadenceMs: protocol === 'ICMP' ? '60000' : '300000',
    freshnessMs: protocol === 'ICMP' ? '180000' : '900000',
    phaseVersion: '1',
    executionTimeoutMs: protocol === 'ICMP' ? '5000' : '30000',
    credentialProfileRef: '',
    target: '',
    ipVersion: '4',
    samples: '3',
    icmpTimeoutMs: '1000',
    port: '161',
    snmpVersion: '3',
    operation: 'GET',
    oidsText: '',
    snmpTimeoutMs: '2000',
    maxOids: '128',
    maxWalkEntries: '1000',
    maxBulkRepetitions: '10',
    maxResults: '1000',
    maxResultBytes: '65536',
  };
}

export function rowFormFromDraft(d: AssignmentDraft): RowForm {
  const base = newRowForm(d.protocol === 'SNMP' ? 'SNMP' : 'ICMP', d.assignmentId);
  const s = d.snmp;
  const i = d.icmp;
  return {
    ...base,
    entityId: d.entityId,
    monitorDefinitionId: d.monitorDefinitionId,
    schedulingClass: d.schedulingClass,
    cadenceMs: String(d.cadenceMs),
    freshnessMs: String(d.freshnessMs),
    phaseVersion: String(d.phaseVersion),
    executionTimeoutMs: String(d.executionTimeoutMs),
    credentialProfileRef: d.credentialProfileRef ?? '',
    ...(i ? { target: i.target, ipVersion: String(i.ipVersion), samples: String(i.samples), icmpTimeoutMs: String(i.timeoutMs) } : {}),
    ...(s ? {
      target: s.target,
      port: String(s.port),
      snmpVersion: s.version,
      operation: s.operation.toUpperCase(),
      oidsText: s.oids.join('\n'),
      snmpTimeoutMs: String(s.timeoutMs),
      maxOids: String(s.limits.maxOids),
      maxWalkEntries: String(s.limits.maxWalkEntries),
      maxBulkRepetitions: String(s.limits.maxBulkRepetitions),
      maxResults: String(s.limits.maxResults),
      maxResultBytes: String(s.limits.maxResultBytes),
    } : {}),
  };
}

export function draftFromRecord(r: AssignmentRecord): AssignmentDraft {
  return {
    assignmentId: r.assignmentId,
    entityId: r.entityId.toLowerCase(),
    monitorDefinitionId: r.monitorDefinitionId,
    schedulingClass: r.schedulingClass,
    executionClass: r.executionClass,
    cadenceMs: r.cadenceMs,
    freshnessMs: r.freshnessMs,
    phaseVersion: r.phaseVersion,
    executionTimeoutMs: r.executionTimeoutMs,
    protocol: r.protocol,
    credentialProfileRef: r.protocol === 'SNMP' ? r.credentialProfileRef : null,
    snmp: r.protocol === 'SNMP' ? r.snmp : null,
    icmp: r.protocol === 'ICMP' ? r.icmp : null,
  };
}

const WHOLE = /^[0-9]+$/;
const num = (text: string): number => (WHOLE.test(text.trim()) ? Number(text.trim()) : Number.NaN);

export function oidsFromText(text: string): string[] {
  return text.split(/[\n,]/).map((oid) => oid.trim()).filter((oid) => oid.length > 0);
}

export function draftFromRowForm(f: RowForm): AssignmentDraft {
  const common = {
    assignmentId: f.assignmentId.trim(),
    entityId: f.entityId.trim().toLowerCase(),
    monitorDefinitionId: f.monitorDefinitionId.trim(),
    schedulingClass: f.schedulingClass,
    executionClass: RECURRING_BOUNDS.requiredExecutionClass,
    cadenceMs: num(f.cadenceMs),
    freshnessMs: num(f.freshnessMs),
    phaseVersion: num(f.phaseVersion),
    executionTimeoutMs: num(f.executionTimeoutMs),
    protocol: f.protocol,
  };
  if (f.protocol === 'ICMP') {
    return {
      ...common,
      credentialProfileRef: null,
      snmp: null,
      icmp: { target: f.target.trim(), ipVersion: num(f.ipVersion), samples: num(f.samples), timeoutMs: num(f.icmpTimeoutMs) },
    };
  }
  return {
    ...common,
    credentialProfileRef: f.credentialProfileRef.trim(),
    icmp: null,
    snmp: {
      target: f.target.trim(),
      port: num(f.port),
      version: f.snmpVersion,
      operation: f.operation.trim().toUpperCase(),
      oids: oidsFromText(f.oidsText),
      timeoutMs: num(f.snmpTimeoutMs),
      limits: {
        maxOids: num(f.maxOids),
        maxWalkEntries: num(f.maxWalkEntries),
        maxBulkRepetitions: num(f.maxBulkRepetitions),
        maxResults: num(f.maxResults),
        maxResultBytes: num(f.maxResultBytes),
      },
    },
  };
}

const fmt = (n: number): string => n.toLocaleString('en-US');

function wholeIn(text: string, min: number, max: number, label: string, unit = ''): string | null {
  const value = num(text);
  if (!Number.isSafeInteger(value)) return `Enter ${label} as a whole number.`;
  if (value < min || value > max) return `${label[0].toUpperCase()}${label.slice(1)} must be ${fmt(min)}–${fmt(max)}${unit}.`;
  return null;
}

export interface RowValidationContext {
  /** Profiles that are ACTIVE and allow this Sensor. */
  readonly eligibleProfileIds: readonly string[];
  /** Trimmed assignment IDs of the other rows in the working list. */
  readonly otherAssignmentIds: readonly string[];
}

/** Field-level issues for one assignment, mirroring Core bounds plus the Sensor's executable set. */
export function rowFormIssues(f: RowForm, ctx: RowValidationContext): RowIssues {
  const b = RECURRING_BOUNDS;
  const issues: RowIssues = {};
  const set = (field: RowField, message: string | null) => {
    if (message && !issues[field]) issues[field] = message;
  };
  if (!isUuid(f.entityId.trim())) set('entity', 'Choose the device to monitor.');
  const id = f.assignmentId.trim();
  if (id.length === 0 || id.length > b.maxIdLength) set('assignmentId', `Assignment ID must be 1–${b.maxIdLength} characters.`);
  else if (ctx.otherAssignmentIds.includes(id)) set('assignmentId', 'Another assignment on this Sensor already uses this ID.');
  const monitor = f.monitorDefinitionId.trim();
  if (monitor.length === 0 || monitor.length > b.maxIdLength) set('monitorDefinitionId', `Monitor definition ID must be 1–${b.maxIdLength} characters.`);
  if (!(SCHEDULING_CLASSES as readonly string[]).includes(f.schedulingClass)) set('schedulingClass', 'Choose a scheduling class.');
  set('cadenceMs', wholeIn(f.cadenceMs, b.minCadenceMs, b.maxCadenceMs, 'the interval', ' ms'));
  set('freshnessMs', wholeIn(f.freshnessMs, b.minFreshnessMs, b.maxFreshnessMs, 'the freshness window', ' ms'));
  set('phaseVersion', wholeIn(f.phaseVersion, b.minPhaseVersion, b.maxPhaseVersion, 'the phase version'));
  set('executionTimeoutMs', wholeIn(f.executionTimeoutMs, b.minExecutionTimeoutMs,
    f.protocol === 'ICMP' ? b.icmp.maxExecutionTimeoutMs : b.maxExecutionTimeoutMs, 'the execution timeout', ' ms'));
  const target = f.target.trim();
  if (f.protocol === 'ICMP') {
    set('ipVersion', f.ipVersion === '4' || f.ipVersion === '6' ? null : 'Choose IPv4 or IPv6.');
    set('samples', wholeIn(f.samples, b.icmp.minSamples, b.icmp.maxSamples, 'the number of samples'));
    set('icmpTimeoutMs', wholeIn(f.icmpTimeoutMs, b.icmp.minTimeoutMs, b.icmp.maxTimeoutMs, 'the per-sample timeout', ' ms'));
    if (target.length === 0) set('target', 'Enter the IP address to probe.');
    if (!issues.executionTimeoutMs && !issues.samples && !issues.icmpTimeoutMs
      && num(f.executionTimeoutMs) < num(f.samples) * num(f.icmpTimeoutMs)) {
      set('executionTimeoutMs', `The execution timeout must cover samples × per-sample timeout (${fmt(num(f.samples) * num(f.icmpTimeoutMs))} ms).`);
    }
  } else {
    if (f.credentialProfileRef.trim().length === 0) set('credentialProfileRef', 'Choose a credential profile.');
    else if (!ctx.eligibleProfileIds.includes(f.credentialProfileRef.trim())) {
      set('credentialProfileRef', 'This credential profile is not active or does not allow this Sensor. Choose another profile.');
    }
    if (target.length === 0) set('target', 'Enter the device management address.');
    else if (target.length > b.maxStringLength) set('target', `The address must be at most ${b.maxStringLength} characters.`);
    set('port', wholeIn(f.port, b.minPort, b.maxPort, 'the port'));
    set('snmpVersion', (RECURRING_SNMP_VERSIONS as readonly string[]).includes(f.snmpVersion) ? null : 'Choose an SNMP version.');
    set('operation', (RECURRING_SNMP_OPERATIONS as readonly string[]).includes(f.operation.trim().toUpperCase()) ? null : 'Choose an SNMP operation.');
    const oids = oidsFromText(f.oidsText);
    if (oids.length === 0) set('oids', 'Enter at least one OID.');
    else if (oids.length > b.maxOids) set('oids', `Enter at most ${b.maxOids} OIDs.`);
    else if (oids.some((oid) => oid.length > b.maxStringLength)) set('oids', `Each OID must be at most ${b.maxStringLength} characters.`);
    set('snmpTimeoutMs', wholeIn(f.snmpTimeoutMs, b.minSnmpTimeoutMs, b.maxSnmpTimeoutMs, 'the SNMP timeout', ' ms'));
    set('maxOids', wholeIn(f.maxOids, 1, JAVA_INT_MAX, 'the maximum OIDs'));
    set('maxWalkEntries', wholeIn(f.maxWalkEntries, 1, JAVA_INT_MAX, 'the maximum walk entries'));
    set('maxBulkRepetitions', wholeIn(f.maxBulkRepetitions, 1, Number.MAX_SAFE_INTEGER, 'the maximum bulk repetitions'));
    set('maxResults', wholeIn(f.maxResults, 1, JAVA_INT_MAX, 'the maximum results'));
    set('maxResultBytes', wholeIn(f.maxResultBytes, 1, JAVA_INT_MAX, 'the maximum result size'));
  }
  if (Object.keys(issues).length === 0) {
    const remaining = validateAssignmentDraft(draftFromRowForm(f));
    if (remaining.some((issue) => issue.startsWith('icmp.target'))) {
      issues.target = 'Enter a literal IP address that matches the IP version. Loopback, unspecified, multicast and link-local addresses cannot be probed.';
    } else if (remaining.length > 0) {
      issues.form = remaining.join('; ');
    }
  }
  return issues;
}

// ---------------------------------------------------------------- working list

export interface WorkingRow {
  readonly key: string;
  readonly draft: AssignmentDraft;
  /** Saved rows marked for removal stay visible until the replacement is saved. */
  readonly removed: boolean;
}

export type RowStatus = 'saved' | 'new' | 'changed' | 'removing';

export const ROW_STATUS_LABELS: Readonly<Record<RowStatus, string>> = {
  saved: 'Saved',
  new: 'New — not saved',
  changed: 'Changed — not saved',
  removing: 'Will be removed when saved',
};

function canonical(d: AssignmentDraft): string {
  const s = d.snmp;
  const i = d.icmp;
  return JSON.stringify([
    d.assignmentId.trim(), d.entityId.trim().toLowerCase(), d.monitorDefinitionId.trim(), d.schedulingClass, d.executionClass,
    d.cadenceMs, d.freshnessMs, d.phaseVersion, d.executionTimeoutMs, d.protocol,
    d.protocol === 'SNMP' ? (d.credentialProfileRef ?? '').trim() : '',
    i && d.protocol === 'ICMP' ? [i.target.trim(), i.ipVersion, i.samples, i.timeoutMs] : null,
    s && d.protocol === 'SNMP' ? [s.target.trim(), s.port, s.version, s.operation.trim().toUpperCase(), s.oids.map((o) => o.trim()), s.timeoutMs,
      s.limits.maxOids, s.limits.maxWalkEntries, s.limits.maxBulkRepetitions, s.limits.maxResults, s.limits.maxResultBytes] : null,
  ]);
}

export function draftsEqual(a: AssignmentDraft, b: AssignmentDraft): boolean {
  return canonical(a) === canonical(b);
}

export function workingRowsFromSaved(saved: readonly AssignmentRecord[]): WorkingRow[] {
  return saved.map((r) => ({ key: `saved:${r.assignmentId}`, draft: draftFromRecord(r), removed: false }));
}

function savedById(saved: readonly AssignmentRecord[]): Map<string, AssignmentRecord> {
  return new Map(saved.map((r) => [r.assignmentId, r]));
}

export function rowStatus(row: WorkingRow, saved: readonly AssignmentRecord[]): RowStatus {
  const original = savedById(saved).get(row.draft.assignmentId.trim());
  if (!original) return 'new';
  if (row.removed) return 'removing';
  return draftsEqual(draftFromRecord(original), row.draft) ? 'saved' : 'changed';
}

export interface ReplacementSummary {
  readonly added: readonly WorkingRow[];
  readonly changed: readonly WorkingRow[];
  readonly removed: readonly AssignmentRecord[];
  /** The complete list a save sends; Core replaces the Sensor's assignments with exactly this. */
  readonly next: readonly AssignmentDraft[];
  readonly dirty: boolean;
}

export function replacementSummary(saved: readonly AssignmentRecord[], working: readonly WorkingRow[]): ReplacementSummary {
  const kept = working.filter((row) => !row.removed);
  const keptIds = new Set(kept.map((row) => row.draft.assignmentId.trim()));
  const added = kept.filter((row) => rowStatus(row, saved) === 'new');
  const changed = kept.filter((row) => rowStatus(row, saved) === 'changed');
  const removed = saved.filter((r) => !keptIds.has(r.assignmentId));
  return { added, changed, removed, next: kept.map((row) => row.draft), dirty: added.length + changed.length + removed.length > 0 };
}

/**
 * Re-applies unsaved edits on top of a newer saved list after a generation conflict.
 * Rows the user did not touch take the newer saved values; rows added elsewhere appear;
 * rows deleted elsewhere disappear unless the user edited them; the user's own additions,
 * edits and removals are kept.
 */
export function rebaseWorkingRows(
  previous: readonly AssignmentRecord[],
  latest: readonly AssignmentRecord[],
  working: readonly WorkingRow[],
): WorkingRow[] {
  const before = savedById(previous);
  const after = savedById(latest);
  const result: WorkingRow[] = [];
  const seen = new Set<string>();
  for (const row of working) {
    const id = row.draft.assignmentId.trim();
    seen.add(id);
    const old = before.get(id);
    const next = after.get(id);
    const untouched = old !== undefined && !row.removed && draftsEqual(draftFromRecord(old), row.draft);
    if (old !== undefined && (untouched || row.removed) && next === undefined) continue;
    if (untouched && next !== undefined) {
      result.push({ key: row.key, draft: draftFromRecord(next), removed: false });
      continue;
    }
    if (row.removed && next === undefined) continue;
    result.push(row);
  }
  for (const r of latest) {
    if (!seen.has(r.assignmentId)) result.push({ key: `saved:${r.assignmentId}`, draft: draftFromRecord(r), removed: false });
  }
  return result;
}

// ---------------------------------------------------------------- sync state

export interface SyncStateView {
  readonly state: AssignmentSyncState;
  readonly label: string;
  readonly detail: string;
}

export function syncStateView(r: AssignmentsResponseRecord, formatTime: (iso: string) => string): SyncStateView {
  const state = assignmentSyncState(r);
  const at = r.appliedAt ? formatTime(r.appliedAt) : null;
  switch (state) {
    case 'nothing-saved':
      return { state, label: 'No assignments saved yet', detail: 'Nothing has been saved for this Sensor. Add assignments and save them.' };
    case 'never-applied':
      return {
        state,
        label: 'Never applied by this Sensor',
        detail: `Version ${r.desiredGeneration} is saved, but this Sensor has not reported applying any saved version yet.`,
      };
    case 'pending-apply':
      return {
        state,
        label: 'Waiting for the Sensor to apply',
        detail: `Version ${r.desiredGeneration} is saved. The Sensor last applied version ${r.appliedGeneration}${at ? ` at ${at}` : ''}.`,
      };
    default:
      return { state, label: 'In sync', detail: `The Sensor applied the saved version ${r.desiredGeneration}${at ? ` at ${at}` : ''}.` };
  }
}

// ---------------------------------------------------------------- credential profiles and Sensor suggestions

export function eligibleProfiles(profiles: readonly CredentialProfileRecord[], sensorId: string): CredentialProfileRecord[] {
  return profiles.filter((p) => p.status === 'ACTIVE' && p.allowedSensorIds.includes(sensorId));
}

/** Why no credential profile can be chosen for an SNMP assignment on this Sensor, or null if one can. */
export function noEligibleProfileReason(profiles: readonly CredentialProfileRecord[] | null, sensorId: string): string | null {
  if (profiles === null) {
    return 'Credential profiles could not be read, so SNMP assignments cannot be added right now. ICMP assignments do not need one.';
  }
  if (eligibleProfiles(profiles, sensorId).length > 0) return null;
  if (profiles.length === 0) {
    return 'Your tenant has no credential profiles. Create an SNMP credential profile that allows this Sensor on the Credential profiles tab.';
  }
  const allowing = profiles.filter((p) => p.allowedSensorIds.includes(sensorId));
  return allowing.length > 0
    ? 'The credential profiles that allow this Sensor are revoked. Create or rotate an active profile that allows this Sensor on the Credential profiles tab.'
    : 'No active credential profile allows this Sensor. Add this Sensor ID to a profile\u2019s allowed Sensors on the Credential profiles tab.';
}

/** Sensor IDs named in credential profiles' allowed Sensor lists. Not a Sensor inventory. */
export function sensorIdsFromProfiles(profiles: readonly CredentialProfileRecord[]): string[] {
  return [...new Set(profiles.flatMap((p) => p.allowedSensorIds).filter(isValidSensorId))].sort();
}

export function sensorIdIssue(text: string): string | null {
  const value = text.trim();
  if (value.length === 0) return 'Enter a Sensor ID.';
  return isValidSensorId(value)
    ? null
    : 'Sensor IDs start with a letter or digit and use only letters, digits, dot, underscore or hyphen (at most 128 characters).';
}

// ---------------------------------------------------------------- failures

export interface RowTarget {
  readonly assignmentId: string;
  readonly field: RowField;
  readonly message: string;
}

export interface FailureView {
  readonly title: string;
  readonly message: string;
  /** The loaded assignments must be re-read (generation conflict or unknown write outcome). */
  readonly reload: boolean;
  readonly retry: boolean;
  /** Message for the Sensor ID field. */
  readonly sensorIssue: string | null;
  /** Where in the working list the failure belongs, when Core identifies it. */
  readonly rowTarget: RowTarget | null;
}

const NOTHING_SAVED = 'Nothing was saved.';

function view(title: string, message: string, extra: Partial<FailureView> = {}): FailureView {
  return { title, message, reload: false, retry: false, sensorIssue: null, rowTarget: null, ...extra };
}

/** Read failure for a Sensor's assignments. Null means the generic availability notice applies. */
export function readFailureView(failure: RecurringFailure): FailureView | null {
  if (failure.code === 'SENSOR_NOT_FOUND') {
    const issue = 'No Sensor with this ID exists in your tenant. Check the ID and try again.';
    return view('Sensor not found', issue, { sensorIssue: issue });
  }
  if (failure.kind === 'invalid-input') {
    const issue = sensorIdIssue('');
    return view('Check the Sensor ID', issue ?? 'Check the Sensor ID.', { sensorIssue: issue });
  }
  return null;
}

export function saveFailureView(
  failure: RecurringFailure,
  saved: readonly AssignmentRecord[],
  working: readonly WorkingRow[],
): FailureView {
  const summary = replacementSummary(saved, working);
  const touched = [...summary.added, ...summary.changed];
  const single = touched.length === 1 ? touched[0].draft.assignmentId.trim() : null;
  const byEntity = (field: RowField, message: string): RowTarget | null => {
    const row = failure.entityRef ? summary.next.find((d) => d.entityId.toLowerCase() === failure.entityRef) : undefined;
    return row ? { assignmentId: row.assignmentId.trim(), field, message } : null;
  };
  switch (failure.code) {
    case 'RECURRING_SCHEDULE_SENSOR_GENERATION_CONFLICT':
      return view('Nothing was saved — assignments changed', 'Someone else saved assignments for this Sensor after you loaded them. '
        + 'The latest saved assignments were reloaded and your unsaved changes were kept on top of them. Review the changes and save again.',
      { reload: true });
    case 'ERR_ENTITY_SCOPE_UNAUTHORIZED': {
      const message = 'This Sensor is not permitted to monitor this device. Choose another device, or use a Sensor that covers it.';
      const rowTarget = byEntity('entity', message);
      return view(NOTHING_SAVED, rowTarget ? message : `${message} Core did not say which assignment, so check each device.`, { rowTarget });
    }
    case 'ERR_SENSOR_ENTITY_INVALID': {
      const message = 'This device was not found in your tenant. Choose the device again.';
      const rowTarget = byEntity('entity', message);
      return view(NOTHING_SAVED, rowTarget ? message : `${message} Core did not say which assignment.`, { rowTarget });
    }
    case 'ERR_RECURRING_TARGET_UNAUTHORIZED': {
      const message = 'The target must be exactly the device\u2019s primary management address recorded in Core, and the device must have '
        + 'finished onboarding. Approved devices still waiting for pre-activation checks cannot be assigned yet.';
      return single
        ? view(NOTHING_SAVED, message, { rowTarget: { assignmentId: single, field: 'target', message } })
        : view(NOTHING_SAVED, `${message} Core did not say which assignment, so check the target of each new or changed assignment.`);
    }
    case 'ERR_RECURRING_PROTOCOL_NOT_ALLOWED': {
      const message = 'This Sensor\u2019s role does not allow this protocol. Use a Sensor whose role supports it.';
      return single
        ? view(NOTHING_SAVED, message, { rowTarget: { assignmentId: single, field: 'protocol', message } })
        : view(NOTHING_SAVED, `${message} Core did not say which assignment.`);
    }
    case 'SENSOR_NOT_FOUND': {
      const issue = 'No Sensor with this ID exists in your tenant anymore.';
      return view(NOTHING_SAVED, issue, { sensorIssue: issue });
    }
    case 'SENSOR_NOT_ACTIVE': {
      const issue = 'This Sensor is not active, so its assignments cannot be changed.';
      return view(NOTHING_SAVED, issue, { sensorIssue: issue });
    }
    default:
      break;
  }
  switch (failure.kind) {
    case 'not-found':
      return view(NOTHING_SAVED, 'Your Core did not accept this change from your browser session. Your account may not be permitted to '
        + 'change monitoring assignments, or the capability may not be enabled on this Core. Your changes are kept.');
    case 'forbidden':
      return view(NOTHING_SAVED, 'You do not have permission to change these assignments. Your changes are kept.');
    case 'unauthenticated':
      return view('Your session has ended', 'Sign in again. Nothing was saved.');
    case 'validation':
      return view(NOTHING_SAVED, 'The Core rejected the assignments. Your changes are kept; check them and try again.');
    case 'unavailable':
      return view(NOTHING_SAVED, 'The Core could not be reached. Your changes are kept. Try again without changing anything.', { retry: true });
    case 'invalid-response':
      return view('Save result unknown', 'The Core answered in an unexpected way, so the save may or may not have been applied. '
        + 'Reload to see what is saved.', { reload: true });
    case 'invalid-input':
      return view(NOTHING_SAVED, 'Some assignments are not valid. Edit them and try again.');
    default:
      return view(NOTHING_SAVED, 'The Core refused the change. Your changes are kept.');
  }
}

// ---------------------------------------------------------------- display helpers

export function formatMs(ms: number): string {
  if (!Number.isFinite(ms)) return '—';
  if (ms % 3_600_000 === 0 && ms >= 3_600_000) return `${ms / 3_600_000} h`;
  if (ms % 60_000 === 0 && ms >= 60_000) return `${ms / 60_000} min`;
  if (ms % 1000 === 0 && ms >= 1000) return `${ms / 1000} s`;
  return `${fmt(ms)} ms`;
}

export function assignmentTarget(d: AssignmentDraft): string {
  return d.protocol === 'ICMP' ? d.icmp?.target ?? '—' : d.snmp ? `${d.snmp.target}:${d.snmp.port}` : '—';
}

export function newAssignmentId(protocol: RecurringProtocol, random: string): string {
  return `${protocol.toLowerCase()}-${random.replace(/[^a-zA-Z0-9]/g, '').slice(0, 12)}`;
}
