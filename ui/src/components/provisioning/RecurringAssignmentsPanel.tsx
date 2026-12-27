import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { PageState } from '../PageState';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { codeLabel } from '../../platform/customer-labels';
import { listCredentialProfiles, type CredentialProfileRecord } from '../../platform/credential-profile-client';
import { fetchEntityDetail, fetchEntityPage } from '../../platform/entity-monitoring-client';
import type { EntityRecord } from '../../platform/entity-monitoring';
import { availabilityFromRead, knownBoundary } from '../../platform/feature-availability';
import { MetricObservationClientError } from '../../platform/metric-observations';
import {
  getPrimaryManagementEndpoint,
  primaryAssignmentTarget,
} from '../../platform/management-endpoint-client';
import {
  getExecutionAdmission,
  type ExecutionAdmissionRecord,
} from '../../platform/execution-admission-client';
import {
  getSensor,
  listSensors,
  preferSensorsWithCapability,
  selectableSensors,
  sensorLabel,
  sensorSupportsProtocol,
  type SensorSummaryRecord,
} from '../../platform/sensor-inventory-client';
import {
  RECURRING_BOUNDS,
  RECURRING_SNMP_OPERATIONS,
  RECURRING_SNMP_VERSIONS,
  SCHEDULING_CLASSES,
  getRecurringAssignments,
  replaceRecurringAssignments,
  type AssignmentRecord,
  type AssignmentsResponseRecord,
  type RecurringFailure,
  type RecurringProtocol,
} from '../../platform/recurring-assignment-client';
import {
  PROTOCOL_LABELS,
  ROW_FIELD_ORDER,
  ROW_STATUS_LABELS,
  assignmentTarget,
  draftFromRowForm,
  eligibleProfiles,
  formatMs,
  newAssignmentId,
  newRowForm,
  noEligibleProfileReason,
  readFailureView,
  rebaseWorkingRows,
  replacementSummary,
  rowFormFromDraft,
  rowFormIssues,
  rowStatus,
  saveFailureView,
  schedulingClassLabel,
  sensorIdIssue,
  sensorIdsFromProfiles,
  syncStateView,
  workingRowsFromSaved,
  type RowField,
  type RowForm,
  type RowIssues,
  type WorkingRow,
} from '../../platform/recurring-assignment-vm';
import { OutcomeNotice, TechnicalDetails } from './ProvisioningStatus';
import { technicalSummary } from '../../platform/provisioning-vm';

const TABLE_PAGE = 25;
const PROFILE_PAGE = 100;
const PROFILE_PAGES_MAX = 10;
const ENTITY_SEARCH_LIMIT = 25;

type EntityName = { readonly state: 'loading' } | { readonly state: 'resolved'; readonly name: string } | { readonly state: 'unresolved' } | { readonly state: 'error' };
type Outcome = { tone: 'success' | 'error'; title?: string; message: string; technical: string | null; retry?: boolean; reload?: boolean };
type FormState = { mode: 'add' | 'edit'; key: string | null; form: RowForm; issues: RowIssues };
type Loaded = { sensorId: string; response: AssignmentsResponseRecord };
/**
 * Primary management-endpoint autofill status for the open assignment form.
 * Addresses come only from GET …/management-endpoints/primary — never invented.
 */
type EndpointAutofill =
  | { readonly state: 'idle' }
  | { readonly state: 'loading'; readonly entityId: string }
  | { readonly state: 'filled'; readonly entityId: string; readonly address: string }
  /** Primary ACTIVE address known from Core, but the form target was not overwritten (edit/reopen). */
  | { readonly state: 'known'; readonly entityId: string; readonly address: string }
  | { readonly state: 'missing'; readonly entityId: string }
  | { readonly state: 'unavailable'; readonly entityId: string };

const formatTime = (iso: string): string => {
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? iso : `${date.toLocaleString('en-GB', { timeZone: 'UTC', dateStyle: 'medium', timeStyle: 'short' })} UTC`;
};

const randomId = (): string => (typeof crypto !== 'undefined' && 'randomUUID' in crypto ? crypto.randomUUID() : `${Date.now()}${Math.random()}`);

const FIELD_LABEL_ID = (field: RowField) => `recurring-field-${field}`;

interface RecurringAssignmentsPanelProps {
  session: CoreApiSession;
  tenantId: string;
}

export const RecurringAssignmentsPanel: React.FC<RecurringAssignmentsPanelProps> = ({ session, tenantId }) => {
  const [sensorText, setSensorText] = useState('');
  const [sensorIssue, setSensorIssue] = useState<string | null>(null);
  const [sensorQuery, setSensorQuery] = useState('');
  const [inventory, setInventory] = useState<{
    loading: boolean;
    items: readonly SensorSummaryRecord[] | null;
    failure: CoreFailure | null;
    total: number;
  }>({ loading: true, items: null, failure: null, total: 0 });
  const [admission, setAdmission] = useState<
    | { readonly state: 'idle' }
    | { readonly state: 'loading'; readonly sensorId: string }
    | { readonly state: 'ready'; readonly sensorId: string; readonly admission: ExecutionAdmissionRecord }
    | { readonly state: 'unavailable'; readonly sensorId: string }
  >({ state: 'idle' });
  const [sensorDetail, setSensorDetail] = useState<
    | { readonly state: 'idle' }
    | { readonly state: 'loading'; readonly sensorId: string }
    | { readonly state: 'ready'; readonly sensorId: string; readonly sensor: SensorSummaryRecord }
    | { readonly state: 'unavailable'; readonly sensorId: string }
  >({ state: 'idle' });
  const [profiles, setProfiles] = useState<{ loading: boolean; list: readonly CredentialProfileRecord[] | null; truncated: boolean }>(
    { loading: true, list: null, truncated: false },
  );
  const [read, setRead] = useState<{ loading: boolean; sensorId: string | null; failure: RecurringFailure | null }>(
    { loading: false, sensorId: null, failure: null },
  );
  const [loaded, setLoaded] = useState<Loaded | null>(null);
  const [working, setWorking] = useState<WorkingRow[]>([]);
  const [names, setNames] = useState<Readonly<Record<string, EntityName>>>({});
  const [page, setPage] = useState(0);
  const [form, setForm] = useState<FormState | null>(null);
  const [search, setSearch] = useState<{ q: string; loading: boolean; results: readonly EntityRecord[] | null; failed: boolean }>(
    { q: '', loading: false, results: null, failed: false },
  );
  const [confirm, setConfirm] = useState<{ kind: 'save' } | { kind: 'switch'; sensorId: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [endpointAutofill, setEndpointAutofill] = useState<EndpointAutofill>({ state: 'idle' });
  const [focusTick, setFocusTick] = useState<{ target: 'outcome' | 'assignments' | 'sensor' | 'form' | 'invalid' | 'confirm' | 'changes'; n: number } | null>(null);

  const readAbort = useRef<AbortController | null>(null);
  const endpointAbort = useRef<AbortController | null>(null);
  const returnFocus = useRef<HTMLElement | null>(null);
  const sensorInputRef = useRef<HTMLInputElement>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const assignmentsHeadingRef = useRef<HTMLHeadingElement>(null);
  const formHeadingRef = useRef<HTMLHeadingElement>(null);
  const formRef = useRef<HTMLFormElement>(null);
  const formSummaryRef = useRef<HTMLDivElement>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement>(null);
  const changesRef = useRef<HTMLParagraphElement>(null);
  const reviewButtonRef = useRef<HTMLButtonElement>(null);

  const focusLater = (target: NonNullable<typeof focusTick>['target']) => setFocusTick((t) => ({ target, n: (t?.n ?? 0) + 1 }));

  useEffect(() => {
    if (!focusTick) return;
    const el: HTMLElement | null = {
      outcome: outcomeRef.current,
      assignments: assignmentsHeadingRef.current,
      sensor: sensorInputRef.current,
      form: formHeadingRef.current,
      invalid: formRef.current?.querySelector<HTMLElement>('[aria-invalid="true"]') ?? formSummaryRef.current,
      confirm: confirmHeadingRef.current,
      changes: changesRef.current,
    }[focusTick.target];
    el?.focus();
  }, [focusTick]);

  useEffect(() => {
    const controller = new AbortController();
    (async () => {
      const all: CredentialProfileRecord[] = [];
      for (let i = 0; i < PROFILE_PAGES_MAX; i += 1) {
        const result = await listCredentialProfiles(session, tenantId, { limit: PROFILE_PAGE, offset: i * PROFILE_PAGE }, controller.signal);
        if (controller.signal.aborted) return;
        if (result.kind !== 'ok') {
          setProfiles({ loading: false, list: null, truncated: false });
          return;
        }
        all.push(...result.profiles);
        if (result.profiles.length < PROFILE_PAGE) {
          setProfiles({ loading: false, list: all, truncated: false });
          return;
        }
      }
      setProfiles({ loading: false, list: all, truncated: true });
    })();
    return () => controller.abort();
  }, [session, tenantId]);

  useEffect(() => {
    const controller = new AbortController();
    setInventory({ loading: true, items: null, failure: null, total: 0 });
    void listSensors(session, tenantId, { page: 1, limit: 50 }, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (result.kind !== 'ok') {
        setInventory({ loading: false, items: null, failure: result, total: 0 });
        return;
      }
      setInventory({
        loading: false,
        items: preferSensorsWithCapability(selectableSensors(result.page.items), 'ICMP'),
        failure: null,
        total: result.page.total,
      });
    });
    return () => controller.abort();
  }, [session, tenantId]);

  useEffect(() => {
    if (!loaded?.sensorId) {
      setAdmission({ state: 'idle' });
      setSensorDetail({ state: 'idle' });
      return;
    }
    const sensorId = loaded.sensorId;
    const fromInventory = inventory.items?.find((sensor) => sensor.sensorId === sensorId) ?? null;
    const controller = new AbortController();
    setAdmission({ state: 'loading', sensorId });
    if (fromInventory) {
      setSensorDetail({ state: 'ready', sensorId, sensor: fromInventory });
    } else {
      setSensorDetail({ state: 'loading', sensorId });
      void getSensor(session, tenantId, sensorId, controller.signal).then((result) => {
        if (controller.signal.aborted) return;
        if (result.kind !== 'ok') {
          setSensorDetail({ state: 'unavailable', sensorId });
          return;
        }
        setSensorDetail({ state: 'ready', sensorId, sensor: result.sensor });
      });
    }
    void getExecutionAdmission(session, tenantId, sensorId, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (result.kind !== 'ok') {
        setAdmission({ state: 'unavailable', sensorId });
        return;
      }
      setAdmission({ state: 'ready', sensorId, admission: result.admission });
    });
    return () => controller.abort();
  }, [session, tenantId, loaded?.sensorId, inventory.items]);

  useEffect(() => () => {
    readAbort.current?.abort();
    endpointAbort.current?.abort();
  }, []);

  const saved = loaded?.response.assignments ?? [];
  const summary = useMemo(() => replacementSummary(saved, working), [saved, working]);
  const sensorId = loaded?.sensorId ?? null;
  const eligible = useMemo(() => (sensorId && profiles.list ? eligibleProfiles(profiles.list, sensorId) : []), [profiles.list, sensorId]);
  const profileName = (id: string | null | undefined) => profiles.list?.find((p) => p.profileId === id)?.displayName ?? null;
  const pageCount = Math.max(1, Math.ceil(working.length / TABLE_PAGE));
  const safePage = Math.min(page, pageCount - 1);
  const visible = working.slice(safePage * TABLE_PAGE, (safePage + 1) * TABLE_PAGE);
  const visibleEntityKey = [...new Set(visible.map((row) => row.draft.entityId.toLowerCase()))].sort().join(',');

  useEffect(() => {
    const ids = visibleEntityKey ? visibleEntityKey.split(',') : [];
    const missing = ids.filter((id) => !names[id] || names[id].state === 'error');
    if (missing.length === 0) return undefined;
    const controller = new AbortController();
    setNames((current) => ({ ...current, ...Object.fromEntries(missing.map((id) => [id, { state: 'loading' } as EntityName])) }));
    missing.forEach((id) => {
      fetchEntityDetail(session, tenantId, id, controller.signal).then(
        ({ entity }) => {
          if (!controller.signal.aborted) setNames((current) => ({ ...current, [id]: { state: 'resolved', name: entity.displayName } }));
        },
        (error: unknown) => {
          if (controller.signal.aborted) return;
          const unresolved = error instanceof MetricObservationClientError && (error.code === 'NOT_FOUND' || error.code === 'FORBIDDEN');
          setNames((current) => ({ ...current, [id]: unresolved ? { state: 'unresolved' } : { state: 'error' } }));
        },
      );
    });
    return () => controller.abort();
    // names is read, not tracked: resolution runs only when the visible entity set changes.
  }, [session, tenantId, visibleEntityKey]);

  const loadAssignments = useCallback(async (target: string, rebaseFrom: { previous: readonly AssignmentRecord[]; working: readonly WorkingRow[] } | null) => {
    readAbort.current?.abort();
    const controller = new AbortController();
    readAbort.current = controller;
    setRead({ loading: true, sensorId: target, failure: null });
    const result = await getRecurringAssignments(session, tenantId, target, controller.signal);
    if (controller.signal.aborted) return null;
    if (result.kind !== 'ok') {
      setRead({ loading: false, sensorId: target, failure: result });
      return result;
    }
    setRead({ loading: false, sensorId: target, failure: null });
    setLoaded({ sensorId: target, response: result.assignments });
    setWorking(rebaseFrom
      ? rebaseWorkingRows(rebaseFrom.previous, result.assignments.assignments, rebaseFrom.working)
      : workingRowsFromSaved(result.assignments.assignments));
    if (!rebaseFrom) setPage(0);
    return result;
  }, [session, tenantId]);

  const startLoad = async (target: string) => {
    setConfirm(null);
    setForm(null);
    setOutcome(null);
    setSensorIssue(null);
    setLoaded(null);
    setWorking([]);
    const result = await loadAssignments(target, null);
    if (!result) return;
    if (result.kind === 'ok') {
      focusLater('assignments');
      return;
    }
    const view = readFailureView(result);
    if (view?.sensorIssue) {
      setSensorIssue(view.sensorIssue);
      focusLater('sensor');
    }
  };

  const requestLoad = (raw: string) => {
    const issue = sensorIdIssue(raw);
    if (issue) {
      setSensorIssue(issue);
      focusLater('sensor');
      return;
    }
    const target = raw.trim();
    setSensorText(target);
    if (summary.dirty && loaded) {
      returnFocus.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
      setForm(null);
      setConfirm({ kind: 'switch', sensorId: target });
      focusLater('confirm');
      return;
    }
    void startLoad(target);
  };

  const applyEntitySelection = useCallback((entityId: string, opts: { clearTarget: boolean }) => {
    const id = entityId.trim().toLowerCase();
    endpointAbort.current?.abort();
    if (!id) {
      setEndpointAutofill({ state: 'idle' });
      if (opts.clearTarget) setForm((f) => (f ? { ...f, form: { ...f.form, entityId: '', target: '' }, issues: {} } : f));
      return;
    }
    if (opts.clearTarget) {
      setForm((f) => (f ? { ...f, form: { ...f.form, entityId: id, target: '' }, issues: {} } : f));
    } else {
      setForm((f) => (f ? { ...f, form: { ...f.form, entityId: id }, issues: {} } : f));
    }
    const controller = new AbortController();
    endpointAbort.current = controller;
    setEndpointAutofill({ state: 'loading', entityId: id });
    void getPrimaryManagementEndpoint(session, tenantId, id, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (result.kind === 'ok') {
        const target = primaryAssignmentTarget(result.endpoint);
        if (target.kind === 'ready') {
          if (opts.clearTarget) {
            setForm((f) => {
              if (!f || f.form.entityId.toLowerCase() !== id) return f;
              return {
                ...f,
                form: {
                  ...f.form,
                  target: target.address,
                  ...(target.ipVersion && f.form.protocol === 'ICMP' ? { ipVersion: target.ipVersion } : {}),
                },
                issues: {},
              };
            });
            setEndpointAutofill({ state: 'filled', entityId: id, address: target.address });
          } else {
            // Edit/reopen: keep the saved target; never claim it was "Filled from…".
            setEndpointAutofill({ state: 'known', entityId: id, address: target.address });
          }
          return;
        }
        setEndpointAutofill({ state: 'missing', entityId: id });
        return;
      }
      if (result.kind === 'not-found') {
        setEndpointAutofill({ state: 'missing', entityId: id });
        return;
      }
      setEndpointAutofill({ state: 'unavailable', entityId: id });
    });
  }, [session, tenantId]);

  const openForm = (mode: 'add' | 'edit', row: WorkingRow | null, trigger: HTMLElement | null, protocol: RecurringProtocol = 'ICMP') => {
    returnFocus.current = trigger;
    setConfirm(null);
    setOutcome(null);
    endpointAbort.current?.abort();
    setEndpointAutofill({ state: 'idle' });
    const nextForm = row ? rowFormFromDraft(row.draft) : newRowForm(protocol, newAssignmentId(protocol, randomId()));
    setForm({
      mode,
      key: row?.key ?? null,
      form: nextForm,
      issues: {},
    });
    if (nextForm.entityId.trim()) {
      // Edit/reopen: keep the saved target; refresh notice from Core without overwriting.
      applyEntitySelection(nextForm.entityId, { clearTarget: false });
    }
    if (!search.results && !search.loading) void runSearch('');
    focusLater('form');
  };

  const closeForm = () => {
    endpointAbort.current?.abort();
    setEndpointAutofill({ state: 'idle' });
    setForm(null);
    returnFocus.current?.focus();
  };

  const runSearch = async (q: string) => {
    setSearch((s) => ({ ...s, q, loading: true, failed: false }));
    try {
      const { page: result } = await fetchEntityPage(session, tenantId, 1, ENTITY_SEARCH_LIMIT, undefined, { q, lifecycleState: 'ACTIVE' });
      setNames((current) => ({ ...current, ...Object.fromEntries(result.items.map((e) => [e.entityId.toLowerCase(), { state: 'resolved', name: e.displayName } as EntityName])) }));
      setSearch({ q, loading: false, results: result.items, failed: false });
    } catch {
      setSearch({ q, loading: false, results: null, failed: true });
    }
  };

  const updateForm = (patch: Partial<RowForm>) => {
    if (Object.prototype.hasOwnProperty.call(patch, 'entityId')) {
      applyEntitySelection(String(patch.entityId ?? ''), { clearTarget: true });
      return;
    }
    setForm((f) => (f ? { ...f, form: { ...f.form, ...patch }, issues: {} } : f));
  };

  const submitForm = (event: React.FormEvent) => {
    event.preventDefault();
    if (!form) return;
    const others = working.filter((row) => row.key !== form.key && !row.removed).map((row) => row.draft.assignmentId.trim());
    const issues = rowFormIssues(form.form, { eligibleProfileIds: eligible.map((p) => p.profileId), otherAssignmentIds: others });
    if (Object.keys(issues).length > 0) {
      setForm({ ...form, issues });
      focusLater('invalid');
      return;
    }
    const draft = draftFromRowForm(form.form);
    if (form.mode === 'add') {
      setWorking((rows) => [...rows, { key: `new:${randomId()}`, draft, removed: false }]);
      setPage(Math.floor(working.length / TABLE_PAGE));
    } else {
      setWorking((rows) => rows.map((row) => (row.key === form.key ? { ...row, draft, removed: false } : row)));
    }
    setForm(null);
    focusLater('changes');
  };

  const removeRow = (row: WorkingRow) => {
    setForm(null);
    setWorking((rows) => (rowStatus(row, saved) === 'new'
      ? rows.filter((r) => r.key !== row.key)
      : rows.map((r) => (r.key === row.key ? { ...r, removed: true } : r))));
    focusLater('changes');
  };

  const restoreRow = (row: WorkingRow) => {
    setWorking((rows) => rows.map((r) => (r.key === row.key ? { ...r, removed: false } : r)));
    focusLater('changes');
  };

  const discardChanges = () => {
    setForm(null);
    setConfirm(null);
    setWorking(workingRowsFromSaved(saved));
    focusLater('changes');
  };

  const cancelConfirm = () => {
    setConfirm(null);
    (confirm?.kind === 'save' ? reviewButtonRef.current : returnFocus.current)?.focus();
  };

  const save = async () => {
    if (!loaded || busy) return;
    const target = loaded.sensorId;
    const previous = loaded.response.assignments;
    const sentWorking = working;
    setBusy(true);
    const result = await replaceRecurringAssignments(session, tenantId, target, loaded.response.desiredGeneration, summary.next);
    setBusy(false);
    setConfirm(null);
    if (result.kind === 'replaced') {
      setLoaded({ sensorId: target, response: result.assignments });
      setWorking(workingRowsFromSaved(result.assignments.assignments));
      const sync = syncStateView(result.assignments, formatTime);
      setOutcome({
        tone: 'success',
        title: 'Assignments saved',
        message: `Version ${result.assignments.desiredGeneration} is saved for Sensor ${target} with ${result.assignments.assignments.length} assignment(s). `
          + `${sync.label}. Saving does not start collection; scheduled collection is still not running.`,
        technical: `desiredGeneration ${result.assignments.desiredGeneration} · desiredChecksum ${result.assignments.desiredChecksum ?? 'none'}`,
      });
      focusLater('outcome');
      return;
    }
    const view = saveFailureView(result, previous, sentWorking);
    let message = view.message;
    if (view.reload) {
      const reloaded = await loadAssignments(target, { previous, working: sentWorking });
      if (!reloaded || reloaded.kind !== 'ok') message += ' The latest saved assignments could not be reloaded; use Reload before saving again.';
    }
    setOutcome({ tone: 'error', title: view.title, message, technical: technicalSummary(result), retry: view.retry });
    if (view.sensorIssue) setSensorIssue(view.sensorIssue);
    const rowTarget = view.rowTarget;
    const row = rowTarget ? sentWorking.find((r) => r.draft.assignmentId.trim() === rowTarget.assignmentId) : undefined;
    if (rowTarget && row) {
      returnFocus.current = changesRef.current;
      setForm({ mode: 'edit', key: row.key, form: rowFormFromDraft(row.draft), issues: { [rowTarget.field]: rowTarget.message } });
      if (!search.results && !search.loading) void runSearch('');
      focusLater('invalid');
    } else if (view.sensorIssue) {
      focusLater('sensor');
    } else {
      focusLater('outcome');
    }
  };

  // ---------------------------------------------------------------- field helpers

  const issues = form?.issues ?? {};
  const a11y = (field: RowField, required: boolean, hintId?: string) => {
    const describedBy = [hintId, issues[field] ? `${FIELD_LABEL_ID(field)}-error` : null].filter(Boolean).join(' ');
    return {
      id: FIELD_LABEL_ID(field),
      'aria-required': required ? true : undefined,
      'aria-invalid': issues[field] ? true : undefined,
      'aria-describedby': describedBy || undefined,
    } as const;
  };
  const errorOf = (field: RowField) => (issues[field]
    ? <span id={`${FIELD_LABEL_ID(field)}-error`} className="provisioning__field-error">{issues[field]}</span>
    : null);
  const numberField = (field: RowField, key: keyof RowForm, label: string, hint: string) => (
    <div className="provisioning__field">
      <label htmlFor={FIELD_LABEL_ID(field)}>{label}</label>
      <input type="text" inputMode="numeric" autoComplete="off" value={form ? String(form.form[key]) : ''}
        {...a11y(field, true, `${FIELD_LABEL_ID(field)}-hint`)} onChange={(event) => updateForm({ [key]: event.target.value } as Partial<RowForm>)} />
      <span id={`${FIELD_LABEL_ID(field)}-hint`} className="provisioning__hint">{hint}</span>
      {errorOf(field)}
    </div>
  );

  const entityCell = (entityId: string) => {
    const entry = names[entityId.toLowerCase()];
    if (entry?.state === 'resolved') return <>{entry.name}</>;
    const label = entry?.state === 'unresolved' ? 'Device not found or not visible to you'
      : entry?.state === 'error' ? 'Device name could not be loaded' : 'Loading device name…';
    return <><span>{label}</span><br /><code className="provisioning__hint">{entityId}</code></>;
  };

  const sync = loaded ? syncStateView(loaded.response, formatTime) : null;
  const readView = read.failure ? readFailureView(read.failure) : null;
  const availability = read.failure && !readView ? availabilityFromRead('Monitoring assignments', read.failure) : null;
  const suggestions = profiles.list ? sensorIdsFromProfiles(profiles.list) : [];
  const filteredInventory = useMemo(() => {
    const items = inventory.items ?? [];
    const q = sensorQuery.trim().toLowerCase();
    if (!q) return items;
    return items.filter((sensor) => sensor.sensorId.toLowerCase().includes(q) || sensor.role.toLowerCase().includes(q));
  }, [inventory.items, sensorQuery]);
  const keptCount = working.filter((row) => !row.removed).length;
  const atLimit = keptCount >= RECURRING_BOUNDS.maxAssignments;
  const noProfileReason = sensorId ? noEligibleProfileReason(profiles.loading ? [] : profiles.list, sensorId) : null;
  const executionNotice = (() => {
    if (admission.state === 'ready') {
      const a = admission.admission;
      const held = a.heldLeaseRecords.length;
      const truncated = a.heldLeaseRecordsTruncated ? ' (page truncated at 100)' : '';
      const outcome = a.executionOutcome ? ` Outcome: ${a.executionOutcome}.` : '';
      const observed = a.observedAt ? ` Observed at ${a.observedAt}.` : '';
      return {
        ...knownBoundary('recurring-execution'),
        detail: `Core reports ${a.state} (${a.provider}). `
          + `Unexpired leases: ${a.unexpiredLeaseRecords}; unresolved prior custody: ${a.unresolvedPriorExecutionCustody}; `
          + `held lease observations: ${held}${truncated}.${observed}${outcome} `
          + 'Execution admission is not authorized, so scheduled collection is not running. No collected values are shown in its place.',
        code: a.state,
      };
    }
    return knownBoundary('recurring-execution');
  })();
  const f = form?.form;
  const selectedSensor = sensorDetail.state === 'ready' && loaded && sensorDetail.sensorId === loaded.sensorId
    ? sensorDetail.sensor
    : null;
  const protocolCompat = f && selectedSensor
    ? sensorSupportsProtocol(selectedSensor, f.protocol)
    : null;
  const entityOptions: { id: string; label: string }[] = [];
  if (f?.entityId && !search.results?.some((e) => e.entityId.toLowerCase() === f.entityId.toLowerCase())) {
    const entry = names[f.entityId.toLowerCase()];
    entityOptions.push({ id: f.entityId, label: entry?.state === 'resolved' ? `${entry.name} (current)` : `Current device ${f.entityId}` });
  }
  for (const e of search.results ?? []) entityOptions.push({ id: e.entityId.toLowerCase(), label: `${e.displayName} — ${codeLabel(e.entityType)}` });
  const deviceName = (entityId: string) => {
    const entry = names[entityId.toLowerCase()];
    return entry?.state === 'resolved' ? entry.name : `device ${entityId}`;
  };
  const targetHint = (() => {
    if (endpointAutofill.state === 'loading') {
      return 'Reading the device’s primary management address from Core…';
    }
    if (endpointAutofill.state === 'filled') {
      return `Filled from the device’s primary ACTIVE management address (${endpointAutofill.address}). You can change it; Core still checks the exact primary when you save.`;
    }
    if (endpointAutofill.state === 'known') {
      return `Primary ACTIVE management address is ${endpointAutofill.address}. Saved target was kept; Core still checks the exact primary when you save.`;
    }
    if (endpointAutofill.state === 'missing') {
      return 'No primary ACTIVE management address is recorded for this device (or the browser cannot read it yet). Leave the target blank or type it manually; Core still checks the exact primary when you save.';
    }
    if (endpointAutofill.state === 'unavailable') {
      return 'The primary management endpoint could not be read for this device (permission, session, or Core). Leave the target blank or type it manually; Core still checks the exact primary when you save.';
    }
    return 'Choose a device to fill the target from its primary ACTIVE management address. Until then, type the address manually; Core checks the exact primary when you save.';
  })();

  return (
    <div className="provisioning__stack" data-testid="provisioning-recurring">
      <h2>Recurring monitoring assignments</h2>
      <p className="provisioning__hint">
        Assign scheduled ICMP or SNMP checks to a Sensor. Each save replaces that Sensor’s complete list of assignments.
      </p>
      <FeatureAvailabilityNotice status={executionNotice} />
      <FeatureAvailabilityNotice status={knownBoundary('provisioning-preflight')} />

      {outcome ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone={outcome.tone}
          title={outcome.title}
          message={outcome.message}
          technical={outcome.technical}
          actionLabel={outcome.retry ? 'Try saving again' : undefined}
          onAction={outcome.retry ? () => { setOutcome(null); setConfirm({ kind: 'save' }); focusLater('confirm'); } : undefined}
          testId="recurring-outcome"
        />
      ) : null}

      <section className="provisioning__panel" aria-labelledby="recurring-sensor-heading">
        <h3 id="recurring-sensor-heading">Choose a Sensor</h3>
        {inventory.loading ? (
          <p className="provisioning__hint" data-testid="recurring-sensor-inventory-loading">Reading authorized Sensors from Core…</p>
        ) : inventory.failure ? (
          <>
            <FeatureAvailabilityNotice status={availabilityFromRead('Sensor inventory', inventory.failure)} />
            <p className="provisioning__note" data-testid="recurring-sensor-inventory-obligation" id="recurring-sensor-inventory-obligation">
              Sensor inventory could not be read for this browser session. You can still type a Sensor ID. Primary management-endpoint autofill still runs per device when that GET is authorized.
            </p>
          </>
        ) : (inventory.items?.length ?? 0) === 0 ? (
          <p className="provisioning__note" data-testid="recurring-sensor-inventory-empty" id="recurring-sensor-inventory-obligation">
            No ACTIVE Sensors are listed for this tenant. Type a Sensor ID only if you know one that exists; the browser will not invent Sensors.
          </p>
        ) : (
          <p className="provisioning__note" data-testid="recurring-sensor-inventory-ready" id="recurring-sensor-inventory-obligation">
            Select an ACTIVE Sensor from the authorized inventory. Role capabilities are enrolled compatibility only and do not mean collection is running or verified.
            {inventory.total > (inventory.items?.length ?? 0) ? ` Showing ${inventory.items?.length} of ${inventory.total}.` : ''}
          </p>
        )}

        {!inventory.loading && inventory.items && inventory.items.length > 0 ? (
          <div className="provisioning__field">
            <label htmlFor="recurring-sensor-search">Search Sensors</label>
            <input
              id="recurring-sensor-search"
              type="search"
              value={sensorQuery}
              autoComplete="off"
              spellCheck={false}
              aria-controls="recurring-sensor-results"
              onChange={(event) => setSensorQuery(event.target.value)}
            />
            <ul id="recurring-sensor-results" className="provisioning__row-actions" data-testid="recurring-sensor-results">
              {filteredInventory.length === 0 ? (
                <li className="provisioning__hint">No Sensors match this search.</li>
              ) : filteredInventory.map((sensor) => (
                <li key={sensor.sensorId}>
                  <button
                    type="button"
                    className="provisioning__row-link"
                    data-testid={`recurring-sensor-pick-${sensor.sensorId}`}
                    aria-pressed={loaded?.sensorId === sensor.sensorId}
                    onClick={() => { setSensorText(sensor.sensorId); setSensorIssue(null); requestLoad(sensor.sensorId); }}
                  >
                    {sensorLabel(sensor)}
                  </button>
                </li>
              ))}
            </ul>
          </div>
        ) : null}

        <form className="provisioning__form" noValidate onSubmit={(event) => { event.preventDefault(); requestLoad(sensorText); }}>
          <div className="provisioning__field">
            <label htmlFor="recurring-sensor-id">Sensor ID{inventory.items && inventory.items.length > 0 ? ' (or type an ID)' : ' (required)'}</label>
            <input id="recurring-sensor-id" ref={sensorInputRef} type="text" autoComplete="off" spellCheck={false} value={sensorText}
              maxLength={128} aria-required aria-invalid={sensorIssue ? true : undefined}
              aria-describedby={['recurring-sensor-inventory-obligation', 'recurring-sensor-id-hint', sensorIssue ? 'recurring-sensor-id-error' : null].filter(Boolean).join(' ')}
              onChange={(event) => { setSensorText(event.target.value); setSensorIssue(null); }} />
            <span id="recurring-sensor-id-hint" className="provisioning__hint">
              {inventory.items && inventory.items.length > 0
                ? 'Prefer the inventory above. Typed IDs remain available when a Sensor is known but not listed on this page.'
                : 'Type the Sensor ID when inventory is empty or unavailable.'}
            </span>
            {sensorIssue ? <span id="recurring-sensor-id-error" className="provisioning__field-error">{sensorIssue}</span> : null}
          </div>
          <div className="provisioning__actions">
            <button type="submit" className="button button--primary" disabled={read.loading}>
              {read.loading ? 'Loading…' : 'Load assignments'}
            </button>
            {loaded ? <button type="button" onClick={() => requestLoad(loaded.sensorId)} disabled={read.loading}>Reload</button> : null}
          </div>
        </form>
        <div aria-labelledby="recurring-suggestions-heading" role="group">
          <h4 id="recurring-suggestions-heading" className="provisioning__hint">Sensor IDs named in your credential profiles</h4>
          {profiles.loading ? <p className="provisioning__hint">Reading credential profiles…</p>
            : profiles.list === null ? <p className="provisioning__hint">Credential profiles could not be read, so no suggestions are shown. You can still type a Sensor ID.</p>
              : suggestions.length === 0 ? <p className="provisioning__hint">No credential profile names a Sensor yet.</p>
                : (
                  <>
                    <p className="provisioning__hint" id="recurring-suggestions-hint">
                      These IDs come from credential profiles’ allowed Sensor lists. Prefer the authorized inventory when it is available.
                      {profiles.truncated ? ' Only the first 1,000 profiles were read.' : ''}
                    </p>
                    <div className="provisioning__row-actions">
                      {suggestions.map((id) => (
                        <button key={id} type="button" aria-describedby="recurring-suggestions-hint" onClick={() => { setSensorText(id); setSensorIssue(null); requestLoad(id); }}>
                          {id}
                        </button>
                      ))}
                    </div>
                  </>
                )}
        </div>
      </section>

      {confirm?.kind === 'switch' ? (
        <section className="provisioning__panel provisioning__panel--warning" role="region" aria-labelledby="recurring-switch-heading"
          onKeyDown={(event) => { if (event.key === 'Escape') cancelConfirm(); }}>
          <h3 id="recurring-switch-heading" ref={confirmHeadingRef} tabIndex={-1}>Discard unsaved changes for Sensor {loaded?.sensorId}?</h3>
          <p>Loading the saved assignments for Sensor {confirm.sensorId} from the Core discards your unsaved changes. Nothing has been saved.</p>
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" onClick={() => void startLoad(confirm.sensorId)}>Discard and load</button>
            <button type="button" className="button button--secondary" onClick={cancelConfirm}>Cancel</button>
          </div>
        </section>
      ) : null}

      {read.loading && !loaded ? (
        <PageState kind="loading" title="Loading assignments" message={`Reading the saved assignments for Sensor ${read.sensorId ?? ''}.`} />
      ) : null}
      {read.failure && !read.loading && readView ? (
        <div className="provisioning__outcome provisioning__outcome--error" data-testid="recurring-read-failure">
          <strong>{readView.title}</strong>
          <p>{readView.message}</p>
          <TechnicalDetails summary={technicalSummary(read.failure)} />
        </div>
      ) : null}
      {read.failure && !read.loading && availability ? (
        <div data-testid="recurring-read-failure">
          <FeatureAvailabilityNotice status={availability} />
          {read.failure.kind === 'unavailable' || read.failure.kind === 'invalid-response' ? (
            <button type="button" onClick={() => read.sensorId && void startLoad(read.sensorId)}>Try again</button>
          ) : null}
          <TechnicalDetails summary={technicalSummary(read.failure)} />
        </div>
      ) : null}

      {loaded && sync ? (
        <section aria-labelledby="recurring-assignments-heading" className="provisioning__stack">
          <h3 id="recurring-assignments-heading" ref={assignmentsHeadingRef} tabIndex={-1}>Assignments for Sensor {loaded.sensorId}</h3>
          {selectedSensor ? (
            <p className="provisioning__hint" data-testid="recurring-sensor-compat">
              Enrolled compatibility: {selectedSensor.roleCapabilities.length > 0
                ? selectedSensor.roleCapabilities.join(', ')
                : 'not reported on this Core tip'}.
              Runtime capability remains {selectedSensor.capabilityState}
              {selectedSensor.executionCapabilityVerified ? ' (verified)' : ' (unverified)'}.
            </p>
          ) : sensorDetail.state === 'loading' ? (
            <p className="provisioning__hint" data-testid="recurring-sensor-compat-loading">Reading Sensor compatibility from Core…</p>
          ) : null}
          <div className="provisioning__panel" data-testid="recurring-sync" data-sync-state={sync.state}>
            <dl className="provisioning__facts">
              <div><dt>Sensor sync</dt><dd><span className="status-pill status-pill--pending" data-testid="recurring-sync-pill">{sync.label}</span></dd></div>
              <div><dt>Saved version</dt><dd>{loaded.response.desiredGeneration === 0 ? 'None' : loaded.response.desiredGeneration}</dd></div>
              <div><dt>Applied by Sensor</dt><dd>{loaded.response.appliedGeneration === 0 ? 'Never' : loaded.response.appliedGeneration}</dd></div>
              <div><dt>Applied at</dt><dd>{loaded.response.appliedAt ? formatTime(loaded.response.appliedAt) : 'Never'}</dd></div>
            </dl>
            <p>{sync.detail} Applied means the Sensor accepted the schedule; it does not mean values are being collected.</p>
            <TechnicalDetails summary={`desiredGeneration ${loaded.response.desiredGeneration} · desiredChecksum ${loaded.response.desiredChecksum ?? 'none'} · appliedGeneration ${loaded.response.appliedGeneration} · appliedChecksum ${loaded.response.appliedChecksum ?? 'none'}`} />
          </div>

          <div className="provisioning__toolbar">
            <button type="button" className="button button--primary" disabled={atLimit} onClick={(event) => openForm('add', null, event.currentTarget, 'ICMP')}>
              Add ICMP assignment
            </button>
            <button type="button" className="button button--secondary" disabled={atLimit} onClick={(event) => openForm('add', null, event.currentTarget, 'SNMP')}>
              Add SNMP assignment
            </button>
          </div>
          {atLimit ? <p className="provisioning__hint">A Sensor accepts at most {RECURRING_BOUNDS.maxAssignments} assignments.</p> : null}

          <p ref={changesRef} tabIndex={-1} className={summary.dirty ? 'provisioning__note' : 'provisioning__hint'} data-testid="recurring-changes">
            {summary.dirty
              ? `Unsaved changes: ${summary.added.length} new, ${summary.changed.length} changed, ${summary.removed.length} to remove. Nothing is saved until you save.`
              : 'No unsaved changes.'}
          </p>
          {summary.dirty ? (
            <div className="provisioning__actions">
              <button type="button" ref={reviewButtonRef} className="button button--primary"
                onClick={() => { setForm(null); setOutcome(null); setConfirm({ kind: 'save' }); focusLater('confirm'); }}>
                Review and save
              </button>
              <button type="button" className="button button--secondary" onClick={discardChanges}>Discard changes</button>
            </div>
          ) : null}

          {confirm?.kind === 'save' ? (
            <section className="provisioning__panel provisioning__panel--warning" role="region" aria-labelledby="recurring-confirm-heading"
              aria-describedby="recurring-confirm-message" data-testid="recurring-confirm"
              onKeyDown={(event) => { if (event.key === 'Escape') cancelConfirm(); }}>
              <h3 id="recurring-confirm-heading" ref={confirmHeadingRef} tabIndex={-1}>Replace all assignments for Sensor {loaded.sensorId}?</h3>
              <p id="recurring-confirm-message">
                {summary.next.length === 0
                  ? `Saving removes every assignment from Sensor ${loaded.sensorId}.`
                  : `Saving replaces this Sensor’s complete assignment list with the ${summary.next.length} assignment(s) in the table. Anything not in the table is removed.`}
                {' '}Saved assignments do not start collection.
              </p>
              {summary.removed.length > 0 ? (
                <div>
                  <strong>These assignments will be removed:</strong>
                  <ul data-testid="recurring-confirm-removed">
                    {summary.removed.map((r) => (
                      <li key={r.assignmentId}>{PROTOCOL_LABELS[r.protocol]} for {deviceName(r.entityId)} ({r.assignmentId})</li>
                    ))}
                  </ul>
                </div>
              ) : null}
              {summary.added.length + summary.changed.length > 0 ? (
                <p>{summary.added.length} new and {summary.changed.length} changed assignment(s) will be saved.</p>
              ) : null}
              <div className="provisioning__actions">
                <button type="button" className="button button--primary" disabled={busy} onClick={() => void save()}>
                  {busy ? 'Saving…' : summary.removed.length > 0 ? 'Save and remove' : 'Save assignments'}
                </button>
                <button type="button" className="button button--secondary" onClick={cancelConfirm}>Cancel</button>
              </div>
            </section>
          ) : null}

          {form && f ? (
            <section className="provisioning__panel" aria-labelledby="recurring-form-heading" data-testid="recurring-form"
              onKeyDown={(event) => { if (event.key === 'Escape' && !(event.target instanceof HTMLSelectElement)) closeForm(); }}>
              <h3 id="recurring-form-heading" ref={formHeadingRef} tabIndex={-1}>
                {form.mode === 'add' ? `New ${PROTOCOL_LABELS[f.protocol]} assignment` : `Edit assignment ${f.assignmentId}`}
              </h3>
              <p className="provisioning__hint">Changes here update the unsaved list. They are sent to the Core only when you save.</p>
              {Object.keys(issues).length > 0 ? (
                <div ref={formSummaryRef} tabIndex={-1} className="provisioning__outcome provisioning__outcome--error">
                  <strong>Check these details</strong>
                  <ul>{[...ROW_FIELD_ORDER, 'form' as const].filter((k) => issues[k]).map((k) => <li key={k}>{issues[k]}</li>)}</ul>
                </div>
              ) : null}
              <form ref={formRef} className="provisioning__form" onSubmit={submitForm} noValidate autoComplete="off">
                <div className="provisioning__field">
                  <label htmlFor={FIELD_LABEL_ID('protocol')}>Protocol</label>
                  <select value={f.protocol} {...a11y('protocol', true)}
                    aria-describedby={protocolCompat === false ? 'recurring-protocol-compat' : undefined}
                    onChange={(event) => updateForm({ protocol: event.target.value === 'SNMP' ? 'SNMP' : 'ICMP' })}>
                    <option value="ICMP">{PROTOCOL_LABELS.ICMP}</option>
                    <option value="SNMP">{PROTOCOL_LABELS.SNMP}</option>
                  </select>
                  {protocolCompat === false ? (
                    <p id="recurring-protocol-compat" className="provisioning__field-error" role="status" data-testid="recurring-protocol-compat">
                      This Sensor’s enrolled role capabilities do not include {f.protocol}. Core will reject the save with ERR_RECURRING_PROTOCOL_NOT_ALLOWED unless you choose a compatible Sensor or protocol.
                    </p>
                  ) : null}
                  {errorOf('protocol')}
                </div>

                <div className="provisioning__field">
                  <label htmlFor="recurring-entity-search">Find a device</label>
                  <div className="provisioning__inline-fields">
                    <input id="recurring-entity-search" type="search" value={search.q} maxLength={128}
                      aria-describedby="recurring-entity-search-hint"
                      onChange={(event) => setSearch((s) => ({ ...s, q: event.target.value }))}
                      onKeyDown={(event) => { if (event.key === 'Enter') { event.preventDefault(); void runSearch(search.q); } }} />
                    <button type="button" onClick={() => void runSearch(search.q)} disabled={search.loading}>{search.loading ? 'Searching…' : 'Search'}</button>
                  </div>
                  <span id="recurring-entity-search-hint" className="provisioning__hint">
                    Only devices that have finished onboarding are listed. Approved devices still waiting for pre-activation checks cannot be assigned yet.
                  </span>
                </div>
                <div className="provisioning__field">
                  <label htmlFor={FIELD_LABEL_ID('entity')}>Device (required)</label>
                  <select value={f.entityId.toLowerCase()} {...a11y('entity', true, 'recurring-entity-status')} onChange={(event) => updateForm({ entityId: event.target.value })}>
                    <option value="">Choose a device</option>
                    {entityOptions.map((o) => <option key={o.id} value={o.id.toLowerCase()}>{o.label}</option>)}
                  </select>
                  <span id="recurring-entity-status" className="provisioning__hint" role="status">
                    {search.loading ? 'Searching devices…'
                      : search.failed ? 'Devices could not be searched. Try again.'
                        : search.results ? `${search.results.length} device(s) found${search.results.length === ENTITY_SEARCH_LIMIT ? '; refine the search to see others' : ''}.` : ''}
                  </span>
                  {errorOf('entity')}
                </div>

                <div className="provisioning__inline-fields">
                  <div className="provisioning__field">
                    <label htmlFor={FIELD_LABEL_ID('assignmentId')}>Assignment ID (required)</label>
                    <input type="text" value={f.assignmentId} maxLength={RECURRING_BOUNDS.maxIdLength} readOnly={form.mode === 'edit'}
                      {...a11y('assignmentId', true, `${FIELD_LABEL_ID('assignmentId')}-hint`)} onChange={(event) => updateForm({ assignmentId: event.target.value })} />
                    <span id={`${FIELD_LABEL_ID('assignmentId')}-hint`} className="provisioning__hint">
                      {form.mode === 'edit' ? 'Fixed for an existing assignment.' : `Unique on this Sensor, 1–${RECURRING_BOUNDS.maxIdLength} characters.`}
                    </span>
                    {errorOf('assignmentId')}
                  </div>
                  <div className="provisioning__field">
                    <label htmlFor={FIELD_LABEL_ID('monitorDefinitionId')}>Monitor definition ID (required)</label>
                    <input type="text" value={f.monitorDefinitionId} maxLength={RECURRING_BOUNDS.maxIdLength}
                      {...a11y('monitorDefinitionId', true, `${FIELD_LABEL_ID('monitorDefinitionId')}-hint`)} onChange={(event) => updateForm({ monitorDefinitionId: event.target.value })} />
                    <span id={`${FIELD_LABEL_ID('monitorDefinitionId')}-hint`} className="provisioning__hint">Identifies which monitor this schedule runs, 1–{RECURRING_BOUNDS.maxIdLength} characters.</span>
                    {errorOf('monitorDefinitionId')}
                  </div>
                </div>

                <div className="provisioning__inline-fields">
                  <div className="provisioning__field">
                    <label htmlFor={FIELD_LABEL_ID('schedulingClass')}>Scheduling class</label>
                    <select value={f.schedulingClass} {...a11y('schedulingClass', true)} onChange={(event) => updateForm({ schedulingClass: event.target.value })}>
                      {SCHEDULING_CLASSES.map((c) => <option key={c} value={c}>{schedulingClassLabel(c)}</option>)}
                    </select>
                    {errorOf('schedulingClass')}
                  </div>
                  <p className="provisioning__hint">Execution class: Network poll (required for ICMP and SNMP).</p>
                </div>

                <div className="provisioning__inline-fields">
                  {numberField('cadenceMs', 'cadenceMs', 'Interval (ms, required)', `${RECURRING_BOUNDS.minCadenceMs.toLocaleString('en-US')}–${RECURRING_BOUNDS.maxCadenceMs.toLocaleString('en-US')} ms (1 second to 24 hours). Now: ${formatMs(Number(f.cadenceMs))}.`)}
                  {numberField('freshnessMs', 'freshnessMs', 'Freshness window (ms, required)', `1–${RECURRING_BOUNDS.maxFreshnessMs.toLocaleString('en-US')} ms. Independent of the interval.`)}
                  {numberField('phaseVersion', 'phaseVersion', 'Phase version (required)', 'Whole number, 1 or more.')}
                  {numberField('executionTimeoutMs', 'executionTimeoutMs', 'Execution timeout (ms, required)',
                    f.protocol === 'ICMP' ? '1–10,000 ms, and at least samples × per-sample timeout.' : '1–3,600,000 ms.')}
                </div>

                {f.protocol === 'ICMP' ? (
                  <fieldset className="provisioning__inline-fields">
                    <legend>ICMP probe</legend>
                    <div className="provisioning__field">
                      <label htmlFor={FIELD_LABEL_ID('target')}>Target IP address (required)</label>
                      <input type="text" value={f.target} maxLength={RECURRING_BOUNDS.icmp.maxTargetLength} spellCheck={false}
                        {...a11y('target', true, 'recurring-target-hint')} onChange={(event) => updateForm({ target: event.target.value })} />
                      {errorOf('target')}
                    </div>
                    <div className="provisioning__field">
                      <label htmlFor={FIELD_LABEL_ID('ipVersion')}>IP version</label>
                      <select value={f.ipVersion} {...a11y('ipVersion', true)} onChange={(event) => updateForm({ ipVersion: event.target.value })}>
                        <option value="4">IPv4</option>
                        <option value="6">IPv6</option>
                      </select>
                      {errorOf('ipVersion')}
                    </div>
                    {numberField('samples', 'samples', 'Samples (required)', '1–8 echo requests per run.')}
                    {numberField('icmpTimeoutMs', 'icmpTimeoutMs', 'Per-sample timeout (ms, required)', '1–10,000 ms.')}
                    <p id="recurring-target-hint" className="provisioning__hint" data-testid="recurring-target-hint" data-endpoint-autofill={endpointAutofill.state}>
                      {targetHint} ICMP requires a literal IP address matching the IP version.
                    </p>
                  </fieldset>
                ) : (
                  <fieldset className="provisioning__inline-fields">
                    <legend>SNMP poll</legend>
                    <div className="provisioning__field">
                      <label htmlFor={FIELD_LABEL_ID('credentialProfileRef')}>Credential profile (required)</label>
                      <select value={f.credentialProfileRef} {...a11y('credentialProfileRef', true, noProfileReason ? 'recurring-credential-none' : 'recurring-credential-hint')}
                        onChange={(event) => {
                          const chosen = eligible.find((p) => p.profileId === event.target.value);
                          const version = chosen?.nonsecretParameters.version;
                          updateForm({ credentialProfileRef: event.target.value, ...(version && (RECURRING_SNMP_VERSIONS as readonly string[]).includes(version) ? { snmpVersion: version } : {}) });
                        }}>
                        <option value="">{eligible.length === 0 ? 'No eligible profile' : 'Choose a profile'}</option>
                        {eligible.map((p) => <option key={p.profileId} value={p.profileId}>{p.displayName}{p.nonsecretParameters.version ? ` (SNMP v${p.nonsecretParameters.version})` : ''}</option>)}
                      </select>
                      {noProfileReason
                        ? <span id="recurring-credential-none" className="provisioning__note">{noProfileReason}</span>
                        : <span id="recurring-credential-hint" className="provisioning__hint">Only active profiles that allow Sensor {loaded.sensorId} are listed.</span>}
                      {errorOf('credentialProfileRef')}
                    </div>
                    <div className="provisioning__field">
                      <label htmlFor={FIELD_LABEL_ID('target')}>Device management address (required)</label>
                      <input type="text" value={f.target} maxLength={RECURRING_BOUNDS.maxStringLength} spellCheck={false}
                        {...a11y('target', true, 'recurring-target-hint')} onChange={(event) => updateForm({ target: event.target.value })} />
                      {errorOf('target')}
                    </div>
                    {numberField('port', 'port', 'Port (required)', '1–65,535. SNMP usually uses 161.')}
                    <div className="provisioning__field">
                      <label htmlFor={FIELD_LABEL_ID('snmpVersion')}>SNMP version</label>
                      <select value={f.snmpVersion} {...a11y('snmpVersion', true)} onChange={(event) => updateForm({ snmpVersion: event.target.value })}>
                        {RECURRING_SNMP_VERSIONS.map((v) => <option key={v} value={v}>{`v${v}`}</option>)}
                      </select>
                      {errorOf('snmpVersion')}
                    </div>
                    <div className="provisioning__field">
                      <label htmlFor={FIELD_LABEL_ID('operation')}>Operation</label>
                      <select value={f.operation} {...a11y('operation', true)} onChange={(event) => updateForm({ operation: event.target.value })}>
                        {RECURRING_SNMP_OPERATIONS.map((op) => <option key={op} value={op}>{op}</option>)}
                      </select>
                      {errorOf('operation')}
                    </div>
                    <div className="provisioning__field">
                      <label htmlFor={FIELD_LABEL_ID('oids')}>OIDs (required)</label>
                      <textarea rows={3} value={f.oidsText} spellCheck={false} {...a11y('oids', true, `${FIELD_LABEL_ID('oids')}-hint`)}
                        onChange={(event) => updateForm({ oidsText: event.target.value })} />
                      <span id={`${FIELD_LABEL_ID('oids')}-hint`} className="provisioning__hint">One per line or separated by commas; 1–{RECURRING_BOUNDS.maxOids}.</span>
                      {errorOf('oids')}
                    </div>
                    {numberField('snmpTimeoutMs', 'snmpTimeoutMs', 'SNMP timeout (ms, required)', '1–60,000 ms.')}
                    {numberField('maxOids', 'maxOids', 'Max OIDs per request (required)', 'Positive whole number.')}
                    {numberField('maxWalkEntries', 'maxWalkEntries', 'Max walk entries (required)', 'Positive whole number.')}
                    {numberField('maxBulkRepetitions', 'maxBulkRepetitions', 'Max bulk repetitions (required)', 'Positive whole number.')}
                    {numberField('maxResults', 'maxResults', 'Max results (required)', 'Positive whole number.')}
                    {numberField('maxResultBytes', 'maxResultBytes', 'Max result size (bytes, required)', 'Positive whole number.')}
                    <p id="recurring-target-hint" className="provisioning__hint" data-testid="recurring-target-hint" data-endpoint-autofill={endpointAutofill.state}>
                      {targetHint}
                    </p>
                  </fieldset>
                )}
                <div className="provisioning__actions">
                  <button type="submit" className="button button--primary">{form.mode === 'add' ? 'Add to unsaved list' : 'Update unsaved list'}</button>
                  <button type="button" className="button button--secondary" onClick={closeForm}>Cancel</button>
                </div>
              </form>
            </section>
          ) : null}

          {working.length === 0 ? (
            <PageState kind="empty" title="No assignments" message={`Sensor ${loaded.sensorId} has no saved assignments. Add one to create a schedule.`} />
          ) : (
            <>
              <div className="provisioning__table-scroll" role="region" aria-label={`Assignments for Sensor ${loaded.sensorId}`} tabIndex={0}>
                <table className="provisioning__table" data-testid="recurring-table">
                  <caption className="sr-only">Assignments for Sensor {loaded.sensorId}, including unsaved changes</caption>
                  <thead>
                    <tr>
                      <th scope="col">Device</th><th scope="col">Monitoring</th><th scope="col">Target</th><th scope="col">Schedule</th>
                      <th scope="col">Credential profile</th><th scope="col">Status</th><th scope="col">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {visible.map((row) => {
                      const status = rowStatus(row, saved);
                      const d = row.draft;
                      const label = `${PROTOCOL_LABELS[d.protocol === 'SNMP' ? 'SNMP' : 'ICMP']} ${d.assignmentId}`;
                      return (
                        <tr key={row.key} data-assignment-id={d.assignmentId} data-status={status}>
                          <td>{entityCell(d.entityId)}</td>
                          <td>{PROTOCOL_LABELS[d.protocol === 'SNMP' ? 'SNMP' : 'ICMP']}<br /><span className="provisioning__hint">{d.assignmentId}</span></td>
                          <td><code>{assignmentTarget(d)}</code></td>
                          <td>Every {formatMs(d.cadenceMs)}<br /><span className="provisioning__hint">Fresh for {formatMs(d.freshnessMs)} · {schedulingClassLabel(d.schedulingClass)}</span></td>
                          <td>{d.protocol === 'ICMP' ? 'Not needed' : profileName(d.credentialProfileRef) ?? <>Profile not found<br /><code className="provisioning__hint">{d.credentialProfileRef}</code></>}</td>
                          <td>{ROW_STATUS_LABELS[status]}</td>
                          <td>
                            <div className="provisioning__row-actions">
                              {status === 'removing' ? (
                                <button type="button" onClick={() => restoreRow(row)}>Keep<span className="sr-only"> {label}</span></button>
                              ) : (
                                <>
                                  <button type="button" onClick={(event) => openForm('edit', row, event.currentTarget)}>Edit<span className="sr-only"> {label}</span></button>
                                  <button type="button" onClick={() => removeRow(row)}>Remove<span className="sr-only"> {label}</span></button>
                                </>
                              )}
                            </div>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
              {pageCount > 1 ? (
                <div className="provisioning__pager" role="group" aria-label="Assignment pages">
                  <button type="button" disabled={safePage === 0} onClick={() => setPage(Math.max(0, safePage - 1))}>Previous</button>
                  <span>Page {safePage + 1} of {pageCount}</span>
                  <button type="button" disabled={safePage >= pageCount - 1} onClick={() => setPage(Math.min(pageCount - 1, safePage + 1))}>Next</button>
                </div>
              ) : null}
            </>
          )}
        </section>
      ) : null}
    </div>
  );
};
