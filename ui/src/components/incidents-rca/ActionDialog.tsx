import React, { useEffect, useState } from 'react';
import type { CoreApiSession } from '../../platform/core-api-http';
import {
  INCIDENT_ASSIGNEE_MAX,
  INCIDENT_NOTE_MAX,
  INCIDENT_PRIORITIES,
  INCIDENT_REASON_MAX,
  INCIDENT_TITLE_MAX,
  listAlertChoices,
  listIncidents,
  type AlertChoice,
  type IncidentActionInput,
  type IncidentRecord,
  type SplitInput,
} from '../../platform/incident-rca-client';
import {
  ACTION_LABELS,
  CONFIRMED_ACTIONS,
  REASON_REQUIRED_ACTIONS,
  incidentStateLabel,
  priorityLabel,
  type IncidentUiAction,
} from '../../platform/incident-rca-vm';
import { isUuid } from '../../platform/metric-observations';
import { Dialog, Field } from './shared';

interface Draft {
  reason: string;
  assignee: string;
  priority: string;
  note: string;
  alertId: string;
  manualOverride: boolean;
  evidenceRefs: string;
  newTitle: string;
  selected: ReadonlySet<string>;
}

type Errors = Partial<Record<'reason' | 'assignee' | 'note' | 'alertId' | 'selected' | 'newTitle' | 'priority', string>>;

const FIELD_IDS: Readonly<Record<keyof Errors, string>> = {
  reason: 'incident-action-reason',
  assignee: 'incident-action-assignee',
  note: 'incident-action-note',
  alertId: 'incident-action-alert',
  selected: 'incident-action-selection-0',
  newTitle: 'incident-action-new-title',
  priority: 'incident-action-priority',
};

const CONFIRM_COPY: Partial<Record<IncidentUiAction, string>> = {
  resolve: 'Resolving records that the problem is fixed. The Core checks that linked alerts have recovered unless you choose a manual override.',
  close: 'Closing ends work on the incident. It can be reopened for 7 days.',
  reopen: 'Reopening returns the incident to investigation.',
  merge: 'The selected incidents will be closed and their alerts moved into this incident. This cannot be undone from here.',
  split: 'The selected alerts will move to a new incident.',
};

interface ActionDialogProps {
  readonly action: IncidentUiAction;
  readonly incident: IncidentRecord;
  readonly overrideOffered: boolean;
  readonly session: CoreApiSession;
  readonly tenantId: string;
  readonly linkedAlerts: readonly string[];
  readonly submitting: boolean;
  readonly onCancel: () => void;
  readonly onSubmit: (input: IncidentActionInput | SplitInput) => void;
}

export const ActionDialog: React.FC<ActionDialogProps> = ({
  action, incident, overrideOffered, session, tenantId, linkedAlerts, submitting, onCancel, onSubmit,
}) => {
  const [draft, setDraft] = useState<Draft>({
    reason: '', assignee: incident.ownerRef ?? '', priority: incident.priority, note: '', alertId: '',
    manualOverride: false, evidenceRefs: '', newTitle: '', selected: new Set(),
  });
  const [errors, setErrors] = useState<Errors>({});
  const [alerts, setAlerts] = useState<readonly AlertChoice[] | null | 'unavailable'>(null);
  const [mergeable, setMergeable] = useState<readonly IncidentRecord[] | null | 'unavailable'>(null);

  useEffect(() => {
    if (action !== 'link-alert') return undefined;
    const controller = new AbortController();
    listAlertChoices(session, tenantId, controller.signal).then((next) => {
      if (!controller.signal.aborted) setAlerts(next.kind === 'ok' ? next.alerts.filter((a) => a.incidentId !== incident.incidentId) : 'unavailable');
    });
    return () => controller.abort();
  }, [action, session, tenantId, incident.incidentId]);

  useEffect(() => {
    if (action !== 'merge') return undefined;
    const controller = new AbortController();
    listIncidents(session, tenantId, { page: 1, limit: 50 }, controller.signal).then((next) => {
      if (!controller.signal.aborted) {
        setMergeable(next.kind === 'ok'
          ? next.incidents.filter((i) => i.incidentId !== incident.incidentId && i.state !== 'CLOSED')
          : 'unavailable');
      }
    });
    return () => controller.abort();
  }, [action, session, tenantId, incident.incidentId]);

  const set = (patch: Partial<Draft>) => {
    setDraft((current) => ({ ...current, ...patch }));
    setErrors({});
  };

  const toggle = (id: string, on: boolean) => {
    const next = new Set(draft.selected);
    if (on) next.add(id); else next.delete(id);
    set({ selected: next });
  };

  const validate = (): Errors => {
    const found: Errors = {};
    const reason = draft.reason.trim();
    if (REASON_REQUIRED_ACTIONS.has(action) && reason.length === 0) found.reason = 'Enter a reason; it is recorded in the incident history.';
    if (reason.length > INCIDENT_REASON_MAX) found.reason = `Use at most ${INCIDENT_REASON_MAX} characters.`;
    if (action === 'assign' && draft.assignee.trim().length === 0) found.assignee = 'Enter who should own this incident.';
    if (action === 'note' && draft.note.trim().length === 0) found.note = 'Enter the note.';
    if ((action === 'link-alert' || action === 'unlink-alert') && !isUuid(draft.alertId.trim())) found.alertId = 'Choose an alert.';
    if ((action === 'merge' || action === 'split') && draft.selected.size === 0) {
      found.selected = action === 'merge' ? 'Choose at least one incident to merge in.' : 'Choose at least one alert to move.';
    }
    if (action === 'split' && draft.newTitle.trim().length > INCIDENT_TITLE_MAX) found.newTitle = `Use at most ${INCIDENT_TITLE_MAX} characters.`;
    return found;
  };

  const build = (): IncidentActionInput | SplitInput => {
    const reason = draft.reason.trim();
    switch (action) {
      case 'acknowledge': return { action, reason };
      case 'assign': return { action, assigneeRef: draft.assignee, reason };
      case 'priority': return { action, priority: draft.priority, reason };
      case 'note': return { action, note: draft.note };
      case 'link-alert':
      case 'unlink-alert': return { action, alertId: draft.alertId.trim().toLowerCase(), reason };
      case 'resolve': return {
        action, reason, manualOverride: draft.manualOverride,
        evidenceRefs: draft.evidenceRefs.split('\n').map((line) => line.trim()).filter((line) => line.length > 0),
      };
      case 'close':
      case 'reopen': return { action, reason };
      case 'merge': return { action, reason, sourceIncidentIds: [...draft.selected] };
      case 'split': return { alertIds: [...draft.selected], newTitle: draft.newTitle.trim() || null, reason };
      default: return { action: 'note', note: draft.note };
    }
  };

  const submit = (event: React.FormEvent) => {
    event.preventDefault();
    if (submitting) return;
    const found = validate();
    setErrors(found);
    const first = (Object.keys(FIELD_IDS) as (keyof Errors)[]).find((key) => found[key]);
    if (first) {
      document.getElementById(FIELD_IDS[first])?.focus();
      return;
    }
    onSubmit(build());
  };

  const confirmed = CONFIRMED_ACTIONS.has(action);
  const submitLabel = action === 'resolve' && draft.manualOverride ? 'Resolve with manual override' : `Confirm: ${ACTION_LABELS[action].toLowerCase()}`;
  const reasonRequired = REASON_REQUIRED_ACTIONS.has(action);
  const selectionChoices: readonly { id: string; label: string }[] | null | 'unavailable' =
    action === 'merge'
      ? (mergeable === null || mergeable === 'unavailable' ? mergeable
        : mergeable.map((i) => ({ id: i.incidentId, label: `${i.title} (${priorityLabel(i.priority)}, ${incidentStateLabel(i.state).toLowerCase()})` })))
      : action === 'split' ? linkedAlerts.map((id) => ({ id, label: id })) : null;

  return (
    <Dialog titleId="incident-action-heading" title={`${ACTION_LABELS[action]}: ${incident.title}`} onClose={onCancel} testId="incident-action-dialog">
      <form className="incident-rca__form" onSubmit={submit} noValidate data-action={action}>
        {confirmed ? <p className="incident-rca__note" data-testid="incident-action-confirm-copy">{CONFIRM_COPY[action]}</p> : null}

        {action === 'assign' ? (
          <Field id={FIELD_IDS.assignee} label="Owner (required)" error={errors.assignee}>
            {(aria) => <input {...aria} type="text" aria-required="true" maxLength={INCIDENT_ASSIGNEE_MAX} value={draft.assignee} onChange={(e) => set({ assignee: e.target.value })} />}
          </Field>
        ) : null}

        {action === 'priority' ? (
          <Field id={FIELD_IDS.priority} label="New priority">
            {(aria) => (
              <select {...aria} value={draft.priority} onChange={(e) => set({ priority: e.target.value })}>
                {INCIDENT_PRIORITIES.map((p) => <option key={p} value={p}>{priorityLabel(p)}</option>)}
              </select>
            )}
          </Field>
        ) : null}

        {action === 'note' ? (
          <Field id={FIELD_IDS.note} label="Note (required)" error={errors.note}>
            {(aria) => <textarea {...aria} rows={4} aria-required="true" maxLength={INCIDENT_NOTE_MAX} value={draft.note} onChange={(e) => set({ note: e.target.value })} />}
          </Field>
        ) : null}

        {action === 'link-alert' ? (
          <Field id={FIELD_IDS.alertId} label="Alert (required)" error={errors.alertId}
            hint={alerts === 'unavailable' ? 'Alerts could not be listed; enter the alert reference instead.' : undefined}>
            {(aria) => (alerts === null ? <select {...aria} disabled><option>Loading alerts…</option></select>
              : alerts === 'unavailable' || alerts.length === 0
                ? <input {...aria} type="text" spellCheck={false} maxLength={36} value={draft.alertId} onChange={(e) => set({ alertId: e.target.value })} />
                : (
                  <select {...aria} aria-required="true" value={draft.alertId} onChange={(e) => set({ alertId: e.target.value })}>
                    <option value="">Choose an alert</option>
                    {alerts.map((alert) => (
                      <option key={alert.alertId} value={alert.alertId}>{alert.alertKey}{alert.incidentId ? ' (in another incident)' : ''}</option>
                    ))}
                  </select>
                ))}
          </Field>
        ) : null}

        {action === 'unlink-alert' ? (
          <Field id={FIELD_IDS.alertId} label="Alert (required)" error={errors.alertId}
            hint={linkedAlerts.length === 0 ? 'No links are recorded in the incident history; enter the alert reference.' : undefined}>
            {(aria) => (linkedAlerts.length === 0
              ? <input {...aria} type="text" spellCheck={false} maxLength={36} value={draft.alertId} onChange={(e) => set({ alertId: e.target.value })} />
              : (
                <select {...aria} aria-required="true" value={draft.alertId} onChange={(e) => set({ alertId: e.target.value })}>
                  <option value="">Choose an alert</option>
                  {linkedAlerts.map((id) => <option key={id} value={id}>{id}</option>)}
                </select>
              ))}
          </Field>
        ) : null}

        {selectionChoices !== null ? (
          <fieldset className="incident-rca__fieldset" aria-describedby={errors.selected ? 'incident-action-selection-error' : undefined}>
            <legend>{action === 'merge' ? 'Incidents to merge into this one (required)' : 'Alerts to move (required)'}</legend>
            {selectionChoices === 'unavailable' ? <p>The list could not be loaded. Nothing can be selected.</p>
              : selectionChoices.length === 0 ? (
                <p>{action === 'merge' ? 'No other open incidents are available.' : 'No alert links are recorded in the incident history, so alerts cannot be chosen here.'}</p>
              ) : selectionChoices.map((choice, index) => (
                <label key={choice.id} className="incident-rca__choice">
                  <input
                    id={`incident-action-selection-${index}`}
                    type="checkbox"
                    checked={draft.selected.has(choice.id)}
                    aria-invalid={errors.selected ? true : undefined}
                    onChange={(e) => toggle(choice.id, e.target.checked)}
                  />
                  {choice.label}
                </label>
              ))}
            {errors.selected ? <p id="incident-action-selection-error" className="incident-rca__field-error">{errors.selected}</p> : null}
          </fieldset>
        ) : null}

        {action === 'split' ? (
          <Field id={FIELD_IDS.newTitle} label="Title for the new incident (optional)" error={errors.newTitle}>
            {(aria) => <input {...aria} type="text" maxLength={INCIDENT_TITLE_MAX} value={draft.newTitle} onChange={(e) => set({ newTitle: e.target.value })} />}
          </Field>
        ) : null}

        {action === 'resolve' ? (
          <>
            <div className={overrideOffered ? 'incident-rca__override incident-rca__override--offered' : 'incident-rca__override'}>
              <label className="incident-rca__choice" htmlFor="incident-action-override">
                <input
                  id="incident-action-override"
                  type="checkbox"
                  checked={draft.manualOverride}
                  aria-describedby="incident-action-override-hint"
                  onChange={(e) => set({ manualOverride: e.target.checked })}
                />
                Resolve even though linked alerts have not recovered (manual override)
              </label>
              <span id="incident-action-override-hint" className="incident-rca__hint">
                {overrideOffered
                  ? 'The Core reported that linked alerts have not recovered. Only override if you have confirmed the problem is fixed; your reason is recorded.'
                  : 'Leave this unticked to let the Core check that linked alerts have recovered.'}
              </span>
            </div>
            <Field id="incident-action-evidence" label="Evidence references (optional, one per line)">
              {(aria) => <textarea {...aria} rows={2} value={draft.evidenceRefs} onChange={(e) => set({ evidenceRefs: e.target.value })} />}
            </Field>
          </>
        ) : null}

        {action !== 'note' ? (
          <Field id={FIELD_IDS.reason} label={reasonRequired ? 'Reason (required, recorded in the incident history)' : 'Reason (optional)'} error={errors.reason}>
            {(aria) => (
              <textarea {...aria} rows={3} aria-required={reasonRequired ? 'true' : undefined} maxLength={INCIDENT_REASON_MAX}
                value={draft.reason} onChange={(e) => set({ reason: e.target.value })} />
            )}
          </Field>
        ) : null}

        <div className="incident-rca__actions">
          <button type="submit" className="button button--primary" disabled={submitting} data-testid="incident-action-submit">
            {submitting ? 'Applying…' : confirmed ? submitLabel : ACTION_LABELS[action]}
          </button>
          <button type="button" onClick={onCancel} disabled={submitting}>Cancel</button>
        </div>
      </form>
    </Dialog>
  );
};
