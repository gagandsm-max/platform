import React, { useCallback, useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { availabilityFromRead, type FeatureAvailability } from '../../platform/feature-availability';
import {
  applyIncidentAction,
  evaluateIncidentRca,
  getIncident,
  getIncidentRca,
  getRcaRevision,
  listIncidentEvents,
  listIncidents,
  listRcaRevisions,
  rerunRca,
  splitIncident,
  submitRcaFeedback,
  type IncidentActionInput,
  type IncidentEventRecord,
  type IncidentRecord,
  type RcaFeedbackInput,
  type RcaInvestigationRecord,
  type RcaRevisionRecord,
  type SplitInput,
} from '../../platform/incident-rca-client';
import {
  ACTION_LABELS,
  actionSuccessMessage,
  alertsLinkedByHistory,
  availableIncidentActions,
  entityLabel,
  eventLabel,
  formatWhen,
  incidentActionFailure,
  incidentContextHref,
  incidentStateLabel,
  priorityLabel,
  rcaOutcomeLabel,
  rcaStatusLabel,
  readIncidentContext,
  type IncidentContext,
  type IncidentUiAction,
} from '../../platform/incident-rca-vm';
import { codeLabel } from '../../platform/customer-labels';
import { readDataState, technicalSummary } from '../../platform/provisioning-vm';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { PageState } from '../PageState';
import { OutcomeNotice, ReadStatus } from '../provisioning/ProvisioningStatus';
import { ActionDialog } from './ActionDialog';
import {
  EvidencePanels,
  FeedbackForm,
  HypothesesTable,
  ImpactedServicesTable,
  NextChecks,
  RcaOutcomeSummary,
  RevisionList,
} from './RcaPanels';
import { FlightRecorderPanel } from './FlightRecorderPanel';
import { navigateInApp, replaceQuery, useEntityNames } from './shared';
import { ServiceImpactCheck, TopologyPanel } from './TopologyAndImpact';

type Mode = 'detail' | 'rca';

interface Read<T> {
  readonly loading: boolean;
  readonly failure: CoreFailure | null;
  readonly value: T | null;
}

const idle = <T,>(): Read<T> => ({ loading: true, failure: null, value: null });

interface RcaState {
  readonly investigation: RcaInvestigationRecord | null;
  readonly revisions: readonly RcaRevisionRecord[];
  readonly notEvaluated: boolean;
}

interface Outcome {
  readonly tone: 'success' | 'error';
  readonly title?: string;
  readonly message: string;
  readonly technical: string | null;
  readonly actionLabel?: string;
  readonly onAction?: () => void;
  readonly testId: string;
}

interface IncidentWorkspaceProps {
  readonly session: CoreApiSession;
  readonly tenantId: string;
  readonly mode: Mode;
  readonly activeTab: string;
  readonly onAvailability: (availability: FeatureAvailability) => void;
}

export const IncidentWorkspace: React.FC<IncidentWorkspaceProps> = ({ session, tenantId, mode, activeTab, onAvailability }) => {
  const [context] = useState<IncidentContext>(() => readIncidentContext(window.location.search));
  const [incidentId, setIncidentId] = useState<string | null>(context.incidentId);

  if (!incidentId) {
    return (
      <IncidentPicker
        session={session}
        tenantId={tenantId}
        mode={mode}
        onAvailability={onAvailability}
        onPick={(id) => {
          replaceQuery(incidentContextHref(window.location.pathname, { ...context, incidentId: id }));
          setIncidentId(id);
        }}
      />
    );
  }
  return (
    <IncidentView
      key={incidentId}
      session={session}
      tenantId={tenantId}
      mode={mode}
      activeTab={activeTab}
      context={{ ...context, incidentId }}
      onAvailability={onAvailability}
    />
  );
};

const IncidentPicker: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  mode: Mode;
  onAvailability: (availability: FeatureAvailability) => void;
  onPick: (incidentId: string) => void;
}> = ({ session, tenantId, mode, onAvailability, onPick }) => {
  const [key, setKey] = useState(0);
  const [read, setRead] = useState<Read<readonly IncidentRecord[]>>(idle);
  useEffect(() => {
    const controller = new AbortController();
    setRead(idle);
    listIncidents(session, tenantId, { page: 1, limit: 25 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setRead(next.kind === 'ok' ? { loading: false, failure: null, value: next.incidents } : { loading: false, failure: next, value: null });
      onAvailability(availabilityFromRead('Incidents', next.kind === 'ok' ? null : next).availability);
    });
    return () => controller.abort();
  }, [session, tenantId, key, onAvailability]);

  if (read.failure?.kind === 'not-found') {
    return <FeatureAvailabilityNotice status={availabilityFromRead('Incidents', read.failure)} headingLevel={2} />;
  }
  const state = readDataState({ loading: read.loading, failure: read.failure, itemCount: read.value ? read.value.length : null }, 'collection');
  return (
    <section className="incident-rca incident-rca__panel" aria-labelledby="incident-picker-heading" data-testid="incident-picker">
      <h2 id="incident-picker-heading">Choose an incident</h2>
      <p className="incident-rca__hint">
        {mode === 'rca' ? 'Root cause analysis is shown for one incident at a time.' : 'Incident detail is shown for one incident at a time.'}
        {' '}These are the most recently opened incidents.
      </p>
      <ReadStatus
        state={state}
        failure={read.failure}
        scope="collection"
        loadingTitle="Loading incidents"
        emptyTitle="No incidents"
        emptyMessage="The server returned no incidents for your tenant."
        onRetry={() => setKey((k) => k + 1)}
      />
      {state === 'normal' && read.value ? (
        <ul className="incident-rca__picker">
          {read.value.map((incident) => (
            <li key={incident.incidentId}>
              <button type="button" className="incident-rca__row-button" onClick={() => onPick(incident.incidentId)}>{incident.title}</button>
              {' '}<span className="incident-rca__hint">{priorityLabel(incident.priority)} · {incidentStateLabel(incident.state)} · {rcaStatusLabel(incident.rcaStatus)}</span>
            </li>
          ))}
        </ul>
      ) : null}
    </section>
  );
};

const UNAVAILABLE_TABS: Readonly<Record<string, string>> = {
  Changes: 'Change records are not linked to incidents in this release.',
  Metrics: 'Metric charts are not part of the analysis result in this release.',
};

const IncidentView: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  mode: Mode;
  activeTab: string;
  context: IncidentContext & { incidentId: string };
  onAvailability: (availability: FeatureAvailability) => void;
}> = ({ session, tenantId, mode, activeTab, context, onAvailability }) => {
  const { incidentId } = context;
  const [incidentKey, setIncidentKey] = useState(0);
  const [incidentRead, setIncidentRead] = useState<Read<IncidentRecord>>(idle);
  const [eventsRead, setEventsRead] = useState<Read<readonly IncidentEventRecord[]>>(idle);
  const [rcaKey, setRcaKey] = useState(0);
  const [rcaRead, setRcaRead] = useState<Read<RcaState>>(idle);
  const [selectedRevision, setSelectedRevision] = useState<number | null>(null);
  const [revisionRead, setRevisionRead] = useState<Read<RcaRevisionRecord> | null>(null);
  const [dialog, setDialog] = useState<{ action: IncidentUiAction; overrideOffered: boolean } | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [rcaBusy, setRcaBusy] = useState(false);
  const [feedbackBusy, setFeedbackBusy] = useState(false);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);
  const [impactServiceId, setImpactServiceId] = useState<string | null>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const reportedAvailability = useRef(false);

  useEffect(() => {
    const controller = new AbortController();
    setIncidentRead((current) => ({ ...current, loading: true, failure: null }));
    getIncident(session, tenantId, incidentId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setIncidentRead(next.kind === 'ok' ? { loading: false, failure: null, value: next.incident } : { loading: false, failure: next, value: null });
      if (!reportedAvailability.current) {
        reportedAvailability.current = true;
        const concealed = next.kind !== 'ok' && next.kind === 'not-found' && next.code !== 'INCIDENT_NOT_FOUND';
        onAvailability(availabilityFromRead('Incidents', next.kind === 'ok' || !concealed ? null : next).availability);
      }
    });
    if (mode === 'detail') {
      setEventsRead((current) => ({ ...current, loading: true, failure: null }));
      listIncidentEvents(session, tenantId, incidentId, controller.signal).then((next) => {
        if (controller.signal.aborted) return;
        setEventsRead(next.kind === 'ok' ? { loading: false, failure: null, value: next.events } : { loading: false, failure: next, value: null });
      });
    }
    return () => controller.abort();
  }, [session, tenantId, incidentId, mode, incidentKey, onAvailability]);

  useEffect(() => {
    const controller = new AbortController();
    setRcaRead((current) => ({ ...current, loading: true, failure: null }));
    getIncidentRca(session, tenantId, incidentId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      if (next.kind === 'ok') {
        setRcaRead({ loading: false, failure: null, value: { investigation: next.investigation, revisions: next.revisions, notEvaluated: false } });
      } else if (next.kind === 'not-evaluated') {
        setRcaRead({ loading: false, failure: null, value: { investigation: null, revisions: [], notEvaluated: true } });
      } else {
        setRcaRead({ loading: false, failure: next, value: null });
      }
    });
    return () => controller.abort();
  }, [session, tenantId, incidentId, rcaKey]);

  const rcaId = rcaRead.value?.investigation?.rcaId ?? null;
  const latest = rcaRead.value?.revisions[0] ?? null;

  useEffect(() => {
    if (selectedRevision === null || !rcaId) {
      setRevisionRead(null);
      return undefined;
    }
    const controller = new AbortController();
    setRevisionRead(idle);
    getRcaRevision(session, tenantId, rcaId, selectedRevision, controller.signal).then((next) => {
      if (!controller.signal.aborted) {
        setRevisionRead(next.kind === 'ok' ? { loading: false, failure: null, value: next.revision } : { loading: false, failure: next, value: null });
      }
    });
    return () => controller.abort();
  }, [session, tenantId, rcaId, selectedRevision]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  const incident = incidentRead.value;
  const events = eventsRead.value ?? [];
  const shownRevision = revisionRead?.value ?? latest;
  const names = useEntityNames(session, tenantId, [
    incident?.rootEntityId,
    shownRevision?.likelyCause?.entityId,
    ...(shownRevision?.hypotheses.map((h) => h.candidateEntityId) ?? []),
    ...(shownRevision?.hypotheses.flatMap((h) => h.expectedEffects) ?? []),
    ...(shownRevision?.missingRefs.map((ref) => (ref ? /^collector:([0-9a-f-]{36}):/i.exec(ref)?.[1] : null)) ?? []),
  ]);

  const show = useCallback((next: Outcome) => {
    setOutcome(next);
    setFocusOutcome((n) => n + 1);
  }, []);

  const reloadIncident = () => setIncidentKey((k) => k + 1);

  const runAction = async (action: IncidentUiAction, input: IncidentActionInput | SplitInput) => {
    if (!incident || submitting) return;
    setSubmitting(true);
    const result = action === 'split'
      ? await splitIncident(session, tenantId, incident.incidentId, incident.version, input as SplitInput)
      : await applyIncidentAction(session, tenantId, incident.incidentId, incident.version, input as IncidentActionInput);
    setSubmitting(false);
    setDialog(null);
    if (result.kind === 'applied') {
      setIncidentRead({ loading: false, failure: null, value: result.incident });
      setIncidentKey((k) => k + 1);
      show({ tone: 'success', message: actionSuccessMessage(action, result.incident), technical: `incident ${result.incident.incidentId} · version ${result.incident.version}`, testId: 'incident-action-result' });
      return;
    }
    if (result.kind === 'split') {
      setIncidentKey((k) => k + 1);
      show({
        tone: 'success',
        message: `${actionSuccessMessage('split', incident)} The new incident is "${result.created.title}".`,
        technical: `created ${result.created.incidentId}`,
        actionLabel: 'Open the new incident',
        onAction: () => navigateInApp(incidentContextHref('/incident-detail', { ...context, incidentId: result.created.incidentId })),
        testId: 'incident-action-result',
      });
      return;
    }
    const copy = incidentActionFailure(result, action);
    if (copy.follow === 'reload' || result.kind === 'stale') reloadIncident();
    show({
      tone: 'error',
      title: copy.title,
      message: copy.message,
      technical: technicalSummary(result),
      actionLabel: copy.follow === 'override' ? 'Resolve with manual override…' : copy.follow === 'retry' ? 'Reload incident' : undefined,
      onAction: copy.follow === 'override'
        ? () => setDialog({ action: 'resolve', overrideOffered: true })
        : copy.follow === 'retry' ? reloadIncident : undefined,
      testId: 'incident-action-failure',
    });
  };

  const runAnalysis = async () => {
    if (rcaBusy) return;
    setRcaBusy(true);
    const previous = latest?.revisionNo ?? null;
    const result = rcaId
      ? await rerunRca(session, tenantId, rcaId)
      : await evaluateIncidentRca(session, tenantId, incidentId);
    setRcaBusy(false);
    if (result.kind === 'evaluated' || result.kind === 'rerun') {
      setSelectedRevision(null);
      setRcaKey((k) => k + 1);
      reloadIncident();
      const unchanged = previous !== null && result.revision.revisionNo <= previous;
      show({
        tone: 'success',
        message: unchanged
          ? `The evidence has not changed since revision ${result.revision.revisionNo}, so no new revision was created. Result: ${rcaOutcomeLabel(result.revision.outcome).toLowerCase()}.`
          : `Analysis revision ${result.revision.revisionNo} recorded. Result: ${rcaOutcomeLabel(result.revision.outcome).toLowerCase()}.`,
        technical: `rca ${result.revision.rcaId} · revision ${result.revision.revisionNo} · ${result.revision.outcome}`,
        testId: 'rca-run-result',
      });
    } else {
      show({
        tone: 'error',
        title: 'Analysis did not run',
        message: result.kind === 'not-found'
          ? 'Your account may not be permitted to run the analysis again, or analysis is not available on this Core. Nothing was changed.'
          : 'The Core did not confirm the analysis. Nothing new is shown; try again.',
        technical: technicalSummary(result),
        testId: 'rca-run-failure',
      });
    }
  };

  const sendFeedback = async (revisionNo: number, input: RcaFeedbackInput) => {
    if (!rcaId || feedbackBusy) return;
    setFeedbackBusy(true);
    const result = await submitRcaFeedback(session, tenantId, rcaId, revisionNo, input);
    setFeedbackBusy(false);
    if (result.kind === 'recorded') {
      show({ tone: 'success', message: `Feedback recorded for revision ${revisionNo}: ${input.verdict === 'ACCEPT' ? 'right' : input.verdict === 'PARTIAL' ? 'partly right' : 'wrong'}. The analysis result itself is unchanged.`, technical: `feedback ${result.feedback.feedbackId}`, testId: 'rca-feedback-result' });
    } else {
      show({ tone: 'error', title: 'Feedback not recorded', message: result.kind === 'not-found' ? 'Your account may not be permitted to give analysis feedback. Nothing was recorded.' : 'The Core did not confirm the feedback. Try again.', technical: technicalSummary(result), testId: 'rca-feedback-failure' });
    }
  };

  // -------------------------------------------------------------------------------------------
  // Non-normal incident reads

  if (incidentRead.failure) {
    const failure = incidentRead.failure;
    if (failure.kind === 'not-found' && failure.code !== 'INCIDENT_NOT_FOUND') {
      return <FeatureAvailabilityNotice status={availabilityFromRead('Incidents', failure)} headingLevel={2} />;
    }
    if (failure.kind === 'not-found') {
      return <PageState kind="not-found" title="Incident not found" message="This incident does not exist for your tenant. It may have been entered incorrectly." />;
    }
  }
  if (!incident) {
    return (
      <ReadStatus
        state={readDataState({ loading: incidentRead.loading, failure: incidentRead.failure, itemCount: null }, 'item')}
        failure={incidentRead.failure}
        scope="item"
        loadingTitle="Loading incident"
        emptyTitle="Incident not available"
        emptyMessage="The incident could not be shown."
        onRetry={reloadIncident}
      />
    );
  }

  const consoleHref = incidentContextHref('/incident-console', { priority: context.priority, owner: context.owner });
  const detailHref = incidentContextHref('/incident-detail', context);
  const rcaHref = incidentContextHref('/rca-investigation-workspace', context);
  const actions = availableIncidentActions(incident.state);

  const header = (
    <>
      <nav aria-label="Breadcrumb" className="incident-rca__breadcrumb">
        <ol>
          <li><a href={consoleHref} onClick={(event) => { event.preventDefault(); navigateInApp(consoleHref); }}>Incident Console</a></li>
          {mode === 'rca' ? (
            <li><a href={detailHref} onClick={(event) => { event.preventDefault(); navigateInApp(detailHref); }}>{incident.title}</a></li>
          ) : <li aria-current="page">{incident.title}</li>}
          {mode === 'rca' ? <li aria-current="page">Root cause analysis</li> : null}
        </ol>
      </nav>
      <h2 className="incident-rca__title" data-testid="incident-title">{incident.title}</h2>
      <p className="incident-rca__summary-line">
        <span data-state={incident.state}>{incidentStateLabel(incident.state)}</span>
        {' · '}{priorityLabel(incident.priority)}
        {' · '}{incident.ownerRef ? `Owner ${incident.ownerRef}` : 'Unassigned'}
        {' · '}Analysis: {rcaStatusLabel(incident.rcaStatus)}
      </p>
      {incidentRead.loading ? <p role="status" className="incident-rca__hint">Refreshing incident…</p> : null}
      {outcome ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone={outcome.tone}
          title={outcome.title}
          message={outcome.message}
          technical={outcome.technical}
          actionLabel={outcome.actionLabel}
          onAction={outcome.onAction}
          testId={outcome.testId}
        />
      ) : null}
    </>
  );

  const rcaReadStatus = (
    <ReadStatus
      state={readDataState({ loading: rcaRead.loading, failure: rcaRead.failure, itemCount: null }, 'item')}
      failure={rcaRead.failure}
      scope="item"
      loadingTitle="Loading analysis"
      emptyTitle="Analysis not available"
      emptyMessage="The analysis could not be shown."
      onRetry={() => setRcaKey((k) => k + 1)}
    />
  );

  const rcaUnavailable = rcaRead.failure?.kind === 'not-found'
    ? <FeatureAvailabilityNotice status={availabilityFromRead('Root cause analysis', rcaRead.failure)} />
    : null;

  const runButton = (
    <button type="button" className="button button--secondary" disabled={rcaBusy} onClick={runAnalysis} data-testid="rca-run">
      {rcaBusy ? 'Analysing…' : rcaId ? 'Run analysis again' : 'Run analysis'}
    </button>
  );

  const notEvaluated = (
    <section className="incident-rca__panel" aria-labelledby="rca-none-heading" data-testid="rca-not-evaluated">
      <h3 id="rca-none-heading">Not analysed yet</h3>
      <p>No root cause analysis has been run for this incident. Running it evaluates the linked alerts, collector health and current dependencies.</p>
      <div className="incident-rca__actions">{runButton}</div>
    </section>
  );

  /** Renders the RCA body for a given view once the RCA read settled. */
  const withRca = (render: (revision: RcaRevisionRecord) => React.ReactNode): React.ReactNode => {
    if (rcaUnavailable) return rcaUnavailable;
    if (rcaRead.loading || rcaRead.failure) return rcaReadStatus;
    if (!shownRevision) return notEvaluated;
    return render(shownRevision);
  };

  const revisionBanner = revisionRead && selectedRevision !== null && latest && selectedRevision !== latest.revisionNo ? (
    <p className="incident-rca__note" data-testid="rca-older-revision">
      Showing revision {selectedRevision}; the latest is revision {latest.revisionNo}.{' '}
      <button type="button" onClick={() => setSelectedRevision(null)}>Show latest</button>
    </p>
  ) : null;

  let body: React.ReactNode;
  if (mode === 'rca') {
    switch (activeTab) {
      case 'Conclusion':
        body = withRca((revision) => (
          <div className="incident-rca__stack">
            {revisionBanner}
            <RcaOutcomeSummary revision={revision} names={names} />
            <div className="incident-rca__actions">{runButton}</div>
            <EvidencePanels revision={revision} names={names} />
            <section className="incident-rca__panel" aria-labelledby="rca-hypotheses-heading">
              <h3 id="rca-hypotheses-heading">Hypotheses</h3>
              <HypothesesTable hypotheses={revision.hypotheses} names={names} />
            </section>
            <section className="incident-rca__panel" aria-labelledby="rca-impact-heading">
              <h3 id="rca-impact-heading">Impacted services</h3>
              <ImpactedServicesTable services={revision.impactedServices} caption="Services affected according to this revision" emptyMessage="This revision found no business services that include the affected entities." />
            </section>
            <NextChecks revision={revision} names={names} />
            {rcaId ? <FeedbackForm key={revision.revisionNo} revisionNo={revision.revisionNo} submitting={feedbackBusy} onSubmit={(input) => sendFeedback(revision.revisionNo, input)} /> : null}
          </div>
        ));
        break;
      case 'Evidence':
        body = (
          <div className="incident-rca__stack">
            {withRca((revision) => <div className="incident-rca__stack">{revisionBanner}<EvidencePanels revision={revision} names={names} /></div>)}
            <FlightRecorderPanel session={session} tenantId={tenantId} incidentId={incidentId} />
          </div>
        );
        break;
      case 'Causal Graph':
        body = withRca((revision) => (
          <section className="incident-rca__panel" aria-labelledby="rca-causal-heading">
            {revisionBanner}
            <h3 id="rca-causal-heading">Causal roles considered</h3>
            <p className="incident-rca__hint">Each candidate's suggested role and the downstream effects expected if it were the cause. Roles are hypotheses, not confirmed causes.</p>
            <HypothesesTable hypotheses={revision.hypotheses} names={names} showEffects />
          </section>
        ));
        break;
      case 'Timeline':
        body = rcaId ? (
          <RevisionHistory session={session} tenantId={tenantId} rcaId={rcaId} selected={selectedRevision ?? latest?.revisionNo ?? null} onSelect={setSelectedRevision} refreshKey={rcaKey} />
        ) : withRca(() => null);
        break;
      case 'Topology':
        body = (
          <TopologyPanel
            session={session}
            tenantId={tenantId}
            entityId={shownRevision?.likelyCause?.entityId ?? incident.rootEntityId}
            headingId="rca-topology-heading"
            title="Dependencies around the leading candidate"
          />
        );
        break;
      case 'Recommendations':
        body = withRca((revision) => <NextChecks revision={revision} names={names} />);
        break;
      default:
        body = <UnavailableTab tab={activeTab} />;
    }
  } else {
    const linkedAlerts = alertsLinkedByHistory(events);
    switch (activeTab) {
      case 'Summary':
        body = (
          <div className="incident-rca__stack">
            <dl className="incident-rca__facts" data-testid="incident-facts">
              <div><dt>State</dt><dd>{incidentStateLabel(incident.state)}</dd></div>
              <div><dt>Priority</dt><dd>{priorityLabel(incident.priority)}</dd></div>
              <div><dt>Owner</dt><dd>{incident.ownerRef ?? 'Unassigned'}</dd></div>
              <div><dt>Root entity</dt><dd>{incident.rootEntityId ? entityLabel(incident.rootEntityId, names) : 'Not recorded'}</dd></div>
              <div><dt>Opened</dt><dd>{formatWhen(incident.openedAt)}</dd></div>
              <div><dt>Resolved</dt><dd>{incident.resolvedAt ? formatWhen(incident.resolvedAt) : 'Not resolved'}</dd></div>
              <div><dt>Closed</dt><dd>{incident.closedAt ? formatWhen(incident.closedAt) : 'Not closed'}</dd></div>
              <div><dt>Analysis</dt><dd>{rcaStatusLabel(incident.rcaStatus)}</dd></div>
            </dl>
            <section className="incident-rca__panel" aria-labelledby="incident-actions-heading">
              <h3 id="incident-actions-heading">Actions</h3>
              <div className="incident-rca__actions" data-testid="incident-actions">
                {actions.map((action) => (
                  <button key={action} type="button" data-action={action} disabled={submitting} onClick={() => setDialog({ action, overrideOffered: false })}>
                    {ACTION_LABELS[action]}
                  </button>
                ))}
                <button type="button" onClick={reloadIncident}>Reload incident</button>
              </div>
              <p className="incident-rca__hint">Your Core decides whether you may make each change. Changes are recorded in the incident history.</p>
            </section>
            <details className="technical-details">
              <summary>Technical details</summary>
              <p>incident {incident.incidentId} · version {incident.version} · correlation {incident.correlationKey ?? 'none'}{incident.reopenOf ? ` · reopen of ${incident.reopenOf}` : ''}{incident.splitFrom ? ` · split from ${incident.splitFrom}` : ''}</p>
            </details>
          </div>
        );
        break;
      case 'Root Cause':
        body = withRca((revision) => (
          <div className="incident-rca__stack">
            <RcaOutcomeSummary revision={revision} names={names} />
            <div className="incident-rca__actions">
              <a className="button button--secondary" href={rcaHref} onClick={(event) => { event.preventDefault(); navigateInApp(rcaHref); }}>Open in RCA / Investigation Workspace</a>
              {runButton}
            </div>
            <EvidencePanels revision={revision} names={names} />
          </div>
        ));
        break;
      case 'Evidence':
        body = (
          <div className="incident-rca__stack">
            {withRca((revision) => <EvidencePanels revision={revision} names={names} />)}
            <FlightRecorderPanel session={session} tenantId={tenantId} incidentId={incidentId} />
          </div>
        );
        break;
      case 'Correlated Alerts':
        body = (
          <section className="incident-rca__panel" aria-labelledby="incident-alerts-heading" data-testid="incident-linked-alerts">
            <h3 id="incident-alerts-heading">Linked alerts</h3>
            <p className="incident-rca__hint">
              Listed from the incident history. Alerts grouped automatically when the incident was created are not
              recorded there individually, so this list can be incomplete.
            </p>
            {eventsRead.loading ? <p role="status">Loading incident history…</p> : linkedAlerts.length === 0 ? (
              <p>No alert links are recorded in the incident history.</p>
            ) : (
              <ul className="incident-rca__evidence">
                {linkedAlerts.map((alertId) => <li key={alertId}><code>{alertId}</code></li>)}
              </ul>
            )}
            <div className="incident-rca__actions">
              {actions.includes('link-alert') ? <button type="button" onClick={() => setDialog({ action: 'link-alert', overrideOffered: false })}>Link alert</button> : null}
              {actions.includes('unlink-alert') ? <button type="button" onClick={() => setDialog({ action: 'unlink-alert', overrideOffered: false })}>Unlink alert</button> : null}
            </div>
          </section>
        );
        break;
      case 'Impact':
        body = withRca((revision) => (
          <div className="incident-rca__stack">
            <section className="incident-rca__panel" aria-labelledby="incident-impact-heading">
              <h3 id="incident-impact-heading">Services affected according to analysis revision {revision.revisionNo}</h3>
              <ImpactedServicesTable
                services={revision.impactedServices}
                caption="Services affected according to the analysis"
                emptyMessage="The analysis found no business services that include the affected entities."
                onCheck={setImpactServiceId}
              />
            </section>
            {impactServiceId ? (
              <section className="incident-rca__panel" aria-labelledby="incident-impact-now-heading">
                <h3 id="incident-impact-now-heading">Current impact</h3>
                <ServiceImpactCheck key={impactServiceId} session={session} tenantId={tenantId} serviceId={impactServiceId} />
              </section>
            ) : null}
          </div>
        ));
        break;
      case 'Topology':
        body = <TopologyPanel session={session} tenantId={tenantId} entityId={incident.rootEntityId} headingId="incident-topology-heading" title="Dependencies around the root entity" />;
        break;
      case 'Timeline':
      case 'Audit':
      case 'Notes':
        body = (
          <EventHistory
            read={eventsRead}
            onlyNotes={activeTab === 'Notes'}
            showActor={activeTab === 'Audit'}
            onRetry={reloadIncident}
            onAddNote={activeTab === 'Notes' ? () => setDialog({ action: 'note', overrideOffered: false }) : undefined}
          />
        );
        break;
      case 'ITSM':
        body = (
          <FeatureAvailabilityNotice
            status={{
              availability: 'unavailable',
              title: 'Ticket synchronisation is not available yet',
              detail: `This incident reports its ticket state as "${incident.itsmSyncState ? codeLabel(incident.itsmSyncState).toLowerCase() : 'not reported'}". Ticketing integration is not part of this release.`,
              code: incident.itsmSyncState,
            }}
          />
        );
        break;
      default:
        body = <UnavailableTab tab={activeTab} />;
    }
  }

  return (
    <div className="incident-rca" data-testid={mode === 'rca' ? 'rca-workspace' : 'incident-detail'} data-incident-version={incident.version}>
      {header}
      {body}
      {dialog ? (
        <ActionDialog
          action={dialog.action}
          incident={incident}
          overrideOffered={dialog.overrideOffered}
          session={session}
          tenantId={tenantId}
          linkedAlerts={alertsLinkedByHistory(events)}
          submitting={submitting}
          onCancel={() => setDialog(null)}
          onSubmit={(input) => runAction(dialog.action, input)}
        />
      ) : null}
    </div>
  );
};

const UnavailableTab: React.FC<{ tab: string }> = ({ tab }) => (
  <FeatureAvailabilityNotice
    status={{
      availability: 'unavailable',
      title: `${tab} is not available yet`,
      detail: `${UNAVAILABLE_TABS[tab] ?? 'This view is not connected in this release.'} Nothing is shown in its place.`,
      code: null,
    }}
  />
);

const EventHistory: React.FC<{
  read: Read<readonly IncidentEventRecord[]>;
  onlyNotes: boolean;
  showActor: boolean;
  onRetry: () => void;
  onAddNote?: () => void;
}> = ({ read, onlyNotes, showActor, onRetry, onAddNote }) => {
  const items = (read.value ?? []).filter((event) => !onlyNotes || event.type === 'NOTE');
  const state = readDataState({ loading: read.loading && !read.value, failure: read.failure, itemCount: read.value ? items.length : null }, 'item');
  const title = onlyNotes ? 'Notes' : showActor ? 'Audit history' : 'Timeline';
  return (
    <section className="incident-rca__panel" aria-labelledby="incident-history-heading" data-testid="incident-history">
      <h3 id="incident-history-heading">{title}</h3>
      {onAddNote ? <div className="incident-rca__actions"><button type="button" onClick={onAddNote}>Add note</button></div> : null}
      <ReadStatus
        state={state}
        failure={read.failure}
        scope="item"
        loadingTitle="Loading incident history"
        emptyTitle={onlyNotes ? 'No notes yet' : 'No history recorded'}
        emptyMessage={onlyNotes ? 'No notes have been added to this incident.' : 'The server returned no history for this incident.'}
        onRetry={onRetry}
      />
      {state === 'normal' ? (
        showActor ? (
          <div className="incident-rca__table-scroll" role="region" aria-label="Audit history table" tabIndex={0}>
            <table className="incident-rca__table">
              <caption className="sr-only">Who changed this incident, when and why</caption>
              <thead><tr><th scope="col">When</th><th scope="col">Change</th><th scope="col">By</th><th scope="col">Reason</th></tr></thead>
              <tbody>
                {items.map((event) => (
                  <tr key={event.eventId}><td>{formatWhen(event.occurredAt)}</td><td>{eventLabel(event.type)}</td><td>{event.actor}</td><td>{event.reason ?? 'None given'}</td></tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <ol className="incident-rca__timeline">
            {items.map((event) => (
              <li key={event.eventId} data-event-type={event.type}>
                <strong>{eventLabel(event.type)}</strong> <span className="incident-rca__hint">{formatWhen(event.occurredAt)} · {event.actor}</span>
                {event.reason ? <p>{event.reason}</p> : null}
              </li>
            ))}
          </ol>
        )
      ) : null}
    </section>
  );
};

const RevisionHistory: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  rcaId: string;
  selected: number | null;
  refreshKey: number;
  onSelect: (revisionNo: number) => void;
}> = ({ session, tenantId, rcaId, selected, refreshKey, onSelect }) => {
  const [key, setKey] = useState(0);
  const [read, setRead] = useState<Read<readonly RcaRevisionRecord[]>>(idle);
  useEffect(() => {
    const controller = new AbortController();
    setRead(idle);
    listRcaRevisions(session, tenantId, rcaId, controller.signal).then((next) => {
      if (!controller.signal.aborted) setRead(next.kind === 'ok' ? { loading: false, failure: null, value: next.revisions } : { loading: false, failure: next, value: null });
    });
    return () => controller.abort();
  }, [session, tenantId, rcaId, refreshKey, key]);
  const state = readDataState({ loading: read.loading, failure: read.failure, itemCount: read.value ? read.value.length : null }, 'item');
  return (
    <section className="incident-rca__panel" aria-labelledby="rca-revisions-heading">
      <h3 id="rca-revisions-heading">Analysis revisions</h3>
      <p className="incident-rca__hint">Each run that saw different evidence created a new, unchangeable revision. Choose one to see its result on the other tabs.</p>
      <ReadStatus state={state} failure={read.failure} scope="item" loadingTitle="Loading revisions" emptyTitle="No revisions" emptyMessage="No analysis revisions are recorded." onRetry={() => setKey((k) => k + 1)} />
      {state === 'normal' && read.value ? <RevisionList revisions={read.value} selected={selected} onSelect={onSelect} /> : null}
    </section>
  );
};
