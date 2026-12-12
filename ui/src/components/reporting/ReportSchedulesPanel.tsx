import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { availabilityFromRead, type FeatureStatus } from '../../platform/feature-availability';
import { readDataState, technicalSummary } from '../../platform/provisioning-vm';
import {
  REPORT_PAGE_LIMIT,
  RRULE_MAX,
  TIMEZONE_MAX,
  allowedObligationTransitions,
  createReportObligation,
  isCoreFailure,
  listReportObligations,
  transitionReportObligation,
  updateReportObligation,
  type BareListPage,
  type ObligationTransition,
  type ReportDefinitionRecord,
  type ReportObligationRecord,
} from '../../platform/reporting-client';
import {
  EMPTY_SCHEDULE_DRAFT,
  OBLIGATION_TRANSITION_LABELS,
  formatTimestamp,
  obligationStateLabel,
  reportingFailure,
  scheduleFieldIssues,
  type ScheduleField,
  type ScheduleFormDraft,
} from '../../platform/reporting-vm';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { OutcomeNotice, ReadStatus } from '../provisioning/ProvisioningStatus';
import { fieldWiring, focusFirstInvalid } from './reporting-form';

/** Source fact at the integrated Core: obligations are stored, but nothing starts runs from them. */
const SCHEDULE_EXECUTION: FeatureStatus = {
  availability: 'pending',
  title: 'Saved schedules do not start runs yet',
  detail: 'Your Core records these schedules, but this release does not start report runs from them or send reports to anyone. Use Run now on the Reports tab to produce a file.',
  code: null,
};

type FormMode = { kind: 'create' } | { kind: 'edit'; ob: ReportObligationRecord };
type Outcome = { tone: 'success' | 'error'; title?: string; message: string; technical: string | null };

interface ReportSchedulesPanelProps {
  session: CoreApiSession;
  tenantId: string;
  definitions: readonly ReportDefinitionRecord[];
}

export const ReportSchedulesPanel: React.FC<ReportSchedulesPanelProps> = ({ session, tenantId, definitions }) => {
  const [page, setPage] = useState(1);
  const [listKey, setListKey] = useState(0);
  const [list, setList] = useState<{ loading: boolean; failure: CoreFailure | null; page: BareListPage<ReportObligationRecord> | null; everLoaded: boolean }>(
    { loading: true, failure: null, page: null, everLoaded: false },
  );
  const [mode, setMode] = useState<FormMode | null>(null);
  const [draft, setDraft] = useState<ScheduleFormDraft>(EMPTY_SCHEDULE_DRAFT);
  const [issues, setIssues] = useState<Partial<Record<ScheduleField, string>>>({});
  const [busy, setBusy] = useState(false);
  const [cancelling, setCancelling] = useState<ReportObligationRecord | null>(null);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);
  const returnFocus = useRef<HTMLElement | null>(null);
  const formHeadingRef = useRef<HTMLHeadingElement>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const formRef = useRef<HTMLFormElement>(null);

  const nameOf = (id: string): string => definitions.find((d) => d.reportDefId === id)?.name ?? 'Report not on the loaded page';

  useEffect(() => {
    const controller = new AbortController();
    setList((current) => ({ ...current, loading: true, failure: null }));
    listReportObligations(session, tenantId, { page, limit: REPORT_PAGE_LIMIT }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setList((current) => (isCoreFailure(next)
        ? { loading: false, failure: next, page: null, everLoaded: current.everLoaded }
        : { loading: false, failure: null, page: next.value, everLoaded: true }));
    });
    return () => controller.abort();
  }, [session, tenantId, page, listKey]);

  useEffect(() => {
    if (mode) formHeadingRef.current?.focus();
  }, [mode]);
  useEffect(() => {
    if (cancelling) confirmHeadingRef.current?.focus();
  }, [cancelling]);
  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  const reload = () => setListKey((k) => k + 1);
  const finish = (next: Outcome) => {
    setOutcome(next);
    setFocusOutcome((n) => n + 1);
  };
  const failed = (failure: CoreFailure, action: Parameters<typeof reportingFailure>[1], keepForm: boolean) => {
    const copy = reportingFailure(failure, action);
    if (copy.action === 'reload') {
      reload();
      setMode(null);
    } else if (!keepForm) {
      setMode(null);
    }
    finish({ tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(failure) });
  };

  const openForm = (next: FormMode, trigger: HTMLElement) => {
    returnFocus.current = trigger;
    setCancelling(null);
    setOutcome(null);
    setIssues({});
    setDraft(next.kind === 'edit'
      ? { reportDefId: next.ob.reportDefId, rrule: next.ob.rrule, timezone: next.ob.timezone }
      : { ...EMPTY_SCHEDULE_DRAFT, reportDefId: definitions[0]?.reportDefId ?? '' });
    setMode(next);
  };
  const closeForm = () => {
    setMode(null);
    setIssues({});
    returnFocus.current?.focus();
  };
  const update = (patch: Partial<ScheduleFormDraft>) => {
    setDraft((current) => ({ ...current, ...patch }));
    setIssues({});
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!mode || busy) return;
    const found = scheduleFieldIssues(draft, mode.kind === 'create');
    if (Object.keys(found).length > 0) {
      setIssues(found);
      focusFirstInvalid(formRef.current, formHeadingRef.current);
      return;
    }
    setOutcome(null);
    if (mode.kind === 'edit') {
      const patch: { rrule?: string; timezone?: string } = {};
      if (draft.rrule.trim() !== mode.ob.rrule) patch.rrule = draft.rrule;
      if (draft.timezone.trim() !== mode.ob.timezone) patch.timezone = draft.timezone;
      if (Object.keys(patch).length === 0) {
        finish({ tone: 'error', title: 'No changes to save', message: 'You have not changed anything. Nothing was sent.', technical: null });
        return;
      }
      setBusy(true);
      const result = await updateReportObligation(session, tenantId, mode.ob.obligationId, mode.ob.version, patch);
      setBusy(false);
      if (isCoreFailure(result)) {
        failed(result, 'update-schedule', true);
        return;
      }
      setMode(null);
      reload();
      finish({ tone: 'success', message: `The schedule for "${nameOf(result.value.reportDefId)}" was saved.`, technical: `schedule ${result.value.obligationId} · version ${result.value.version}` });
      return;
    }
    setBusy(true);
    const result = await createReportObligation(session, tenantId, { reportDefId: draft.reportDefId, rrule: draft.rrule, timezone: draft.timezone });
    setBusy(false);
    if (isCoreFailure(result)) {
      failed(result, 'create-schedule', true);
      return;
    }
    setMode(null);
    reload();
    finish({ tone: 'success', message: `A schedule for "${nameOf(result.value.reportDefId)}" was saved. It does not start runs on its own yet.`, technical: `schedule ${result.value.obligationId} · version ${result.value.version}` });
  };

  const transition = async (ob: ReportObligationRecord, action: ObligationTransition) => {
    if (busy) return;
    setBusy(true);
    setOutcome(null);
    const result = await transitionReportObligation(session, tenantId, ob.obligationId, ob.version, action);
    setBusy(false);
    setCancelling(null);
    if (isCoreFailure(result)) {
      failed(result, action, false);
      return;
    }
    reload();
    finish({
      tone: 'success',
      message: `The schedule for "${nameOf(result.value.reportDefId)}" is now ${obligationStateLabel(result.value.state).toLowerCase()}.`,
      technical: `schedule ${result.value.obligationId} · state ${result.value.state} · version ${result.value.version}`,
    });
  };

  const cancelConfirm = () => {
    setCancelling(null);
    returnFocus.current?.focus();
  };

  if (!list.everLoaded && list.failure && (list.failure.kind === 'not-found' || list.failure.kind === 'forbidden')) {
    return (
      <div className="provisioning__stack" data-testid="reporting-schedules-unavailable">
        <FeatureAvailabilityNotice status={availabilityFromRead('Report schedules', list.failure)} />
        <div className="provisioning__toolbar"><button type="button" onClick={reload}>Try again</button></div>
      </div>
    );
  }

  const { a11y, error } = fieldWiring('reporting-schedule', issues);
  const state = readDataState({ loading: list.loading, failure: list.failure, itemCount: list.page ? list.page.items.length : null }, 'collection');

  return (
    <div className="provisioning__stack">
      <FeatureAvailabilityNotice status={SCHEDULE_EXECUTION} />
      <div className="provisioning__toolbar">
        <button type="button" className="button button--primary" disabled={definitions.length === 0}
          onClick={(event) => openForm({ kind: 'create' }, event.currentTarget)}>
          New schedule
        </button>
        <button type="button" onClick={reload}>Refresh</button>
      </div>

      {outcome ? (
        <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message} technical={outcome.technical} testId="reporting-schedule-outcome" />
      ) : null}

      {cancelling ? (
        <section className="provisioning__panel provisioning__panel--warning" role="region"
          aria-labelledby="reporting-schedule-cancel-heading" aria-describedby="reporting-schedule-cancel-message"
          onKeyDown={(event) => { if (event.key === 'Escape') cancelConfirm(); }}>
          <h3 id="reporting-schedule-cancel-heading" ref={confirmHeadingRef} tabIndex={-1}>Cancel the schedule for “{nameOf(cancelling.reportDefId)}”?</h3>
          <p id="reporting-schedule-cancel-message">A cancelled schedule cannot be resumed or edited. The report itself and its earlier runs are kept.</p>
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" disabled={busy} onClick={() => transition(cancelling, 'cancel')}>
              {busy ? 'Cancelling…' : 'Cancel schedule'}
            </button>
            <button type="button" className="button button--secondary" onClick={cancelConfirm}>Keep schedule</button>
          </div>
        </section>
      ) : null}

      {mode ? (
        <section className="provisioning__panel" aria-labelledby="reporting-schedule-form-heading"
          onKeyDown={(event) => { if (event.key === 'Escape' && !(event.target instanceof HTMLSelectElement)) closeForm(); }}>
          <h3 id="reporting-schedule-form-heading" ref={formHeadingRef} tabIndex={-1}>
            {mode.kind === 'create' ? 'New schedule' : `Edit schedule for “${nameOf(mode.ob.reportDefId)}”`}
          </h3>
          <form ref={formRef} className="provisioning__form" onSubmit={submit} noValidate autoComplete="off">
            {mode.kind === 'create' ? (
              <div className="provisioning__field">
                <label htmlFor="reporting-schedule-report">Report</label>
                <select id="reporting-schedule-report" value={draft.reportDefId} {...a11y('reportDefId', true)} onChange={(event) => update({ reportDefId: event.target.value })}>
                  {definitions.map((def) => <option key={def.reportDefId} value={def.reportDefId}>{`${def.name} (${def.format})`}</option>)}
                </select>
                {error('reportDefId')}
              </div>
            ) : null}
            <div className="provisioning__field">
              <label htmlFor="reporting-schedule-rrule">Recurrence rule (required)</label>
              <input id="reporting-schedule-rrule" type="text" value={draft.rrule} maxLength={RRULE_MAX} {...a11y('rrule', true, 'reporting-schedule-rrule-hint')}
                onChange={(event) => update({ rrule: event.target.value })} />
              <span id="reporting-schedule-rrule-hint" className="provisioning__hint">
                iCalendar RRULE, for example FREQ=WEEKLY;BYDAY=MO;BYHOUR=7 for Mondays at 07:00.
              </span>
              {error('rrule')}
            </div>
            <div className="provisioning__field">
              <label htmlFor="reporting-schedule-timezone">Time zone (required)</label>
              <input id="reporting-schedule-timezone" type="text" value={draft.timezone} maxLength={TIMEZONE_MAX} {...a11y('timezone', true)}
                onChange={(event) => update({ timezone: event.target.value })} />
              {error('timezone')}
            </div>
            <p className="provisioning__hint">Delivery: the file is kept on your Core for download. Sending to recipients is not available.</p>
            <div className="provisioning__actions">
              <button type="submit" className="button button--primary" disabled={busy}>
                {busy ? 'Saving…' : mode.kind === 'create' ? 'Save schedule' : 'Save changes'}
              </button>
              <button type="button" className="button button--secondary" onClick={closeForm}>Cancel</button>
            </div>
          </form>
        </section>
      ) : null}

      <section aria-labelledby="reporting-schedule-list-heading">
        <h2 id="reporting-schedule-list-heading" tabIndex={-1}>Schedules</h2>
        <ReadStatus
          state={state}
          failure={list.failure}
          scope="collection"
          loadingTitle="Loading schedules"
          emptyTitle="No schedules"
          emptyMessage="The server returned no report schedules for your tenant."
          onRetry={reload}
          copy={list.failure ? reportingFailure(list.failure, 'read') : undefined}
        />
        {state === 'normal' && list.page ? (
          <div className="provisioning__table-scroll" role="region" aria-label="Report schedules table" tabIndex={0}><table className="provisioning__table">
            <caption className="sr-only">Report schedules</caption>
            <thead>
              <tr><th scope="col">Report</th><th scope="col">Recurrence</th><th scope="col">Time zone</th><th scope="col">Status</th><th scope="col">Owner</th><th scope="col">Updated</th><th scope="col">Actions</th></tr>
            </thead>
            <tbody>
              {list.page.items.map((ob) => {
                const actions = allowedObligationTransitions(ob.state);
                return (
                  <tr key={ob.obligationId} data-obligation-id={ob.obligationId} data-state={ob.state}>
                    <td>{nameOf(ob.reportDefId)}</td>
                    <td><code>{ob.rrule}</code></td>
                    <td>{ob.timezone}</td>
                    <td>{obligationStateLabel(ob.state)}</td>
                    <td>{ob.ownerPrincipal}</td>
                    <td>{formatTimestamp(ob.updatedAt)}</td>
                    <td>
                      {actions.length === 0 ? 'No actions' : (
                        <div className="provisioning__row-actions">
                          <button type="button" disabled={busy} onClick={(event) => openForm({ kind: 'edit', ob }, event.currentTarget)}>
                            Edit<span className="sr-only"> schedule for {nameOf(ob.reportDefId)}</span>
                          </button>
                          {actions.map((action) => (
                            <button key={action} type="button" disabled={busy} onClick={(event) => {
                              returnFocus.current = event.currentTarget;
                              if (action === 'cancel') {
                                setMode(null);
                                setOutcome(null);
                                setCancelling(ob);
                              } else {
                                void transition(ob, action);
                              }
                            }}>
                              {OBLIGATION_TRANSITION_LABELS[action]}<span className="sr-only"> for {nameOf(ob.reportDefId)}</span>
                            </button>
                          ))}
                        </div>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table></div>
        ) : null}
        {list.page && (page > 1 || list.page.mayHaveMore) ? (
          <div className="provisioning__pager" role="group" aria-label="Schedule pages">
            <button type="button" disabled={page <= 1 || list.loading} onClick={() => setPage((p) => p - 1)}>Previous</button>
            <span>Page {page}</span>
            <button type="button" disabled={!list.page.mayHaveMore || list.loading} onClick={() => setPage((p) => p + 1)}>Next</button>
          </div>
        ) : null}
      </section>
    </div>
  );
};
