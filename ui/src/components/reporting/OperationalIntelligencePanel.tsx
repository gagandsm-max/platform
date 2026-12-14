import React, { useCallback, useEffect, useRef, useState } from 'react';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { OutcomeNotice, ReadStatus } from '../provisioning/ProvisioningStatus';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import type { CoreFailure } from '../../platform/core-api-http';
import { availabilityFromRead } from '../../platform/feature-availability';
import { readDataState, technicalSummary } from '../../platform/provisioning-vm';
import {
  formatDurationWithCohort,
  getOperationalIntelligenceStatus,
  getOperationalValueSummary,
  isOiFailure,
  runOperationalIntelligenceNow,
  type OperationalIntelligenceStatus,
  type OperationalValueSummary,
  type PipelineCycleResult,
} from '../../platform/operational-intelligence-client';
import { reportingFailure } from '../../platform/reporting-vm';
import type { CustomerFailure } from '../../platform/provisioning-vm';

/** OI run-now is policy.manage, not reports.run — do not reuse reporting run copy. */
function oiRunFailure(failure: CoreFailure): CustomerFailure {
  if (failure.kind === 'forbidden') {
    return {
      state: 'permission-restricted',
      title: 'Permission needed',
      message: 'Your role does not allow you to manage alert policy evaluation (policy.manage). Nothing was started.',
      action: 'none',
    };
  }
  if (failure.kind === 'not-found') {
    return {
      state: 'not-found',
      title: 'Not available',
      message: 'Your Core did not accept this run. Operational intelligence may not be enabled for your browser session, or your role may not allow policy.manage. Nothing was started.',
      action: 'reload',
    };
  }
  return reportingFailure(failure, 'read');
}

interface OperationalIntelligencePanelProps {
  session: MonitoringSession;
  tenantId: string;
}

const formatWhen = (iso: string | null): string => {
  if (!iso) return 'Not recorded';
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
};

const statusLabel = (status: string): string => {
  switch (status) {
    case 'IDLE': return 'Idle — no cycle recorded yet';
    case 'SUCCEEDED': return 'Last cycle succeeded';
    case 'PARTIAL': return 'Last cycle completed with partial results';
    case 'FAILED': return 'Last cycle failed';
    case 'RUNNING': return 'A cycle is recorded as running';
    default: return status;
  }
};

/**
 * Pipeline status from GET /operational-intelligence/status and optional
 * POST /operational-intelligence:run (policy.manage). Never invents evaluation
 * results; counters are whatever Core last persisted.
 */
export const OperationalIntelligencePanel: React.FC<OperationalIntelligencePanelProps> = ({
  session,
  tenantId,
}) => {
  const [loading, setLoading] = useState(true);
  const [failure, setFailure] = useState<CoreFailure | null>(null);
  const [status, setStatus] = useState<OperationalIntelligenceStatus | null>(null);
  const [valueSummary, setValueSummary] = useState<OperationalValueSummary | null>(null);
  const [valueFailure, setValueFailure] = useState<CoreFailure | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [busy, setBusy] = useState(false);
  const [confirmRun, setConfirmRun] = useState(false);
  const [outcome, setOutcome] = useState<{
    tone: 'success' | 'error';
    title: string;
    message: string;
    technical: string | null;
  } | null>(null);
  const outcomeRef = useRef<HTMLDivElement | null>(null);
  const runButtonRef = useRef<HTMLButtonElement | null>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement | null>(null);

  const reload = useCallback(() => setReloadKey((n) => n + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setValueSummary(null);
    setValueFailure(null);
    setFailure(null);
    getOperationalIntelligenceStatus(session, tenantId, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (isOiFailure(result)) {
        setStatus(null);
        setFailure(result);
        setLoading(false);
        return;
      }
      setStatus(result.value);
      setFailure(null);
      setLoading(false);
    });
    getOperationalValueSummary(session, tenantId, undefined, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (isOiFailure(result)) {
        setValueSummary(null);
        setValueFailure(result);
        return;
      }
      setValueSummary(result.value);
      setValueFailure(null);
    });
    return () => controller.abort();
  }, [session, tenantId, reloadKey]);

  useEffect(() => {
    if (outcome) outcomeRef.current?.focus();
  }, [outcome]);

  useEffect(() => {
    if (confirmRun) confirmHeadingRef.current?.focus();
  }, [confirmRun]);

  const closeConfirm = () => {
    setConfirmRun(false);
    queueMicrotask(() => runButtonRef.current?.focus());
  };

  const runNow = async () => {
    setConfirmRun(false);
    setBusy(true);
    setOutcome(null);
    const result = await runOperationalIntelligenceNow(session, tenantId, true);
    setBusy(false);
    if (isOiFailure(result)) {
      if (result.kind === 'stale') {
        setOutcome({
          tone: 'error',
          title: 'Lease held elsewhere',
          message: 'Another Core node is running operational intelligence for this tenant right now, so nothing was started here. Reload status and try again when the lease is free.',
          technical: technicalSummary(result),
        });
        reload();
        return;
      }
      const copy = oiRunFailure(result);
      setOutcome({
        tone: 'error',
        title: copy.title,
        message: copy.message,
        technical: technicalSummary(result),
      });
      return;
    }
    const cycle: PipelineCycleResult = result.value;
    const partial = cycle.status === 'PARTIAL';
    setOutcome({
      tone: partial ? 'error' : 'success',
      title: partial ? 'Cycle completed with partial results' : `Cycle ${cycle.status.toLowerCase()}`,
      message: `Policies evaluated ${cycle.policiesEvaluated}, alerts touched ${cycle.alertsTouched}, incidents ${cycle.incidentsTouched}, analyses ${cycle.rcaEvaluated}, reports ${cycle.reportsExecuted}. Completed at ${formatWhen(cycle.completedAt)}.${partial ? ' Partial means some pipeline steps did not fully evaluate; it is not an unqualified success.' : ''}`,
      technical: null,
    });
    reload();
  };

  if (failure && (failure.kind === 'not-found' || failure.kind === 'forbidden' || failure.kind === 'unauthenticated')) {
    return (
      <div data-testid="oi-status-unavailable">
        <FeatureAvailabilityNotice status={availabilityFromRead('Operational intelligence', failure)} />
        <div className="provisioning__toolbar">
          <button type="button" className="button button--secondary" onClick={reload}>Try again</button>
        </div>
      </div>
    );
  }

  const state = readDataState({ loading, failure, itemCount: status ? 1 : null }, 'collection');
  if (loading || (failure && !status)) {
    return (
      <ReadStatus
        state={state}
        failure={failure}
        scope="collection"
        loadingTitle="Loading operational intelligence status"
        emptyTitle="No status"
        emptyMessage=""
        onRetry={reload}
        copy={failure ? reportingFailure(failure, 'read') : undefined}
      />
    );
  }

  if (!status) return null;

  return (
    <section className="oi-status" data-testid="oi-status-panel" aria-labelledby="oi-status-heading">
      <h2 id="oi-status-heading" tabIndex={-1}>Operational intelligence pipeline</h2>
      <p className="provisioning__hint">
        Status is whatever your Core last recorded for alert evaluation, incident correlation, analysis and scheduled reports.
        Idle or zero counters mean those steps have not run yet — they are not success.
      </p>

      <dl className="oi-status__grid" data-testid="oi-status-grid">
        <div><dt>Last status</dt><dd data-testid="oi-last-status">{statusLabel(status.lastStatus)}</dd></div>
        <div><dt>Last run</dt><dd>{formatWhen(status.lastRunAt)}</dd></div>
        <div><dt>Last telemetry trigger</dt><dd>{formatWhen(status.lastTelemetryAt)}</dd></div>
        <div><dt>Lease</dt><dd data-testid="oi-lease">{status.leaseActive ? 'Held on a Core node' : 'Free'}</dd></div>
        <div><dt>Pending telemetry triggers</dt><dd>{status.pendingTelemetryTriggers}</dd></div>
        {status.lastErrorCode ? (
          <div><dt>Last error code</dt><dd><code>{status.lastErrorCode}</code></dd></div>
        ) : null}
        <div><dt>Policies evaluated</dt><dd>{status.policiesEvaluated}</dd></div>
        <div><dt>Alerts touched</dt><dd>{status.alertsTouched}</dd></div>
        <div><dt>Incidents touched</dt><dd>{status.incidentsTouched}</dd></div>
        <div><dt>Analyses evaluated</dt><dd>{status.rcaEvaluated}</dd></div>
        <div><dt>Reports executed</dt><dd>{status.reportsExecuted}</dd></div>
      </dl>

      {(status.selfObservability.cyclesStarted != null
        || status.selfObservability.catchupDeferredCount != null
        || status.selfObservability.prefetchDriftRetries != null) ? (
        <section className="oi-status__self-obs" aria-labelledby="oi-self-obs-heading" data-testid="oi-self-observability">
          <h3 id="oi-self-obs-heading">Pipeline self-observability</h3>
          <p className="provisioning__hint">
            Process counters from Core. Zero or missing values mean the counter was not recorded — not a claim of health.
          </p>
          <dl className="oi-status__grid">
            {status.selfObservability.cyclesStarted != null ? <div><dt>Cycles started</dt><dd>{status.selfObservability.cyclesStarted}</dd></div> : null}
            {status.selfObservability.cyclesSucceeded != null ? <div><dt>Cycles succeeded</dt><dd>{status.selfObservability.cyclesSucceeded}</dd></div> : null}
            {status.selfObservability.cyclesPartial != null ? <div><dt>Cycles partial</dt><dd>{status.selfObservability.cyclesPartial}</dd></div> : null}
            {status.selfObservability.cyclesFailed != null ? <div><dt>Cycles failed</dt><dd>{status.selfObservability.cyclesFailed}</dd></div> : null}
            {status.selfObservability.catchupDeferredCount != null ? <div><dt>Catch-up deferred</dt><dd>{status.selfObservability.catchupDeferredCount}</dd></div> : null}
            {status.selfObservability.prefetchDriftRetries != null ? <div><dt>Prefetch drift retries</dt><dd>{status.selfObservability.prefetchDriftRetries}</dd></div> : null}
            {status.selfObservability.droppedOverflowEvents != null ? <div><dt>Dropped overflow events</dt><dd>{status.selfObservability.droppedOverflowEvents}</dd></div> : null}
            {status.selfObservability.overflowTelemetryTriggers != null ? <div><dt>Overflow telemetry triggers</dt><dd>{status.selfObservability.overflowTelemetryTriggers}</dd></div> : null}
            {status.selfObservability.lastCycleDurationMs != null ? <div><dt>Last cycle duration (ms)</dt><dd>{status.selfObservability.lastCycleDurationMs}</dd></div> : null}
          </dl>
        </section>
      ) : null}

      <section className="oi-status__value" aria-labelledby="oi-value-heading" data-testid="oi-value-summary">
        <h3 id="oi-value-heading">Operational value summary</h3>
        {valueFailure && (valueFailure.kind === 'not-found' || valueFailure.kind === 'forbidden' || valueFailure.kind === 'unauthenticated') ? (
          <FeatureAvailabilityNotice status={availabilityFromRead('Operational value summary', valueFailure)} headingLevel={3} />
        ) : valueFailure ? (
          <p className="provisioning__hint" role="status">Value summary could not be read. {technicalSummary(valueFailure)}</p>
        ) : !valueSummary ? (
          <p className="provisioning__hint" role="status">Loading value summary…</p>
        ) : (
          <>
            <p className="provisioning__hint">
              Methodology: <code>{valueSummary.methodology}</code>.
              {valueSummary.truncated
                ? ` Snapshot is PARTIAL (${valueSummary.truncationReasons.join(', ') || 'truncated'}). Figures are not period-complete.`
                : ' Snapshot reports COMPLETE for the returned cohorts — not a contractual SLA claim.'}
            </p>
            <dl className="oi-status__grid" data-testid="oi-value-grid">
              <div><dt>Qualified alerts</dt><dd>{valueSummary.value.qualifiedAlertCount}</dd></div>
              <div><dt>Correlated incidents</dt><dd>{valueSummary.value.correlatedIncidentCount}</dd></div>
              <div><dt>Expected-state alerts</dt><dd>{valueSummary.value.expectedStateAlertCount}</dd></div>
              <div><dt>Signal→alert compression</dt><dd>{valueSummary.value.signalToAlertCompression}</dd></div>
              <div><dt>Alert→incident compression</dt><dd>{valueSummary.value.alertToIncidentCompression}</dd></div>
              <div data-testid="oi-value-alert-mtta"><dt>Alert MTTA</dt><dd>{formatDurationWithCohort(valueSummary.value.alertMtta, 'mean')}</dd></div>
              <div data-testid="oi-value-alert-mttr"><dt>Alert MTTR</dt><dd>{formatDurationWithCohort(valueSummary.value.alertMttr, 'mean')}</dd></div>
              <div data-testid="oi-value-incident-mtta"><dt>Incident MTTA</dt><dd>{formatDurationWithCohort(valueSummary.value.incidentMtta, 'mean')}</dd></div>
              <div data-testid="oi-value-incident-mttr"><dt>Incident MTTR</dt><dd>{formatDurationWithCohort(valueSummary.value.incidentMttr, 'mean')}</dd></div>
              <div data-testid="oi-value-time-to-root"><dt>Time to root candidate</dt><dd>{formatDurationWithCohort(valueSummary.value.timeToRootCandidate, 'mean')}</dd></div>
              <div><dt>Reopen rate</dt><dd>{valueSummary.value.reopenRate}</dd></div>
              <div><dt>RCA concluded / inconclusive</dt><dd>{valueSummary.value.rcaConcludedCount} / {valueSummary.value.rcaInconclusiveCount}</dd></div>
            </dl>
          </>
        )}
      </section>

      <div className="provisioning__actions">
        <button type="button" className="button button--secondary" onClick={reload} disabled={busy}>Refresh status</button>
        <button
          ref={runButtonRef}
          type="button"
          className="button button--primary"
          disabled={busy || status.leaseActive}
          onClick={() => setConfirmRun(true)}
        >
          {busy ? 'Starting…' : 'Run evaluation now'}
        </button>
      </div>
      {status.leaseActive ? (
        <p className="provisioning__hint" role="status">Run is disabled while a lease is held.</p>
      ) : (
        <p className="provisioning__hint">
          Run evaluation now requires policy.manage. It starts one lease-fenced cycle; it does not bypass Core eligibility or fabricate alerts.
        </p>
      )}

      {confirmRun ? (
        <div
          className="provisioning__confirm"
          role="dialog"
          aria-modal="true"
          aria-labelledby="oi-run-confirm-heading"
          onKeyDown={(event) => {
            if (event.key === 'Escape') {
              event.preventDefault();
              closeConfirm();
            }
          }}
        >
          <h3 id="oi-run-confirm-heading" ref={confirmHeadingRef} tabIndex={-1}>Run operational intelligence now?</h3>
          <p>
            Your Core will evaluate active alert policies (subject to cadence unless bypassed), correlate incidents,
            run deterministic analysis where eligible, and execute due report obligations. This can take time and
            uses a tenant lease so only one cycle runs at once.
          </p>
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" onClick={() => void runNow()}>Confirm run</button>
            <button type="button" className="button button--secondary" onClick={closeConfirm}>Cancel</button>
          </div>
        </div>
      ) : null}

      {outcome ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone={outcome.tone}
          title={outcome.title}
          message={outcome.message}
          technical={outcome.technical}
          testId="oi-outcome"
        />
      ) : null}
    </section>
  );
};
