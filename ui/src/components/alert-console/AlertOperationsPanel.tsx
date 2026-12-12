import React, { useCallback, useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import {
  MUTE_REASON_MAX,
  NOTE_MAX,
  REASON_MAX,
  ASSIGNEE_MAX,
  applyAlertAction,
  readAlertEvents,
  unmuteAlert,
  type ActionOutcome,
  type AlertAction,
  type AlertLifecycleEvent,
  type AlertRecord,
} from '../../platform/alert-operations-client';
import {
  actionSuccessCopy,
  describeLifecycleEvent,
  lifecycleLabel,
  operationFailureCopy,
  type OperationKind,
} from '../../platform/alert-operations-vm';
import { availabilityFromRead } from '../../platform/feature-availability';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { OutcomeNotice, TechnicalDetails } from '../provisioning/ProvisioningStatus';
import { technicalSummary } from '../../platform/provisioning-vm';

export interface OperableAlert {
  readonly alertId: string;
  readonly alertKey: string;
  readonly version: number;
  readonly lifecycleState: string;
  readonly overlayFlags: readonly string[];
  readonly assigneeRef: string | null;
}

interface AlertOperationsPanelProps {
  readonly session: CoreApiSession;
  readonly tenantId: string;
  readonly alert: OperableAlert;
  /** Server state returned by a successful action. */
  readonly onUpdated: (alert: AlertRecord) => void;
  /** Re-read the alert so the screen shows current server state. */
  readonly onReload: () => void;
}

type FormAction = 'assign' | 'note' | 'mute' | 'resolve' | 'close';
type OpenerKey = FormAction | 'acknowledge' | 'unmute';
type Outcome = { tone: 'success' | 'error'; title: string; message: string; technical: string | null };
type EventsRead = { loading: boolean; failure: CoreFailure | null; items: readonly AlertLifecycleEvent[] };

const CONFIRMED: ReadonlySet<FormAction> = new Set(['mute', 'resolve', 'close']);
const ACKABLE = new Set(['NEW', 'ASSIGNED']);

const formatTime = (iso: string): string => {
  const parsed = Date.parse(iso);
  return Number.isNaN(parsed) ? iso : new Date(parsed).toLocaleString();
};

const toLocalInput = (ms: number): string => {
  const d = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const localInputToInstant = (value: string): string | null => {
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value)) return null;
  const ms = new Date(value).getTime();
  return Number.isNaN(ms) ? null : new Date(ms).toISOString();
};

const TITLES: Record<FormAction, string> = {
  assign: 'Assign alert',
  note: 'Add a note',
  mute: 'Mute alert',
  resolve: 'Resolve alert',
  close: 'Close alert',
};

export const AlertOperationsPanel: React.FC<AlertOperationsPanelProps> = ({ session, tenantId, alert, onUpdated, onReload }) => {
  const [events, setEvents] = useState<EventsRead>({ loading: true, failure: null, items: [] });
  const [eventsKey, setEventsKey] = useState(0);
  const [open, setOpen] = useState<FormAction | null>(null);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState<OpenerKey | null>(null);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [fields, setFields] = useState({ assigneeRef: '', reason: '', note: '', until: '', unmuteReason: '' });
  const [errors, setErrors] = useState<Record<string, string>>({});
  const openerRefs = useRef<Partial<Record<OpenerKey, HTMLButtonElement | null>>>({});
  const outcomeRef = useRef<HTMLDivElement | null>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement | null>(null);
  const firstFieldRef = useRef<HTMLInputElement | HTMLTextAreaElement | null>(null);
  const alertIdRef = useRef(alert.alertId);
  alertIdRef.current = alert.alertId;

  useEffect(() => {
    const controller = new AbortController();
    setEvents((current) => ({ ...current, loading: true, failure: null }));
    readAlertEvents(session, tenantId, alert.alertId, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      setEvents(result.state === 'ok'
        ? { loading: false, failure: null, items: result.value }
        : { loading: false, failure: result.failure, items: [] });
    });
    return () => controller.abort();
  }, [session, tenantId, alert.alertId, eventsKey]);

  useEffect(() => {
    setOpen(null);
    setConfirming(false);
    setOutcome(null);
    setErrors({});
  }, [alert.alertId]);

  useEffect(() => {
    if (outcome) outcomeRef.current?.focus();
  }, [outcome]);

  useEffect(() => {
    if (open && !confirming) firstFieldRef.current?.focus();
    if (open && confirming) confirmHeadingRef.current?.focus();
  }, [open, confirming]);

  const closePanel = useCallback((returnTo: OpenerKey | null) => {
    setOpen(null);
    setConfirming(false);
    setErrors({});
    if (returnTo) requestAnimationFrame(() => openerRefs.current[returnTo]?.focus());
  }, []);

  const openForm = (action: FormAction) => {
    setOutcome(null);
    setErrors({});
    setConfirming(false);
    setFields((f) => ({
      ...f,
      reason: '',
      note: '',
      assigneeRef: action === 'assign' ? alert.assigneeRef ?? '' : f.assigneeRef,
      until: action === 'mute' ? toLocalInput(Date.now() + 60 * 60 * 1000) : f.until,
    }));
    setOpen(action);
  };

  const finish = (operation: OperationKind & OpenerKey, submittedFor: string, result: ActionOutcome) => {
    if (alertIdRef.current !== submittedFor) return;
    setBusy(null);
    if (result.state === 'applied') {
      onUpdated(result.alert);
      const copy = actionSuccessCopy(operation as Parameters<typeof actionSuccessCopy>[0], result.alert, result.noChange);
      setOutcome({ tone: 'success', title: copy.title, message: copy.message, technical: null });
      setOpen(null);
      setConfirming(false);
      setEventsKey((k) => k + 1);
      return;
    }
    const copy = operationFailureCopy(result.failure, operation);
    if (result.failure.kind === 'invalid-input' || result.failure.kind === 'validation') {
      setConfirming(false);
    } else {
      setOpen(null);
      setConfirming(false);
    }
    if (copy.reload) {
      onReload();
      setEventsKey((k) => k + 1);
    }
    setOutcome({ tone: 'error', title: copy.title, message: copy.message, technical: copy.technical });
  };

  const run = async (operation: OperationKind & OpenerKey, work: () => Promise<ActionOutcome>) => {
    const submittedFor = alert.alertId;
    setBusy(operation);
    setOutcome(null);
    finish(operation, submittedFor, await work());
  };

  const acknowledge = () => run('acknowledge', () => applyAlertAction(session, tenantId, alert.alertId, { kind: 'acknowledge' }, alert.version));
  const unmute = () => run('unmute', () => unmuteAlert(session, tenantId, alert.alertId, fields.unmuteReason));

  const validate = (action: FormAction): { action: AlertAction | null; issues: Record<string, string> } => {
    const issues: Record<string, string> = {};
    const reason = fields.reason.trim();
    switch (action) {
      case 'assign': {
        const ref = fields.assigneeRef.trim();
        if (!ref) issues.assigneeRef = 'Enter who should own this alert.';
        else if (ref.length > ASSIGNEE_MAX) issues.assigneeRef = `Use at most ${ASSIGNEE_MAX} characters.`;
        if (reason.length > REASON_MAX) issues.reason = `Use at most ${REASON_MAX} characters.`;
        return { action: Object.keys(issues).length ? null : { kind: 'assign', assigneeRef: ref, reason }, issues };
      }
      case 'note': {
        const note = fields.note.trim();
        if (!note) issues.note = 'Enter the note text.';
        else if (note.length > NOTE_MAX) issues.note = `Use at most ${NOTE_MAX} characters.`;
        return { action: Object.keys(issues).length ? null : { kind: 'note', note }, issues };
      }
      case 'mute': {
        const until = localInputToInstant(fields.until);
        if (!until) issues.until = 'Enter the date and time the mute should end.';
        else if (Date.parse(until) <= Date.now()) issues.until = 'Choose a time in the future.';
        if (!reason) issues.reason = 'Enter why this alert is being muted.';
        else if (reason.length > MUTE_REASON_MAX) issues.reason = `Use at most ${MUTE_REASON_MAX} characters.`;
        return { action: Object.keys(issues).length || !until ? null : { kind: 'mute', until, reason }, issues };
      }
      case 'resolve':
      case 'close':
        if (!reason) issues.reason = `Enter why this alert is being ${action === 'close' ? 'closed' : 'resolved'}.`;
        else if (reason.length > REASON_MAX) issues.reason = `Use at most ${REASON_MAX} characters.`;
        return { action: Object.keys(issues).length ? null : { kind: action, reason }, issues };
    }
  };

  const submitForm = (event: React.FormEvent) => {
    event.preventDefault();
    if (!open) return;
    const { action, issues } = validate(open);
    setErrors(issues);
    if (!action) {
      const first = Object.keys(issues)[0];
      requestAnimationFrame(() => document.getElementById(`alert-op-${first}`)?.focus());
      return;
    }
    if (CONFIRMED.has(open) && !confirming) {
      setConfirming(true);
      return;
    }
    const kind = open;
    void run(kind, () => applyAlertAction(session, tenantId, alert.alertId, action, alert.version));
  };

  const fieldProps = (name: string, hintId?: string) => ({
    id: `alert-op-${name}`,
    'aria-invalid': errors[name] ? true : undefined,
    'aria-describedby': [hintId, errors[name] ? `alert-op-${name}-error` : null].filter(Boolean).join(' ') || undefined,
  });
  const fieldError = (name: string) => (errors[name]
    ? <span id={`alert-op-${name}-error`} className="provisioning__field-error">{errors[name]}</span>
    : null);
  const setField = (name: keyof typeof fields) => (event: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) =>
    setFields((f) => ({ ...f, [name]: event.target.value }));

  const unavailable = events.failure && (events.failure.kind === 'not-found' || events.failure.kind === 'forbidden')
    ? availabilityFromRead('Alert history and actions', events.failure)
    : null;
  const closed = alert.lifecycleState === 'CLOSED';
  const muted = alert.overlayFlags.includes('MUTED');
  const disabled = busy !== null || open !== null;

  const confirmCopy = (): string => {
    if (open === 'close') return `Closing is final. A closed alert cannot be acknowledged, assigned, noted, muted or reopened from this console. Reason: “${fields.reason.trim()}”.`;
    if (open === 'resolve') return `The alert will be marked resolved. Reason: “${fields.reason.trim()}”.`;
    const until = localInputToInstant(fields.until);
    return `The alert stays open and keeps being evaluated, but is marked muted until ${until ? formatTime(until) : 'the chosen time'}. Reason: “${fields.reason.trim()}”.`;
  };

  return (
    <div className="alert-ops" data-ops-availability={unavailable ? 'unavailable' : events.loading ? 'loading' : events.failure ? 'error' : 'live'}>
      {outcome ? (
        <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message}
          technical={outcome.technical} testId="alert-ops-outcome" />
      ) : null}

      {unavailable ? (
        <FeatureAvailabilityNotice status={unavailable} headingLevel={3} />
      ) : (
        <>
          <section className="alert-ops__actions" aria-labelledby="alert-ops-actions-heading">
            <h4 id="alert-ops-actions-heading">Actions</h4>
            {closed ? (
              <p className="provisioning__hint">This alert is closed. Closed alerts cannot be changed.</p>
            ) : (
              <div className="provisioning__actions" role="group" aria-label="Alert actions">
                {ACKABLE.has(alert.lifecycleState) ? (
                  <button type="button" ref={(el) => { openerRefs.current.acknowledge = el; }} disabled={disabled} onClick={acknowledge}>
                    {busy === 'acknowledge' ? 'Acknowledging…' : 'Acknowledge'}
                  </button>
                ) : null}
                <button type="button" ref={(el) => { openerRefs.current.assign = el; }} disabled={disabled} onClick={() => openForm('assign')}>Assign…</button>
                <button type="button" ref={(el) => { openerRefs.current.note = el; }} disabled={disabled} onClick={() => openForm('note')}>Add note…</button>
                {muted ? (
                  <button type="button" ref={(el) => { openerRefs.current.unmute = el; }} disabled={disabled} onClick={unmute}>
                    {busy === 'unmute' ? 'Unmuting…' : 'Unmute'}
                  </button>
                ) : (
                  <button type="button" ref={(el) => { openerRefs.current.mute = el; }} disabled={disabled} onClick={() => openForm('mute')}>Mute…</button>
                )}
                {alert.lifecycleState !== 'RESOLVED' ? (
                  <button type="button" ref={(el) => { openerRefs.current.resolve = el; }} disabled={disabled} onClick={() => openForm('resolve')}>Resolve…</button>
                ) : null}
                <button type="button" ref={(el) => { openerRefs.current.close = el; }} disabled={disabled} onClick={() => openForm('close')}>Close alert…</button>
              </div>
            )}
            {muted && !closed ? (
              <div className="provisioning__field alert-ops__unmute-reason">
                <label htmlFor="alert-op-unmuteReason">Unmute reason (optional)</label>
                <input type="text" maxLength={MUTE_REASON_MAX} value={fields.unmuteReason} {...fieldProps('unmuteReason')}
                  onChange={setField('unmuteReason')} />
              </div>
            ) : null}
          </section>

          {open ? (
            <section
              className={`provisioning__panel${open === 'close' ? ' provisioning__panel--warning' : ''}`}
              aria-labelledby={confirming ? 'alert-op-confirm-heading' : 'alert-op-form-heading'}
              data-alert-op={open}
              data-step={confirming ? 'confirm' : 'form'}
              onKeyDown={(event) => {
                if (event.key === 'Escape' && busy === null) {
                  event.stopPropagation();
                  closePanel(open);
                }
              }}
            >
              {confirming ? (
                <>
                  <h4 id="alert-op-confirm-heading" ref={confirmHeadingRef} tabIndex={-1}>
                    {open === 'close' ? `Close ${alert.alertKey}?` : open === 'resolve' ? `Resolve ${alert.alertKey}?` : `Mute ${alert.alertKey}?`}
                  </h4>
                  <p id="alert-op-confirm-message">{confirmCopy()}</p>
                  <form onSubmit={submitForm} aria-describedby="alert-op-confirm-message">
                    <div className="provisioning__actions">
                      <button type="submit" className="button button--primary" disabled={busy !== null}>
                        {busy ? 'Sending…' : open === 'close' ? 'Confirm close' : open === 'resolve' ? 'Confirm resolve' : 'Confirm mute'}
                      </button>
                      <button type="button" className="button button--secondary" disabled={busy !== null} onClick={() => setConfirming(false)}>Back</button>
                      <button type="button" className="button button--secondary" disabled={busy !== null} onClick={() => closePanel(open)}>Cancel</button>
                    </div>
                  </form>
                </>
              ) : (
                <>
                  <h4 id="alert-op-form-heading" tabIndex={-1}>{TITLES[open]}</h4>
                  <form className="provisioning__form" onSubmit={submitForm} noValidate autoComplete="off">
                    {open === 'assign' ? (
                      <div className="provisioning__field">
                        <label htmlFor="alert-op-assigneeRef">Assignee (required)</label>
                        <input type="text" maxLength={ASSIGNEE_MAX} value={fields.assigneeRef} aria-required
                          ref={(el) => { firstFieldRef.current = el; }} {...fieldProps('assigneeRef', 'alert-op-assignee-hint')}
                          onChange={setField('assigneeRef')} />
                        <span id="alert-op-assignee-hint" className="provisioning__hint">A user or team reference, as used by your organisation.</span>
                        {fieldError('assigneeRef')}
                      </div>
                    ) : null}
                    {open === 'note' ? (
                      <div className="provisioning__field">
                        <label htmlFor="alert-op-note">Note (required)</label>
                        <textarea rows={4} maxLength={NOTE_MAX} value={fields.note} aria-required
                          ref={(el) => { firstFieldRef.current = el; }} {...fieldProps('note', 'alert-op-note-hint')}
                          onChange={setField('note')} />
                        <span id="alert-op-note-hint" className="provisioning__hint">{fields.note.trim().length} of {NOTE_MAX} characters. Notes are kept in the alert history.</span>
                        {fieldError('note')}
                      </div>
                    ) : null}
                    {open === 'mute' ? (
                      <div className="provisioning__field">
                        <label htmlFor="alert-op-until">Mute until (required)</label>
                        <input type="datetime-local" value={fields.until} aria-required
                          ref={(el) => { firstFieldRef.current = el; }} {...fieldProps('until', 'alert-op-until-hint')}
                          onChange={setField('until')} />
                        <span id="alert-op-until-hint" className="provisioning__hint">Your browser’s local time. Muting does not close or resolve the alert.</span>
                        {fieldError('until')}
                      </div>
                    ) : null}
                    {open !== 'note' ? (
                      <div className="provisioning__field">
                        <label htmlFor="alert-op-reason">{open === 'assign' ? 'Reason (optional)' : 'Reason (required)'}</label>
                        <textarea rows={2} maxLength={open === 'mute' ? MUTE_REASON_MAX : REASON_MAX} value={fields.reason}
                          aria-required={open === 'assign' ? undefined : true}
                          ref={(el) => { if (open === 'resolve' || open === 'close') firstFieldRef.current = el; }}
                          {...fieldProps('reason')} onChange={setField('reason')} />
                        {fieldError('reason')}
                      </div>
                    ) : null}
                    <div className="provisioning__actions">
                      <button type="submit" className="button button--primary" disabled={busy !== null}>
                        {busy ? 'Sending…' : CONFIRMED.has(open) ? 'Continue' : open === 'assign' ? 'Assign' : 'Add note'}
                      </button>
                      <button type="button" className="button button--secondary" disabled={busy !== null} onClick={() => closePanel(open)}>Cancel</button>
                    </div>
                  </form>
                </>
              )}
            </section>
          ) : null}

          <section className="alert-ops__history" aria-labelledby="alert-ops-history-heading" aria-busy={events.loading || undefined}>
            <h4 id="alert-ops-history-heading">Lifecycle history</h4>
            {events.loading && events.items.length === 0 ? (
              <p role="status">Loading lifecycle history…</p>
            ) : events.failure ? (
              <div className="provisioning__outcome provisioning__outcome--error">
                <p>Lifecycle history could not be loaded. It is not shown as empty.</p>
                <button type="button" className="button button--secondary" onClick={() => setEventsKey((k) => k + 1)}>Try again</button>
                <TechnicalDetails summary={technicalSummary(events.failure)} />
              </div>
            ) : events.items.length === 0 ? (
              <p>No lifecycle changes have been recorded for this alert yet.</p>
            ) : (
              <ol className="alert-ops__events">
                {events.items.map((event) => {
                  const view = describeLifecycleEvent(event);
                  return (
                    <li key={event.eventId} data-seq={event.seq}>
                      <span className="alert-ops__event-summary">{view.summary}</span>
                      {' '}<span className="alert-ops__event-meta">by {event.actorId} · <time dateTime={event.occurredAt}>{formatTime(event.occurredAt)}</time></span>
                      {view.detail ? <p className="alert-ops__event-detail">{view.detail}</p> : null}
                    </li>
                  );
                })}
              </ol>
            )}
          </section>
        </>
      )}
      <p className="provisioning__hint alert-ops__state">
        Current lifecycle: {lifecycleLabel(alert.lifecycleState)}{muted ? ' · Muted' : ''} (version {alert.version}).
      </p>
    </div>
  );
};
