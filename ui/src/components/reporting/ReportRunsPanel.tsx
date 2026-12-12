import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { availabilityFromRead } from '../../platform/feature-availability';
import { readDataState, technicalSummary } from '../../platform/provisioning-vm';
import {
  REPORT_PAGE_LIMIT,
  RUN_CANCEL_REASON_MAX,
  RUN_POLL_INTERVAL_MS,
  RUN_POLL_MAX_ATTEMPTS,
  cancelReportRun,
  downloadReportArtifact,
  getReportRun,
  isCoreFailure,
  isTerminalRunState,
  listReportRuns,
  pollReportRun,
  revokeReportArtifact,
  startReportRun,
  type BareListPage,
  type ReportDefinitionRecord,
  type ReportRunRecord,
} from '../../platform/reporting-client';
import {
  downloadOutcome,
  formatBytes,
  formatTimestamp,
  localInputToIso,
  reportTypeLabel,
  reportingFailure,
  runEvidenceNote,
  runFieldIssues,
  runHasArtifact,
  runIsCancellable,
  runQualityFacts,
  runStateLabel,
  technicalRunSummary,
  type RunField,
  type RunFormDraft,
} from '../../platform/reporting-vm';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { OutcomeNotice, ReadStatus, TechnicalDetails } from '../provisioning/ProvisioningStatus';
import { fieldWiring, focusFirstInvalid, saveArtifact } from './reporting-form';

type Outcome = { tone: 'success' | 'error'; title?: string; message: string; technical: string | null; testId: string };
type Tracked = { run: ReportRunRecord; polling: boolean; capReached: boolean; pollFailure: CoreFailure | null };

const POLL_SECONDS = Math.round((RUN_POLL_INTERVAL_MS * RUN_POLL_MAX_ATTEMPTS) / 1000);

interface ReportRunsPanelProps {
  session: CoreApiSession;
  tenantId: string;
  definitions: readonly ReportDefinitionRecord[];
  runRequest: { definitionId: string; nonce: number } | null;
}

export const ReportRunsPanel: React.FC<ReportRunsPanelProps> = ({ session, tenantId, definitions, runRequest }) => {
  const [page, setPage] = useState(1);
  const [listKey, setListKey] = useState(0);
  const [list, setList] = useState<{ loading: boolean; failure: CoreFailure | null; page: BareListPage<ReportRunRecord> | null; everLoaded: boolean }>(
    { loading: true, failure: null, page: null, everLoaded: false },
  );
  const [form, setForm] = useState<RunFormDraft | null>(null);
  const [issues, setIssues] = useState<Partial<Record<RunField, string>>>({});
  const [busy, setBusy] = useState(false);
  const [tracked, setTracked] = useState<Tracked | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [cancelling, setCancelling] = useState<ReportRunRecord | null>(null);
  const [cancelReason, setCancelReason] = useState('');
  const [revoking, setRevoking] = useState<ReportRunRecord | null>(null);
  const [downloading, setDownloading] = useState<string | null>(null);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);
  const [focusDetail, setFocusDetail] = useState(0);
  const returnFocus = useRef<HTMLElement | null>(null);
  const formHeadingRef = useRef<HTMLHeadingElement>(null);
  const formRef = useRef<HTMLFormElement>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const detailHeadingRef = useRef<HTMLHeadingElement>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement>(null);
  const selectedIdRef = useRef<string | null>(null);

  const nameOf = (id: string): string => definitions.find((d) => d.reportDefId === id)?.name ?? 'Report not on the loaded page';
  const typeOf = (id: string): string | null => {
    const def = definitions.find((d) => d.reportDefId === id);
    return def ? reportTypeLabel(def.type) : null;
  };

  useEffect(() => {
    const controller = new AbortController();
    setList((current) => ({ ...current, loading: true, failure: null }));
    listReportRuns(session, tenantId, { page, limit: REPORT_PAGE_LIMIT }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setList((current) => (isCoreFailure(next)
        ? { loading: false, failure: next, page: null, everLoaded: current.everLoaded }
        : { loading: false, failure: null, page: next.value, everLoaded: true }));
    });
    return () => controller.abort();
  }, [session, tenantId, page, listKey]);

  const [focusForm, setFocusForm] = useState(0);
  const openForm = (definitionId: string) => {
    setOutcome(null);
    setIssues({});
    setForm({ definitionId, from: '', to: '' });
    setFocusForm((n) => n + 1);
  };

  useEffect(() => {
    if (runRequest) openForm(runRequest.definitionId);
  }, [runRequest]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    if (focusForm > 0) formHeadingRef.current?.focus();
  }, [focusForm]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);
  useEffect(() => {
    if (focusDetail > 0) detailHeadingRef.current?.focus();
  }, [focusDetail]);
  useEffect(() => {
    if (cancelling || revoking) confirmHeadingRef.current?.focus();
  }, [cancelling, revoking]);

  const trackedRunId = tracked?.run.runId ?? null;
  const shouldPoll = tracked !== null && tracked.polling && !isTerminalRunState(tracked.run.state);
  // Bounded poll: one read per interval, at most RUN_POLL_MAX_ATTEMPTS, aborted on unmount or selection change.
  useEffect(() => {
    if (!shouldPoll || !tracked) return undefined;
    const controller = new AbortController();
    const runId = tracked.run.runId;
    pollReportRun(session, tenantId, tracked.run, {
      signal: controller.signal,
      onUpdate: (run) => {
        if (selectedIdRef.current === runId) setTracked((current) => (current && current.run.runId === runId ? { ...current, run } : current));
      },
    }).then((result) => {
      if (controller.signal.aborted || selectedIdRef.current !== runId) return;
      if (result.kind === 'terminal') {
        setTracked({ run: result.run, polling: false, capReached: false, pollFailure: null });
        setListKey((k) => k + 1);
      } else if (result.kind === 'cap-reached') {
        setTracked({ run: result.run, polling: false, capReached: true, pollFailure: null });
      } else if (result.kind === 'failed') {
        setTracked((current) => (current ? { ...current, polling: false, pollFailure: result.failure } : current));
      }
    });
    return () => controller.abort();
  }, [session, tenantId, trackedRunId, shouldPoll]); // eslint-disable-line react-hooks/exhaustive-deps

  const track = (run: ReportRunRecord) => {
    selectedIdRef.current = run.runId;
    setTracked({ run, polling: !isTerminalRunState(run.state), capReached: false, pollFailure: null });
  };

  const say = (next: Outcome) => {
    setOutcome(next);
    setFocusOutcome((n) => n + 1);
  };

  const openDetail = async (runId: string, trigger: HTMLElement) => {
    returnFocus.current = trigger;
    selectedIdRef.current = runId;
    setCancelling(null);
    setOutcome(null);
    setDetailLoading(true);
    const result = await getReportRun(session, tenantId, runId);
    if (selectedIdRef.current !== runId) return;
    setDetailLoading(false);
    if (isCoreFailure(result)) {
      setTracked(null);
      const copy = reportingFailure(result, 'read');
      say({ tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(result), testId: 'reporting-run-outcome' });
      return;
    }
    track(result.value);
    setFocusDetail((n) => n + 1);
  };

  const closeDetail = () => {
    selectedIdRef.current = null;
    setTracked(null);
    setCancelling(null);
    setRevoking(null);
    returnFocus.current?.focus();
  };

  const submitRun = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!form || busy) return;
    const found = runFieldIssues(form);
    if (Object.keys(found).length > 0) {
      setIssues(found);
      focusFirstInvalid(formRef.current, formHeadingRef.current);
      return;
    }
    setBusy(true);
    setOutcome(null);
    const result = await startReportRun(session, tenantId, {
      definitionId: form.definitionId,
      from: localInputToIso(form.from),
      to: localInputToIso(form.to),
    });
    setBusy(false);
    if (isCoreFailure(result)) {
      const copy = reportingFailure(result, 'start-run');
      say({ tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(result), testId: 'reporting-run-outcome' });
      return;
    }
    setForm(null);
    track(result.value);
    setListKey((k) => k + 1);
    setFocusDetail((n) => n + 1);
  };

  const download = async (run: ReportRunRecord) => {
    if (downloading) return;
    setDownloading(run.runId);
    setOutcome(null);
    const expected = tracked?.run.runId === run.runId ? tracked.run.artifact?.sha256 ?? null : run.artifact?.sha256 ?? null;
    const result = await downloadReportArtifact(session, tenantId, run.runId, expected);
    setDownloading(null);
    if (result.kind === 'ok') {
      saveArtifact(result.bytes, result.mediaType, result.filename);
    }
    const copy = downloadOutcome(result);
    const technical = result.kind === 'checksum-mismatch'
      ? `expected sha256 ${result.expected} · received ${result.actual} · ${result.sizeBytes} bytes`
      : result.kind === 'ok' ? `run ${run.runId} · ${result.filename} · ${result.sizeBytes} bytes · checksum ${result.checksum}`
        : result.kind === 'unsupported-type' ? `content-type ${result.mediaType || 'missing'}`
          : technicalSummary(result);
    say({ tone: copy.tone, title: copy.title, message: copy.message, technical, testId: 'reporting-download-outcome' });
  };

  const confirmCancel = async () => {
    if (!cancelling || busy) return;
    const target = cancelling;
    setBusy(true);
    const result = await cancelReportRun(session, tenantId, target.runId, target.version, cancelReason.trim() || null);
    setBusy(false);
    setCancelling(null);
    setCancelReason('');
    if (!isCoreFailure(result)) {
      track(result.value);
      setListKey((k) => k + 1);
      say({ tone: 'success', message: `The run was ${runStateLabel(result.value.state).toLowerCase()} by the Core. No file will be produced for it.`, technical: technicalRunSummary(result.value), testId: 'reporting-run-outcome' });
      return;
    }
    const copy = reportingFailure(result, 'cancel-run');
    if (copy.action === 'reload') {
      const fresh = await getReportRun(session, tenantId, target.runId);
      if (!isCoreFailure(fresh) && selectedIdRef.current === target.runId) track(fresh.value);
      setListKey((k) => k + 1);
    }
    say({ tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(result), testId: 'reporting-run-outcome' });
  };

  const cancelConfirm = () => {
    setCancelling(null);
    setCancelReason('');
    returnFocus.current?.focus();
  };

  const confirmRevoke = async () => {
    if (!revoking || busy) return;
    const target = revoking;
    setBusy(true);
    const result = await revokeReportArtifact(session, tenantId, target.runId);
    setBusy(false);
    setRevoking(null);
    if (result.kind === 'ok') {
      const fresh = await getReportRun(session, tenantId, target.runId);
      if (!isCoreFailure(fresh) && selectedIdRef.current === target.runId) track(fresh.value);
      setListKey((k) => k + 1);
      say({
        tone: 'success',
        title: 'Report file revoked',
        message: 'The stored file was revoked. Further downloads for this run will fail until you run the report again.',
        technical: `run ${target.runId}`,
        testId: 'reporting-revoke-outcome',
      });
      return;
    }
    const copy = reportingFailure(result, 'revoke-artifact');
    say({ tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(result), testId: 'reporting-revoke-outcome' });
  };

  const cancelRevoke = () => {
    setRevoking(null);
    returnFocus.current?.focus();
  };

  const { a11y, error } = fieldWiring('reporting-run', issues);
  const updateForm = (patch: Partial<RunFormDraft>) => {
    setForm((current) => (current ? { ...current, ...patch } : current));
    setIssues({});
  };

  if (!list.everLoaded && list.failure && (list.failure.kind === 'not-found' || list.failure.kind === 'forbidden')) {
    return (
      <div className="provisioning__stack" data-testid="reporting-runs-unavailable">
        <FeatureAvailabilityNotice status={availabilityFromRead('Report runs', list.failure)} />
        <div className="provisioning__toolbar"><button type="button" onClick={() => setListKey((k) => k + 1)}>Try again</button></div>
      </div>
    );
  }

  const state = readDataState({ loading: list.loading, failure: list.failure, itemCount: list.page ? list.page.items.length : null }, 'collection');
  const run = tracked?.run ?? null;
  const facts = run ? runQualityFacts(run) : [];
  const note = run ? runEvidenceNote(run) : null;

  return (
    <div className="provisioning__stack">
      <div className="provisioning__toolbar">
        <button type="button" className="button button--primary" disabled={definitions.length === 0}
          onClick={(event) => {
            returnFocus.current = event.currentTarget;
            openForm(definitions[0]?.reportDefId ?? '');
          }}>
          New run
        </button>
        <button type="button" onClick={() => setListKey((k) => k + 1)}>Refresh</button>
      </div>
      {definitions.length === 0 ? <p className="provisioning__hint">Create a report on the Reports tab before running it.</p> : null}

      {outcome ? (
        <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message} technical={outcome.technical} testId={outcome.testId} />
      ) : null}

      {form ? (
        <section className="provisioning__panel" aria-labelledby="reporting-run-form-heading"
          onKeyDown={(event) => { if (event.key === 'Escape' && !(event.target instanceof HTMLSelectElement)) { setForm(null); returnFocus.current?.focus(); } }}>
          <h3 id="reporting-run-form-heading" ref={formHeadingRef} tabIndex={-1}>Run a report</h3>
          <form ref={formRef} className="provisioning__form" onSubmit={submitRun} noValidate autoComplete="off">
            <div className="provisioning__field">
              <label htmlFor="reporting-run-definition">Report</label>
              <select id="reporting-run-definition" value={form.definitionId} {...a11y('definitionId', true)} onChange={(event) => updateForm({ definitionId: event.target.value })}>
                {definitions.map((def) => <option key={def.reportDefId} value={def.reportDefId}>{`${def.name} (${def.format})`}</option>)}
              </select>
              {error('definitionId')}
            </div>
            <div className="provisioning__inline-fields">
              <div className="provisioning__field">
                <label htmlFor="reporting-run-from">Period start (optional)</label>
                <input id="reporting-run-from" type="datetime-local" value={form.from} {...a11y('from', false, 'reporting-run-period-hint')}
                  onChange={(event) => updateForm({ from: event.target.value })} />
                {error('from')}
              </div>
              <div className="provisioning__field">
                <label htmlFor="reporting-run-to">Period end (optional)</label>
                <input id="reporting-run-to" type="datetime-local" value={form.to} {...a11y('to', false, 'reporting-run-period-hint')}
                  onChange={(event) => updateForm({ to: event.target.value })} />
                {error('to')}
              </div>
            </div>
            <span id="reporting-run-period-hint" className="provisioning__hint">
              In your local time. Leave both empty for the last 7 days. The period can be at most 90 days.
            </span>
            <div className="provisioning__actions">
              <button type="submit" className="button button--primary" disabled={busy}>{busy ? 'Starting…' : 'Run report'}</button>
              <button type="button" className="button button--secondary" onClick={() => { setForm(null); returnFocus.current?.focus(); }}>Cancel</button>
            </div>
          </form>
        </section>
      ) : null}

      {cancelling ? (
        <section className="provisioning__panel provisioning__panel--warning" role="region"
          aria-labelledby="reporting-run-cancel-heading" aria-describedby="reporting-run-cancel-message"
          onKeyDown={(event) => { if (event.key === 'Escape') cancelConfirm(); }}>
          <h3 id="reporting-run-cancel-heading" ref={confirmHeadingRef} tabIndex={-1}>Cancel this run of “{nameOf(cancelling.reportDefId)}”?</h3>
          <p id="reporting-run-cancel-message">The Core stops this run and no file is produced. A cancelled run cannot be restarted; run the report again instead.</p>
          <div className="provisioning__form">
            <div className="provisioning__field">
              <label htmlFor="reporting-run-cancel-reason">Reason (optional)</label>
              <textarea id="reporting-run-cancel-reason" rows={2} maxLength={RUN_CANCEL_REASON_MAX} value={cancelReason}
                onChange={(event) => setCancelReason(event.target.value)} />
            </div>
          </div>
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" disabled={busy} onClick={confirmCancel}>{busy ? 'Cancelling…' : 'Cancel run'}</button>
            <button type="button" className="button button--secondary" onClick={cancelConfirm}>Keep running</button>
          </div>
        </section>
      ) : null}

      {revoking ? (
        <section className="provisioning__panel provisioning__panel--warning" role="region"
          aria-labelledby="reporting-run-revoke-heading" aria-describedby="reporting-run-revoke-message" data-testid="reporting-revoke-confirm"
          onKeyDown={(event) => { if (event.key === 'Escape') cancelRevoke(); }}>
          <h3 id="reporting-run-revoke-heading" ref={confirmHeadingRef} tabIndex={-1}>Revoke the stored file for “{nameOf(revoking.reportDefId)}”?</h3>
          <p id="reporting-run-revoke-message">
            Requires manage-reports permission. After revoke, downloads for this run fail with an expired/revoked response until you run the report again. The run record remains.
          </p>
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" disabled={busy} onClick={() => void confirmRevoke()}>
              {busy ? 'Revoking…' : 'Confirm revoke'}
            </button>
            <button type="button" className="button button--secondary" onClick={cancelRevoke}>Keep file</button>
          </div>
        </section>
      ) : null}

      {detailLoading ? <p className="provisioning__hint" role="status">Loading run…</p> : null}

      {run ? (
        <section className="provisioning__panel" aria-labelledby="reporting-run-detail-heading" data-testid="reporting-run-detail" data-run-state={run.state}
          onKeyDown={(event) => { if (event.key === 'Escape' && !cancelling && !revoking) closeDetail(); }}>
          <h3 id="reporting-run-detail-heading" ref={detailHeadingRef} tabIndex={-1}>
            {nameOf(run.reportDefId)}: {runStateLabel(run.state)}
          </h3>
          {tracked?.polling ? (
            <p className="provisioning__note" role="status" data-testid="reporting-run-polling">
              Your Core is still producing this report. This page checks every {Math.round(RUN_POLL_INTERVAL_MS / 1000)} seconds for up to
              {' '}{POLL_SECONDS} seconds.
            </p>
          ) : null}
          {tracked?.capReached ? (
            <p className="provisioning__note" data-testid="reporting-run-cap">
              Still not finished after {POLL_SECONDS} seconds, so this page stopped checking. Use Check again to look later.
            </p>
          ) : null}
          {tracked?.pollFailure ? (
            <p className="provisioning__note" data-testid="reporting-run-poll-failed">
              The latest status could not be read, so checking stopped. The status shown may be out of date.
            </p>
          ) : null}
          {note ? <p className="provisioning__note" data-testid="reporting-run-note">{note}</p> : null}
          <dl className="provisioning__facts">
            <div><dt>Status</dt><dd data-run-state={run.state}>{runStateLabel(run.state)}</dd></div>
            {typeOf(run.reportDefId) ? <div><dt>Report type</dt><dd>{typeOf(run.reportDefId)}</dd></div> : null}
            <div><dt>Requested</dt><dd>{formatTimestamp(run.createdAt)}</dd></div>
            <div><dt>Requested by</dt><dd>{run.requestedBy}</dd></div>
            <div><dt>Report version used</dt><dd>{run.definitionVersionNo}</dd></div>
            {run.artifact ? (
              <>
                <div><dt>File</dt><dd>{run.artifact.format} · {formatBytes(run.artifact.sizeBytes)}</dd></div>
                <div><dt>File available until</dt><dd>{formatTimestamp(run.artifact.expiresAt)}</dd></div>
              </>
            ) : null}
          </dl>
          {facts.length > 0 ? (
            <>
              <h4>How this report was evaluated</h4>
              <dl className="provisioning__facts" data-testid="reporting-run-quality">
                {facts.map((fact) => (
                  <div key={fact.key} data-quality-key={fact.key} data-unevaluated={fact.unevaluated ? 'true' : 'false'}>
                    <dt>{fact.label}</dt><dd>{fact.value}</dd>
                  </div>
                ))}
              </dl>
              <p className="provisioning__hint">Report values themselves are in the downloaded file; this screen does not recalculate them.</p>
            </>
          ) : null}
          <div className="provisioning__actions">
            {runHasArtifact(run) ? (
              <button type="button" className="button button--primary" disabled={downloading !== null} onClick={() => download(run)}>
                {downloading === run.runId ? 'Downloading…' : `Download ${run.artifact?.format ?? 'file'}`}
              </button>
            ) : null}
            {run.artifact?.state === 'AVAILABLE' ? (
              <button type="button" className="button button--secondary" data-testid="reporting-revoke" onClick={(event) => {
                returnFocus.current = event.currentTarget;
                setOutcome(null);
                setCancelling(null);
                setRevoking(run);
              }}>Revoke file…</button>
            ) : null}
            {tracked?.capReached || tracked?.pollFailure ? (
              <button type="button" className="button button--secondary"
                onClick={() => setTracked((current) => (current ? { ...current, polling: true, capReached: false, pollFailure: null } : current))}>
                Check again
              </button>
            ) : null}
            {runIsCancellable(run) ? (
              <button type="button" className="button button--secondary" onClick={(event) => {
                returnFocus.current = event.currentTarget;
                setOutcome(null);
                setRevoking(null);
                setCancelling(run);
              }}>Cancel run</button>
            ) : null}
            <button type="button" className="button button--secondary" onClick={closeDetail}>Close</button>
          </div>
          <TechnicalDetails summary={technicalRunSummary(run)} />
        </section>
      ) : null}

      <section aria-labelledby="reporting-run-list-heading">
        <h2 id="reporting-run-list-heading" tabIndex={-1}>Runs</h2>
        <ReadStatus
          state={state}
          failure={list.failure}
          scope="collection"
          loadingTitle="Loading runs"
          emptyTitle="No runs yet"
          emptyMessage="The server returned no report runs for your tenant. Run a report to produce a file."
          onRetry={() => setListKey((k) => k + 1)}
          copy={list.failure ? reportingFailure(list.failure, 'read') : undefined}
        />
        {state === 'normal' && list.page ? (
          <div className="provisioning__table-scroll" role="region" aria-label="Report runs table" tabIndex={0}><table className="provisioning__table">
            <caption className="sr-only">Report runs</caption>
            <thead>
              <tr><th scope="col">Report</th><th scope="col">Requested</th><th scope="col">Requested by</th><th scope="col">Status</th><th scope="col">Actions</th></tr>
            </thead>
            <tbody>
              {list.page.items.map((item) => (
                <tr key={item.runId} data-run-id={item.runId} data-run-state={item.state}>
                  <td>
                    <button type="button" className="provisioning__row-link" aria-current={trackedRunId === item.runId ? 'true' : undefined}
                      onClick={(event) => openDetail(item.runId, event.currentTarget)}>
                      {nameOf(item.reportDefId)}<span className="sr-only">, run requested {formatTimestamp(item.createdAt)}</span>
                    </button>
                  </td>
                  <td>{formatTimestamp(item.createdAt)}</td>
                  <td>{item.requestedBy}</td>
                  <td>{runStateLabel(item.state)}</td>
                  <td>
                    {runHasArtifact(item) ? (
                      <button type="button" disabled={downloading !== null} onClick={() => download(item)}>
                        {downloading === item.runId ? 'Downloading…' : 'Download'}<span className="sr-only"> {nameOf(item.reportDefId)}, {formatTimestamp(item.createdAt)}</span>
                      </button>
                    ) : 'No file'}
                  </td>
                </tr>
              ))}
            </tbody>
          </table></div>
        ) : null}
        {list.page && (page > 1 || list.page.mayHaveMore) ? (
          <div className="provisioning__pager" role="group" aria-label="Run pages">
            <button type="button" disabled={page <= 1 || list.loading} onClick={() => setPage((p) => p - 1)}>Previous</button>
            <span>Page {page}</span>
            <button type="button" disabled={!list.page.mayHaveMore || list.loading} onClick={() => setPage((p) => p + 1)}>Next</button>
          </div>
        ) : null}
      </section>
    </div>
  );
};
