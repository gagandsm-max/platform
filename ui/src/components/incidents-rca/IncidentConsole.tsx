import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { availabilityFromRead, type FeatureAvailability } from '../../platform/feature-availability';
import {
  INCIDENT_PRIORITIES,
  INCIDENT_TITLE_MAX,
  correlateIncidents,
  createIncident,
  createIncidentIssues,
  listAlertChoices,
  listIncidents,
  type AlertChoice,
  type IncidentRecord,
} from '../../platform/incident-rca-client';
import {
  entityLabel,
  formatWhen,
  incidentContextHref,
  incidentStateLabel,
  priorityLabel,
  rcaStatusLabel,
  readIncidentContext,
} from '../../platform/incident-rca-vm';
import { readDataState, technicalSummary } from '../../platform/provisioning-vm';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { OutcomeNotice, ReadStatus } from '../provisioning/ProvisioningStatus';
import { Dialog, Field, navigateInApp, replaceQuery, useEntityNames } from './shared';

const PAGE_SIZE = 25;

const TAB_STATES: Readonly<Record<string, string>> = {
  Open: 'OPEN',
  Acknowledged: 'ACKNOWLEDGED',
  Investigating: 'INVESTIGATING',
  Resolved: 'RESOLVED',
  Closed: 'CLOSED',
};

interface IncidentConsoleProps {
  readonly session: CoreApiSession;
  readonly tenantId: string;
  readonly activeTab: string;
  readonly onAvailability: (availability: FeatureAvailability) => void;
}

interface CreateDraft {
  title: string;
  priority: string;
  reason: string;
  alertIds: ReadonlySet<string>;
}

const EMPTY_CREATE: CreateDraft = { title: '', priority: 'P2', reason: '', alertIds: new Set() };

export const IncidentConsole: React.FC<IncidentConsoleProps> = ({ session, tenantId, activeTab, onAvailability }) => {
  const initial = readIncidentContext(window.location.search);
  const [priority, setPriority] = useState(initial.priority);
  const [owner, setOwner] = useState(initial.owner);
  const [ownerDraft, setOwnerDraft] = useState(initial.owner);
  const [page, setPage] = useState(1);
  const [listKey, setListKey] = useState(0);
  const [list, setList] = useState<{ loading: boolean; failure: CoreFailure | null; incidents: readonly IncidentRecord[] | null; mayHaveMore: boolean }>(
    { loading: true, failure: null, incidents: null, mayHaveMore: false },
  );
  const [firstRead, setFirstRead] = useState<CoreFailure | null | undefined>(undefined);
  const [dialog, setDialog] = useState<'create' | 'correlate' | null>(null);
  const [outcome, setOutcome] = useState<{ tone: 'success' | 'error'; title?: string; message: string; technical: string | null } | null>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const state = TAB_STATES[activeTab] ?? null;

  useEffect(() => {
    if (!state) return undefined;
    const controller = new AbortController();
    setList((current) => ({ ...current, loading: true, failure: null }));
    listIncidents(session, tenantId, { state, priority: priority || null, owner: owner || null, page, limit: PAGE_SIZE }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      if (next.kind === 'ok') {
        setList({ loading: false, failure: null, incidents: next.incidents, mayHaveMore: next.mayHaveMore });
        setFirstRead((current) => (current === undefined ? null : current));
      } else {
        setList({ loading: false, failure: next, incidents: null, mayHaveMore: false });
        setFirstRead((current) => (current === undefined ? next : current));
      }
    });
    return () => controller.abort();
  }, [session, tenantId, state, priority, owner, page, listKey]);

  useEffect(() => {
    if (firstRead !== undefined) onAvailability(availabilityFromRead('Incidents', firstRead).availability);
  }, [firstRead, onAvailability]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  useEffect(() => {
    replaceQuery(incidentContextHref(window.location.pathname, { priority, owner }));
  }, [priority, owner]);

  const names = useEntityNames(session, tenantId, list.incidents?.map((incident) => incident.rootEntityId) ?? []);

  if (firstRead && firstRead.kind === 'not-found') {
    return <FeatureAvailabilityNotice status={availabilityFromRead('Incidents', firstRead)} headingLevel={2} />;
  }

  if (!state) {
    return (
      <FeatureAvailabilityNotice
        headingLevel={2}
        status={{
          availability: 'unavailable',
          title: 'Suppressed incidents are not available',
          detail: 'The incident service does not record suppression for incidents yet. Nothing is shown in its place.',
          code: null,
        }}
      />
    );
  }

  const listState = readDataState(
    { loading: list.loading, failure: list.failure, itemCount: list.incidents ? list.incidents.length : null },
    'collection',
  );

  const openIncident = (incidentId: string) =>
    navigateInApp(incidentContextHref('/incident-detail', { incidentId, priority, owner }));

  return (
    <div className="incident-rca" data-testid="incident-console">
      <div className="incident-rca__toolbar">
        <form
          className="incident-rca__filters"
          aria-label="Incident filters"
          onSubmit={(event) => {
            event.preventDefault();
            setPage(1);
            setOwner(ownerDraft.trim());
          }}
        >
          <div className="incident-rca__field">
            <label htmlFor="incident-filter-priority">Priority</label>
            <select id="incident-filter-priority" value={priority} onChange={(event) => { setPage(1); setPriority(event.target.value); }}>
              <option value="">Any priority</option>
              {INCIDENT_PRIORITIES.map((p) => <option key={p} value={p}>{priorityLabel(p)}</option>)}
            </select>
          </div>
          <div className="incident-rca__field">
            <label htmlFor="incident-filter-owner">Owner</label>
            <input id="incident-filter-owner" type="text" value={ownerDraft} maxLength={255} onChange={(event) => setOwnerDraft(event.target.value)} />
          </div>
          <button type="submit">Apply</button>
        </form>
        <div className="incident-rca__actions">
          <button type="button" onClick={() => setListKey((key) => key + 1)}>Refresh</button>
          <button type="button" className="button button--secondary" onClick={() => { setOutcome(null); setDialog('correlate'); }}>Group open alerts</button>
          <button type="button" className="button button--primary" onClick={() => { setOutcome(null); setDialog('create'); }}>New incident</button>
        </div>
      </div>

      {outcome ? (
        <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message} technical={outcome.technical} testId="incident-console-outcome" />
      ) : null}

      <ReadStatus
        state={listState}
        failure={list.failure}
        scope="collection"
        loadingTitle="Loading incidents"
        emptyTitle={`No ${activeTab.toLowerCase()} incidents`}
        emptyMessage={`The server returned no ${activeTab.toLowerCase()} incidents${priority || owner ? ' for these filters' : ''}.`}
        onRetry={() => setListKey((key) => key + 1)}
      />

      {listState === 'normal' && list.incidents ? (
        <div className="incident-rca__table-scroll" role="region" aria-label="Incidents table" tabIndex={0}>
          <table className="incident-rca__table">
            <caption className="sr-only">{activeTab} incidents</caption>
            <thead>
              <tr>
                <th scope="col">Incident</th>
                <th scope="col">Priority</th>
                <th scope="col">State</th>
                <th scope="col">Owner</th>
                <th scope="col">Root entity</th>
                <th scope="col">Analysis</th>
                <th scope="col">Opened</th>
              </tr>
            </thead>
            <tbody>
              {list.incidents.map((incident) => (
                <tr key={incident.incidentId} data-incident-id={incident.incidentId}>
                  <td>
                    <a
                      className="incident-rca__row-link"
                      href={incidentContextHref('/incident-detail', { incidentId: incident.incidentId, priority, owner })}
                      onClick={(event) => { event.preventDefault(); openIncident(incident.incidentId); }}
                    >
                      {incident.title}
                    </a>
                  </td>
                  <td data-priority={incident.priority}>{priorityLabel(incident.priority)}</td>
                  <td data-state={incident.state}>{incidentStateLabel(incident.state)}</td>
                  <td>{incident.ownerRef ?? 'Unassigned'}</td>
                  <td>{incident.rootEntityId ? entityLabel(incident.rootEntityId, names) : 'Not recorded'}</td>
                  <td>{rcaStatusLabel(incident.rcaStatus)}</td>
                  <td>{formatWhen(incident.openedAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : null}

      {list.incidents ? (
        <div className="incident-rca__pager" role="group" aria-label="Incident pages">
          <button type="button" disabled={page <= 1} onClick={() => setPage((p) => Math.max(1, p - 1))}>Previous</button>
          <span>Page {page}</span>
          <button type="button" disabled={!list.mayHaveMore} onClick={() => setPage((p) => p + 1)}>Next</button>
        </div>
      ) : null}

      {dialog === 'create' ? (
        <CreateIncidentDialog
          session={session}
          tenantId={tenantId}
          onClose={() => setDialog(null)}
          onCreated={(incident) => {
            setDialog(null);
            setOutcome({ tone: 'success', message: `Incident "${incident.title}" created as ${priorityLabel(incident.priority)}. It is open and not yet analysed.`, technical: `incident ${incident.incidentId} · version ${incident.version}` });
            setFocusOutcome((n) => n + 1);
            setListKey((key) => key + 1);
          }}
        />
      ) : null}
      {dialog === 'correlate' ? (
        <CorrelateDialog
          session={session}
          tenantId={tenantId}
          onClose={() => setDialog(null)}
          onDone={(result) => {
            setDialog(null);
            setOutcome(result);
            setFocusOutcome((n) => n + 1);
            setListKey((key) => key + 1);
          }}
        />
      ) : null}
    </div>
  );
};

const CreateIncidentDialog: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  onClose: () => void;
  onCreated: (incident: IncidentRecord) => void;
}> = ({ session, tenantId, onClose, onCreated }) => {
  const [draft, setDraft] = useState<CreateDraft>(EMPTY_CREATE);
  const [errors, setErrors] = useState<{ title?: string; reason?: string }>({});
  const [alerts, setAlerts] = useState<readonly AlertChoice[] | null | 'unavailable'>(null);
  const [submitting, setSubmitting] = useState(false);
  const [failure, setFailure] = useState<CoreFailure | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    listAlertChoices(session, tenantId, controller.signal).then((next) => {
      if (!controller.signal.aborted) setAlerts(next.kind === 'ok' ? next.alerts.filter((a) => !a.incidentId) : 'unavailable');
    });
    return () => controller.abort();
  }, [session, tenantId]);

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (submitting) return;
    const next: { title?: string; reason?: string } = {};
    if (draft.title.trim().length === 0) next.title = 'Enter a title.';
    else if (draft.title.trim().length > INCIDENT_TITLE_MAX) next.title = `Use at most ${INCIDENT_TITLE_MAX} characters.`;
    if (draft.reason.trim().length === 0) next.reason = 'Enter why this incident is being opened.';
    setErrors(next);
    if (next.title || next.reason) {
      document.getElementById(next.title ? 'incident-create-title' : 'incident-create-reason')?.focus();
      return;
    }
    const input = { title: draft.title, priority: draft.priority, reason: draft.reason, linkedAlertIds: [...draft.alertIds] };
    if (createIncidentIssues(input).length > 0) return;
    setSubmitting(true);
    setFailure(null);
    const result = await createIncident(session, tenantId, input);
    setSubmitting(false);
    if (result.kind === 'created') onCreated(result.incident);
    else setFailure(result);
  };

  return (
    <Dialog titleId="incident-create-heading" title="New incident" onClose={onClose} testId="incident-create-dialog">
      <form className="incident-rca__form" onSubmit={submit} noValidate>
        <Field id="incident-create-title" label="Title (required)" error={errors.title}>
          {(aria) => (
            <input {...aria} type="text" aria-required="true" value={draft.title} maxLength={INCIDENT_TITLE_MAX}
              onChange={(event) => setDraft({ ...draft, title: event.target.value })} />
          )}
        </Field>
        <Field id="incident-create-priority" label="Priority">
          {(aria) => (
            <select {...aria} value={draft.priority} onChange={(event) => setDraft({ ...draft, priority: event.target.value })}>
              {INCIDENT_PRIORITIES.map((p) => <option key={p} value={p}>{priorityLabel(p)}</option>)}
            </select>
          )}
        </Field>
        <fieldset className="incident-rca__fieldset">
          <legend>Alerts to link (optional)</legend>
          {alerts === null ? <p role="status">Loading alerts…</p>
            : alerts === 'unavailable' ? <p>Alerts could not be listed. You can link alerts after the incident is created.</p>
              : alerts.length === 0 ? <p>No uncorrelated alerts are available to link.</p>
                : alerts.map((alert) => (
                  <label key={alert.alertId} className="incident-rca__choice">
                    <input
                      type="checkbox"
                      checked={draft.alertIds.has(alert.alertId)}
                      onChange={(event) => {
                        const ids = new Set(draft.alertIds);
                        if (event.target.checked) ids.add(alert.alertId); else ids.delete(alert.alertId);
                        setDraft({ ...draft, alertIds: ids });
                      }}
                    />
                    {alert.alertKey}
                  </label>
                ))}
        </fieldset>
        <Field id="incident-create-reason" label="Reason (required, recorded in the incident history)" error={errors.reason}>
          {(aria) => (
            <textarea {...aria} rows={3} aria-required="true" value={draft.reason} maxLength={4000}
              onChange={(event) => setDraft({ ...draft, reason: event.target.value })} />
          )}
        </Field>
        {failure ? (
          <p className="incident-rca__field-error" role="alert" data-testid="incident-create-failure">
            The incident was not created. {failure.kind === 'validation' ? 'Check the details and try again.' : 'Try again.'}
            {' '}<span className="incident-rca__reference">{technicalSummary(failure)}</span>
          </p>
        ) : null}
        <div className="incident-rca__actions">
          <button type="submit" className="button button--primary" disabled={submitting}>{submitting ? 'Creating…' : 'Create incident'}</button>
          <button type="button" onClick={onClose}>Cancel</button>
        </div>
      </form>
    </Dialog>
  );
};

const CorrelateDialog: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  onClose: () => void;
  onDone: (outcome: { tone: 'success' | 'error'; title?: string; message: string; technical: string | null }) => void;
}> = ({ session, tenantId, onClose, onDone }) => {
  const [submitting, setSubmitting] = useState(false);
  const confirm = async () => {
    if (submitting) return;
    setSubmitting(true);
    const result = await correlateIncidents(session, tenantId);
    setSubmitting(false);
    if (result.kind === 'correlated') {
      onDone({
        tone: 'success',
        message: result.incidents.length === 0
          ? 'No open alerts needed grouping. No incidents were created or changed.'
          : `${result.incidents.length} incident${result.incidents.length === 1 ? ' was' : 's were'} created or updated from open alerts.`,
        technical: result.incidents.map((incident) => incident.incidentId).join(', ') || null,
      });
    } else {
      onDone({ tone: 'error', title: 'Alerts were not grouped', message: 'The Core did not confirm the grouping. Refresh to see whether any incidents changed.', technical: technicalSummary(result) });
    }
  };
  return (
    <Dialog titleId="incident-correlate-heading" title="Group open alerts into incidents" onClose={onClose} testId="incident-correlate-dialog">
      <p>
        The Core groups open alerts that are not yet in an incident, using current dependency information, and
        creates or updates one incident per suspected root. This changes incidents for your whole tenant.
      </p>
      <div className="incident-rca__actions">
        <button type="button" className="button button--primary" disabled={submitting} onClick={confirm}>
          {submitting ? 'Grouping…' : 'Group alerts'}
        </button>
        <button type="button" onClick={onClose}>Cancel</button>
      </div>
    </Dialog>
  );
};
