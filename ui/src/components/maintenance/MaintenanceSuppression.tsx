import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { evidenceLabel } from '../../platform/entity-monitoring';
import { readTenantScopes } from '../../platform/home-overview-client';
import { availabilityFromRead, type FeatureStatus } from '../../platform/feature-availability';
import {
  MAINTENANCE_EFFECTS,
  MAINTENANCE_REASON_MAX,
  RULE_NAME_MAX,
  SCOPE_KINDS,
  SUPPRESSION_TYPES,
  TICKET_REF_MAX,
  createMaintenanceWindow,
  createSuppressionRule,
  listMaintenanceWindows,
  listSuppressionRules,
  maintenanceDraftIssues,
  previewMaintenanceScope,
  setSuppressionRuleEnabled,
  suppressionDraftIssues,
  transitionMaintenanceWindow,
  type MaintenanceEffect,
  type MaintenanceScope,
  type MaintenanceState,
  type MaintenanceWindowRecord,
  type ScopeKind,
  type ScopeView,
  type SuppressionRuleRecord,
  type SuppressionType,
  type WindowTransition,
} from '../../platform/maintenance-suppression-client';
import {
  EFFECT_HINTS,
  SCOPE_KIND_LABELS,
  SUPPRESSION_TYPE_LABELS,
  effectLabel,
  operationFailureCopy,
  suppressionTypeApplied,
  windowStateLabel,
  type OperationKind,
} from '../../platform/alert-operations-vm';
import { fetchEntityPage } from '../../platform/entity-monitoring-client';
import type { EntityRecord } from '../../platform/entity-monitoring';
import { listSites, type SiteRecord } from '../../platform/sites-client';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { PageState } from '../PageState';
import { OutcomeNotice, TechnicalDetails } from '../provisioning/ProvisioningStatus';
import { technicalSummary } from '../../platform/provisioning-vm';

export type MaintenanceAvailability = 'loading' | 'live' | 'unavailable';

interface MaintenanceSuppressionProps {
  readonly session: CoreApiSession;
  readonly activeTab: string | undefined;
  readonly onAvailability?: (availability: MaintenanceAvailability) => void;
}

type ReadState<T> = { loading: boolean; failure: CoreFailure | null; items: readonly T[] | null };
type Outcome = { tone: 'success' | 'error'; title: string; message: string; technical: string | null };

const HISTORY_STATES: readonly MaintenanceState[] = ['ENDED', 'CANCELLED', 'EXPIRED'];
const TAB_STATE: Readonly<Record<string, MaintenanceState>> = { Active: 'ACTIVE', Scheduled: 'SCHEDULED' };

const BROWSER_ZONE = (() => {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  } catch {
    return 'UTC';
  }
})();

const formatTime = (iso: string): string => {
  const parsed = Date.parse(iso);
  return Number.isNaN(parsed) ? iso : new Date(parsed).toLocaleString();
};

/** datetime-local value in the chosen zone (browser zone or UTC) to an ISO-8601 instant. */
const toInstant = (value: string, zone: string): string => {
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value)) return '';
  if (zone === 'UTC') return `${value}:00Z`;
  const ms = new Date(value).getTime();
  return Number.isNaN(ms) ? '' : new Date(ms).toISOString();
};

const scopeText = (scope: ScopeView): string => {
  if (!scope.known) return 'Custom scope (see technical details)';
  return scope.scope.kind === 'TENANT' ? SCOPE_KIND_LABELS.TENANT : `${SCOPE_KIND_LABELS[scope.scope.kind]}: ${scope.scope.id}`;
};

const failureDetail = (failure: CoreFailure, operation: OperationKind): Outcome => {
  const copy = operationFailureCopy(failure, operation);
  return { tone: 'error', title: copy.title, message: copy.message, technical: copy.technical };
};

const unavailableStatus = (capability: string, failure: CoreFailure | null): FeatureStatus | null =>
  (failure && (failure.kind === 'not-found' || failure.kind === 'forbidden') ? availabilityFromRead(capability, failure) : null);

export const MaintenanceSuppression: React.FC<MaintenanceSuppressionProps> = ({ session, activeTab, onAvailability }) => {
  const [tenant, setTenant] = useState<{ loading: boolean; tenantId: string | null }>({ loading: true, tenantId: null });
  const [historyState, setHistoryState] = useState<MaintenanceState>('ENDED');
  const [windows, setWindows] = useState<ReadState<MaintenanceWindowRecord>>({ loading: true, failure: null, items: null });
  const [rules, setRules] = useState<ReadState<SuppressionRuleRecord>>({ loading: true, failure: null, items: null });
  const [windowsKey, setWindowsKey] = useState(0);
  const [rulesKey, setRulesKey] = useState(0);
  const recurring = activeTab === 'Recurring';
  const stateFilter: MaintenanceState = activeTab === 'History' ? historyState : TAB_STATE[activeTab ?? 'Active'] ?? 'ACTIVE';

  useEffect(() => {
    let cancelled = false;
    readTenantScopes(session).then((scopes) => {
      if (!cancelled) setTenant({ loading: false, tenantId: scopes[0] ?? null });
    });
    return () => {
      cancelled = true;
    };
  }, [session]);

  const tenantId = tenant.tenantId;

  useEffect(() => {
    if (!tenantId || recurring) return undefined;
    const controller = new AbortController();
    setWindows((current) => ({ ...current, loading: true, failure: null }));
    listMaintenanceWindows(session, tenantId, stateFilter, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      setWindows(result.state === 'ok'
        ? { loading: false, failure: null, items: result.value }
        : { loading: false, failure: result.failure, items: null });
    });
    return () => controller.abort();
  }, [session, tenantId, stateFilter, recurring, windowsKey]);

  useEffect(() => {
    if (!tenantId) return undefined;
    const controller = new AbortController();
    setRules((current) => ({ ...current, loading: true, failure: null }));
    listSuppressionRules(session, tenantId, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      setRules(result.state === 'ok'
        ? { loading: false, failure: null, items: result.value }
        : { loading: false, failure: result.failure, items: null });
    });
    return () => controller.abort();
  }, [session, tenantId, rulesKey]);

  const windowsLive = !recurring && windows.items !== null;
  const rulesLive = rules.items !== null;
  const availability: MaintenanceAvailability = tenant.loading
    ? 'loading'
    : !tenantId
      ? 'unavailable'
      : windowsLive || rulesLive
        ? 'live'
        : (rules.loading || (!recurring && windows.loading)) ? 'loading' : 'unavailable';
  useEffect(() => {
    onAvailability?.(availability);
  }, [availability, onAvailability]);

  if (tenant.loading) {
    return <PageState kind="loading" title="Loading maintenance and suppression" message="Confirming which tenant your session is authorized for." />;
  }
  if (!tenantId) {
    return (
      <PageState kind="permission-restricted" title="No tenant available"
        message="No tenant could be confirmed for your session. Sign in again or ask an administrator for access." />
    );
  }

  return (
    <div className="maintenance-ops" data-evidence={session.evidenceClass}>
      <p className="provisioning__evidence">{evidenceLabel(session.evidenceClass)}</p>
      {recurring ? (
        <FeatureAvailabilityNotice headingLevel={2} status={{
          availability: 'blocked',
          title: 'Recurring maintenance windows are not available yet',
          detail: 'This Core only accepts one-time windows with a fixed start and end. Recurring schedules cannot be created or shown here.',
          code: null,
        }} />
      ) : (
        <MaintenanceWindowsSection
          session={session}
          tenantId={tenantId}
          stateFilter={stateFilter}
          history={activeTab === 'History'}
          onHistoryState={setHistoryState}
          read={windows}
          onReload={() => setWindowsKey((k) => k + 1)}
        />
      )}
      <SuppressionRulesSection session={session} tenantId={tenantId} read={rules} onReload={() => setRulesKey((k) => k + 1)} />
    </div>
  );
};

interface WindowsSectionProps {
  readonly session: CoreApiSession;
  readonly tenantId: string;
  readonly stateFilter: MaintenanceState;
  readonly history: boolean;
  readonly onHistoryState: (state: MaintenanceState) => void;
  readonly read: ReadState<MaintenanceWindowRecord>;
  readonly onReload: () => void;
}

type Draft = {
  scopeKind: ScopeKind;
  scopeId: string;
  zone: string;
  startsLocal: string;
  endsLocal: string;
  effect: MaintenanceEffect;
  reason: string;
  ticketRef: string;
};

const pad = (n: number) => String(n).padStart(2, '0');
const localValue = (ms: number, zone: string): string => {
  const d = new Date(ms);
  return zone === 'UTC'
    ? `${d.getUTCFullYear()}-${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())}T${pad(d.getUTCHours())}:${pad(d.getUTCMinutes())}`
    : `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const newDraft = (): Draft => {
  const start = Math.ceil(Date.now() / 900_000) * 900_000 + 900_000;
  return {
    scopeKind: 'TENANT', scopeId: '', zone: BROWSER_ZONE,
    startsLocal: localValue(start, BROWSER_ZONE), endsLocal: localValue(start + 3_600_000, BROWSER_ZONE),
    effect: 'SUPPRESS_NOTIFICATIONS', reason: '', ticketRef: '',
  };
};

const draftScope = (draft: Draft): MaintenanceScope =>
  (draft.scopeKind === 'TENANT' ? { kind: 'TENANT' } : { kind: draft.scopeKind, id: draft.scopeId });

const MaintenanceWindowsSection: React.FC<WindowsSectionProps> = ({
  session, tenantId, stateFilter, history, onHistoryState, read, onReload,
}) => {
  const [formOpen, setFormOpen] = useState(false);
  const [draft, setDraft] = useState<Draft>(newDraft);
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const [sites, setSites] = useState<{ loading: boolean; failure: CoreFailure | null; items: readonly SiteRecord[] | null }>(
    { loading: false, failure: null, items: null },
  );
  const [entities, setEntities] = useState<{ loading: boolean; failed: boolean; items: readonly EntityRecord[] | null }>(
    { loading: false, failed: false, items: null },
  );
  const [preview, setPreview] = useState<{ busy: boolean; count: number | null; failure: Outcome | null; forScope: string }>({ busy: false, count: null, failure: null, forScope: '' });
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [confirm, setConfirm] = useState<{ window: MaintenanceWindowRecord; transition: WindowTransition } | null>(null);
  const outcomeRef = useRef<HTMLDivElement | null>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement | null>(null);
  const newButtonRef = useRef<HTMLButtonElement | null>(null);
  const firstFieldRef = useRef<HTMLSelectElement | null>(null);
  const rowButtonRefs = useRef<Record<string, HTMLButtonElement | null>>({});
  /** Set before setErrors so layout effect focuses the first invalid field before paint. */
  const pendingInvalidFocusRef = useRef<string | null>(null);

  useEffect(() => {
    if (outcome) outcomeRef.current?.focus();
  }, [outcome]);
  useEffect(() => {
    if (confirm) confirmHeadingRef.current?.focus();
  }, [confirm]);
  useEffect(() => {
    if (formOpen) firstFieldRef.current?.focus();
  }, [formOpen]);
  useEffect(() => {
    if (!formOpen) {
      setSites({ loading: false, failure: null, items: null });
      setEntities({ loading: false, failed: false, items: null });
      return undefined;
    }
    const controller = new AbortController();
    setSites({ loading: true, failure: null, items: null });
    setEntities({ loading: true, failed: false, items: null });
    void listSites(session, tenantId, { page: 1, limit: 50 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setSites(next.kind === 'ok'
        ? { loading: false, failure: null, items: next.page.items }
        : { loading: false, failure: next, items: null });
    });
    void fetchEntityPage(session, tenantId, 1, 50, controller.signal)
      .then((next) => {
        if (controller.signal.aborted) return;
        setEntities({ loading: false, failed: false, items: next.page.items });
      })
      .catch(() => {
        if (controller.signal.aborted) return;
        setEntities({ loading: false, failed: true, items: null });
      });
    return () => controller.abort();
  }, [session, tenantId, formOpen]);
  useLayoutEffect(() => {
    const field = pendingInvalidFocusRef.current;
    if (!field) return;
    pendingInvalidFocusRef.current = null;
    document.getElementById(`mw-${field}`)?.focus();
  }, [errors]);

  const scopeKey = `${draft.scopeKind}:${draft.scopeId.trim()}`;
  const set = <K extends keyof Draft>(key: K) => (event: React.ChangeEvent<HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement>) =>
    setDraft((d) => ({ ...d, [key]: event.target.value as Draft[K] }));

  const closeForm = () => {
    setFormOpen(false);
    setErrors({});
    requestAnimationFrame(() => newButtonRef.current?.focus());
  };

  const runPreview = async () => {
    setPreview({ busy: true, count: null, failure: null, forScope: scopeKey });
    const result = await previewMaintenanceScope(session, tenantId, draftScope(draft));
    setPreview(result.state === 'ok'
      ? { busy: false, count: result.value, failure: null, forScope: scopeKey }
      : { busy: false, count: null, failure: failureDetail(result.failure, 'maintenance-preview'), forScope: scopeKey });
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    const request = {
      scope: draftScope(draft),
      timezone: draft.zone,
      startsAt: toInstant(draft.startsLocal, draft.zone),
      endsAt: toInstant(draft.endsLocal, draft.zone),
      effect: draft.effect,
      reason: draft.reason,
      ticketRef: draft.ticketRef,
    };
    const issues = maintenanceDraftIssues(request);
    if (Object.keys(issues).length > 0) {
      const first = ['scopeId', 'timezone', 'startsAt', 'endsAt', 'effect', 'reason', 'ticketRef'].find((f) => issues[f]);
      pendingInvalidFocusRef.current = first ?? null;
      setErrors(issues);
      return;
    }
    setErrors(issues);
    setBusy(true);
    setOutcome(null);
    const result = await createMaintenanceWindow(session, tenantId, request);
    setBusy(false);
    if (result.state === 'ok') {
      const w = result.value;
      setFormOpen(false);
      setDraft(newDraft());
      setPreview({ busy: false, count: null, failure: null, forScope: '' });
      setOutcome({
        tone: 'success',
        title: `Maintenance window created — ${windowStateLabel(w.state)}`,
        message: `${scopeText(w.scope)}, ${formatTime(w.startsAt)} to ${formatTime(w.endsAt)}, ${effectLabel(w.effect)}. The Core reports it as ${windowStateLabel(w.state).toLowerCase()}.`,
        technical: null,
      });
      onReload();
      return;
    }
    setOutcome(failureDetail(result.failure, 'maintenance-create'));
  };

  const confirmTransition = async () => {
    if (!confirm) return;
    const { window: target, transition } = confirm;
    setBusy(true);
    setOutcome(null);
    const result = await transitionMaintenanceWindow(session, tenantId, target.windowId, transition, target.version);
    setBusy(false);
    setConfirm(null);
    const operation: OperationKind = transition === 'cancel' ? 'maintenance-cancel' : 'maintenance-end-early';
    if (result.state === 'ok') {
      setOutcome({
        tone: 'success',
        title: transition === 'cancel' ? 'Maintenance window cancelled' : 'Maintenance window ended early',
        message: `The Core now reports this window as ${windowStateLabel(result.value.state).toLowerCase()} (version ${result.value.version}).`,
        technical: null,
      });
      onReload();
      return;
    }
    const copy = operationFailureCopy(result.failure, operation);
    setOutcome({ tone: 'error', title: copy.title, message: copy.message, technical: copy.technical });
    if (copy.reload) onReload();
  };

  const cancelConfirm = () => {
    const key = confirm ? `${confirm.window.windowId}:${confirm.transition}` : null;
    setConfirm(null);
    if (key) requestAnimationFrame(() => rowButtonRefs.current[key]?.focus());
  };

  const fieldA11y = (name: string, hintId?: string) => ({
    id: `mw-${name}`,
    'aria-invalid': errors[name] ? true : undefined,
    'aria-describedby': [hintId, errors[name] ? `mw-${name}-error` : null].filter(Boolean).join(' ') || undefined,
  });
  const fieldError = (name: string) => (errors[name] ? <span id={`mw-${name}-error`} className="provisioning__field-error">{errors[name]}</span> : null);

  const unavailable = unavailableStatus('Maintenance windows', read.failure);

  return (
    <section className="provisioning__column maintenance-ops__windows" aria-labelledby="mw-heading" data-read-state={unavailable ? 'unavailable' : read.loading ? 'loading' : read.failure ? 'error' : 'ready'}>
      <h2 id="mw-heading">Maintenance windows</h2>
      {unavailable ? <FeatureAvailabilityNotice status={unavailable} headingLevel={3} /> : (
        <>
          <div className="provisioning__toolbar">
            {history ? (
              <div className="provisioning__field">
                <label htmlFor="mw-history-state">Past windows</label>
                <select id="mw-history-state" value={stateFilter} onChange={(event) => onHistoryState(event.target.value as MaintenanceState)}>
                  {HISTORY_STATES.map((s) => <option key={s} value={s}>{windowStateLabel(s)}</option>)}
                </select>
              </div>
            ) : null}
            <button type="button" ref={newButtonRef} className="button button--primary" disabled={formOpen || busy}
              onClick={() => { setOutcome(null); setDraft(newDraft()); setFormOpen(true); }}>
              New maintenance window
            </button>
            <button type="button" className="button button--secondary" disabled={read.loading} onClick={onReload}>Refresh</button>
          </div>

          {outcome ? <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message} technical={outcome.technical} testId="mw-outcome" /> : null}

          {confirm ? (
            <section className="provisioning__panel provisioning__panel--warning" aria-labelledby="mw-confirm-heading" aria-describedby="mw-confirm-message"
              onKeyDown={(event) => { if (event.key === 'Escape' && !busy) cancelConfirm(); }}>
              <h3 id="mw-confirm-heading" ref={confirmHeadingRef} tabIndex={-1}>
                {confirm.transition === 'cancel' ? 'Cancel this maintenance window?' : 'End this maintenance window now?'}
              </h3>
              <p id="mw-confirm-message">
                {scopeText(confirm.window.scope)}, {formatTime(confirm.window.startsAt)} to {formatTime(confirm.window.endsAt)}.
                {' '}Alerts for in-scope entities will no longer be treated as maintenance once the Core applies this. This cannot be undone here.
              </p>
              <div className="provisioning__actions">
                <button type="button" className="button button--primary" disabled={busy} onClick={confirmTransition}>
                  {busy ? 'Sending…' : confirm.transition === 'cancel' ? 'Confirm cancel' : 'Confirm end early'}
                </button>
                <button type="button" className="button button--secondary" disabled={busy} onClick={cancelConfirm}>Keep window</button>
              </div>
            </section>
          ) : null}

          {formOpen ? (
            <section className="provisioning__panel" aria-labelledby="mw-form-heading"
              onKeyDown={(event) => { if (event.key === 'Escape' && !busy && !(event.target instanceof HTMLSelectElement)) closeForm(); }}>
              <h3 id="mw-form-heading">New maintenance window</h3>
              <form className="provisioning__form" onSubmit={submit} noValidate autoComplete="off">
                <div className="provisioning__field">
                  <label htmlFor="mw-scopeKind">Applies to</label>
                  <select
                    ref={firstFieldRef}
                    {...fieldA11y('scopeKind')}
                    value={draft.scopeKind}
                    onChange={(event) => setDraft((d) => ({ ...d, scopeKind: event.target.value as ScopeKind, scopeId: '' }))}
                  >
                    {SCOPE_KINDS.map((k) => <option key={k} value={k}>{SCOPE_KIND_LABELS[k]}</option>)}
                  </select>
                </div>
                {draft.scopeKind !== 'TENANT' ? (
                  <div className="provisioning__field">
                    <label htmlFor="mw-scopeId">{`${SCOPE_KIND_LABELS[draft.scopeKind].replace('One ', '')} identifier (required)`}</label>
                    <input type="text" aria-required {...fieldA11y('scopeId', 'mw-scopeId-hint')} value={draft.scopeId} onChange={set('scopeId')} />
                    <span id="mw-scopeId-hint" className="provisioning__hint">
                      {draft.scopeKind === 'SITE'
                        ? (sites.loading
                          ? 'Loading authorized sites…'
                          : sites.failure
                            ? 'Site inventory could not be loaded. Paste the site UUID from Inventory.'
                            : sites.items && sites.items.length > 0
                              ? 'Choose a site below, or paste its UUID from Inventory.'
                              : 'No sites were returned; paste the site UUID from Inventory.')
                        : draft.scopeKind === 'ENTITY'
                          ? (entities.loading
                            ? 'Loading authorized entities…'
                            : entities.failed
                              ? 'Entity inventory could not be loaded. Paste the entity UUID from Inventory.'
                              : entities.items && entities.items.length > 0
                                ? 'Choose an entity below, or paste its UUID from Inventory.'
                                : 'No entities were returned; paste the entity UUID from Inventory.')
                          : 'The UUID shown for it in Inventory.'}
                    </span>
                    {draft.scopeKind === 'SITE' && sites.failure ? (
                      <p className="provisioning__hint" role="status" data-testid="mw-site-inventory-unavailable">
                        Site inventory could not be loaded for this browser session.
                      </p>
                    ) : null}
                    {draft.scopeKind === 'ENTITY' && entities.failed ? (
                      <p className="provisioning__hint" role="status" data-testid="mw-entity-inventory-unavailable">
                        Entity inventory could not be loaded for this browser session.
                      </p>
                    ) : null}
                    {draft.scopeKind === 'SITE' && sites.items && sites.items.length > 0 ? (
                      <ul className="provisioning__row-actions" data-testid="mw-site-results">
                        {sites.items.slice(0, 12).map((site) => (
                          <li key={site.siteId}>
                            <button
                              type="button"
                              className="provisioning__row-link"
                              aria-pressed={draft.scopeId === site.siteId}
                              data-testid={`mw-site-pick-${site.siteId}`}
                              onClick={() => setDraft((d) => ({ ...d, scopeId: d.scopeId === site.siteId ? '' : site.siteId }))}
                            >
                              {draft.scopeId === site.siteId ? `Selected · ${site.name}` : site.name}
                            </button>
                          </li>
                        ))}
                      </ul>
                    ) : null}
                    {draft.scopeKind === 'ENTITY' && entities.items && entities.items.length > 0 ? (
                      <ul className="provisioning__row-actions" data-testid="mw-entity-results">
                        {entities.items.slice(0, 12).map((entity) => (
                          <li key={entity.entityId}>
                            <button
                              type="button"
                              className="provisioning__row-link"
                              aria-pressed={draft.scopeId === entity.entityId}
                              data-testid={`mw-entity-pick-${entity.entityId}`}
                              onClick={() => setDraft((d) => ({ ...d, scopeId: d.scopeId === entity.entityId ? '' : entity.entityId }))}
                            >
                              {draft.scopeId === entity.entityId ? `Selected · ${entity.displayName}` : entity.displayName}
                            </button>
                          </li>
                        ))}
                      </ul>
                    ) : null}
                    {fieldError('scopeId')}
                  </div>
                ) : null}
                <div className="provisioning__inline-fields">
                  <button type="button" className="button button--secondary" disabled={preview.busy} onClick={runPreview}>
                    {preview.busy ? 'Checking…' : 'Preview affected entities'}
                  </button>
                  <span role="status" data-testid="mw-preview">
                    {preview.forScope === scopeKey && preview.count !== null
                      ? `${preview.count} entit${preview.count === 1 ? 'y' : 'ies'} currently in scope.`
                      : preview.forScope === scopeKey && preview.failure
                        ? `Preview not available: ${preview.failure.message}`
                        : ''}
                  </span>
                </div>
                <div className="provisioning__field">
                  <label htmlFor="mw-timezone">Time zone</label>
                  <select {...fieldA11y('timezone', 'mw-timezone-hint')} value={draft.zone} onChange={set('zone')}>
                    {[...new Set([BROWSER_ZONE, 'UTC'])].map((z) => <option key={z} value={z}>{z === BROWSER_ZONE && z !== 'UTC' ? `${z} (your browser)` : z}</option>)}
                  </select>
                  <span id="mw-timezone-hint" className="provisioning__hint">Start and end are entered in this time zone and stored with the window.</span>
                  {fieldError('timezone')}
                </div>
                <div className="provisioning__inline-fields">
                  <div className="provisioning__field">
                    <label htmlFor="mw-startsAt">Starts (required)</label>
                    <input type="datetime-local" aria-required {...fieldA11y('startsAt')} value={draft.startsLocal} onChange={set('startsLocal')} />
                    {fieldError('startsAt')}
                  </div>
                  <div className="provisioning__field">
                    <label htmlFor="mw-endsAt">Ends (required)</label>
                    <input type="datetime-local" aria-required {...fieldA11y('endsAt')} value={draft.endsLocal} onChange={set('endsLocal')} />
                    {fieldError('endsAt')}
                  </div>
                </div>
                <div className="provisioning__field">
                  <label htmlFor="mw-effect">Effect</label>
                  <select {...fieldA11y('effect', 'mw-effect-hint')} value={draft.effect} onChange={set('effect')}>
                    {MAINTENANCE_EFFECTS.map((e) => <option key={e} value={e}>{effectLabel(e)}</option>)}
                  </select>
                  <span id="mw-effect-hint" className="provisioning__hint">{EFFECT_HINTS[draft.effect]}</span>
                  {fieldError('effect')}
                </div>
                <div className="provisioning__field">
                  <label htmlFor="mw-reason">Reason (required)</label>
                  <textarea rows={2} maxLength={MAINTENANCE_REASON_MAX} aria-required {...fieldA11y('reason')} value={draft.reason} onChange={set('reason')} />
                  {fieldError('reason')}
                </div>
                <div className="provisioning__field">
                  <label htmlFor="mw-ticketRef">Change ticket (optional)</label>
                  <input type="text" maxLength={TICKET_REF_MAX} {...fieldA11y('ticketRef')} value={draft.ticketRef} onChange={set('ticketRef')} />
                  {fieldError('ticketRef')}
                </div>
                <div className="provisioning__actions">
                  <button type="submit" className="button button--primary" disabled={busy}>{busy ? 'Creating…' : 'Create window'}</button>
                  <button type="button" className="button button--secondary" disabled={busy} onClick={closeForm}>Cancel</button>
                </div>
              </form>
            </section>
          ) : null}

          {read.loading && read.items === null ? (
            <PageState kind="loading" title="Loading maintenance windows" message="Reading maintenance windows for your tenant." />
          ) : read.failure ? (
            <div className="provisioning__read-failure">
              <PageState kind="error" title="Maintenance windows could not be loaded"
                message="The Core did not answer as expected. Nothing is shown in their place." actionLabel="Try again" onAction={onReload} />
              <TechnicalDetails summary={technicalSummary(read.failure)} />
            </div>
          ) : read.items && read.items.length === 0 ? (
            <PageState kind="empty" title={`No ${windowStateLabel(stateFilter).toLowerCase()} maintenance windows`}
              message="The Core reports no windows in this state for your tenant." />
          ) : read.items ? (
            <div className="provisioning__table-scroll" role="region" aria-label={`${windowStateLabel(stateFilter)} maintenance windows`} tabIndex={0}>
              <table className="provisioning__table">
                <caption className="sr-only">{`${windowStateLabel(stateFilter)} maintenance windows. Times are shown in your browser’s time zone.`}</caption>
                <thead>
                  <tr>
                    <th scope="col">Applies to</th>
                    <th scope="col">Effect</th>
                    <th scope="col">Starts</th>
                    <th scope="col">Ends</th>
                    <th scope="col">State</th>
                    <th scope="col">Reason</th>
                    <th scope="col">Ticket</th>
                    <th scope="col">Actions</th>
                  </tr>
                </thead>
                <tbody>
                  {read.items.map((w) => (
                    <tr key={w.windowId} data-window-id={w.windowId} data-state={w.state}>
                      <td>
                        {scopeText(w.scope)}
                        {!w.scope.known ? <TechnicalDetails summary={JSON.stringify(w.scope.raw)} /> : null}
                      </td>
                      <td>{effectLabel(w.effect)}</td>
                      <td><time dateTime={w.startsAt}>{formatTime(w.startsAt)}</time></td>
                      <td><time dateTime={w.endsAt}>{formatTime(w.endsAt)}</time> <span className="provisioning__hint">({w.timezone})</span></td>
                      <td>
                        {windowStateLabel(w.state)}
                        {w.state === 'SCHEDULED' && Date.parse(w.startsAt) <= Date.now() && Date.now() < Date.parse(w.endsAt)
                          ? <span className="provisioning__hint"> · start time has passed; the Core still reports it as scheduled</span>
                          : null}
                      </td>
                      <td>{w.reason}</td>
                      <td>{w.ticketRef ?? '—'}</td>
                      <td>
                        <div className="provisioning__row-actions">
                          {w.state === 'SCHEDULED' || w.state === 'ACTIVE' ? (
                            <button type="button" className="button button--secondary" disabled={busy || confirm !== null}
                              ref={(el) => { rowButtonRefs.current[`${w.windowId}:cancel`] = el; }}
                              onClick={() => { setOutcome(null); setConfirm({ window: w, transition: 'cancel' }); }}>
                              Cancel…
                            </button>
                          ) : null}
                          {w.state === 'ACTIVE' ? (
                            <button type="button" className="button button--secondary" disabled={busy || confirm !== null}
                              ref={(el) => { rowButtonRefs.current[`${w.windowId}:end-early`] = el; }}
                              onClick={() => { setOutcome(null); setConfirm({ window: w, transition: 'end-early' }); }}>
                              End early…
                            </button>
                          ) : null}
                          {w.state !== 'SCHEDULED' && w.state !== 'ACTIVE' ? '—' : null}
                        </div>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : null}
        </>
      )}
    </section>
  );
};

interface RulesSectionProps {
  readonly session: CoreApiSession;
  readonly tenantId: string;
  readonly read: ReadState<SuppressionRuleRecord>;
  readonly onReload: () => void;
}

const SuppressionRulesSection: React.FC<RulesSectionProps> = ({ session, tenantId, read, onReload }) => {
  const [formOpen, setFormOpen] = useState(false);
  const [draft, setDraft] = useState<{ name: string; type: SuppressionType; enabled: boolean }>({ name: '', type: 'DEPENDENCY', enabled: true });
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState<string | null>(null);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const outcomeRef = useRef<HTMLDivElement | null>(null);
  const newButtonRef = useRef<HTMLButtonElement | null>(null);
  const nameRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    if (outcome) outcomeRef.current?.focus();
  }, [outcome]);
  useEffect(() => {
    if (formOpen) nameRef.current?.focus();
  }, [formOpen]);

  const closeForm = () => {
    setFormOpen(false);
    setErrors({});
    requestAnimationFrame(() => newButtonRef.current?.focus());
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    const issues = suppressionDraftIssues(draft);
    setErrors(issues);
    if (Object.keys(issues).length > 0) {
      requestAnimationFrame(() => document.getElementById(`sr-${Object.keys(issues)[0]}`)?.focus());
      return;
    }
    setBusy('create');
    setOutcome(null);
    const result = await createSuppressionRule(session, tenantId, draft);
    setBusy(null);
    if (result.state === 'ok') {
      setFormOpen(false);
      setDraft({ name: '', type: 'DEPENDENCY', enabled: true });
      setOutcome({
        tone: 'success',
        title: `Suppression rule “${result.value.name}” created`,
        message: `The Core reports it as ${result.value.enabled ? 'enabled' : 'disabled'} (version ${result.value.version}).`,
        technical: null,
      });
      onReload();
      return;
    }
    setOutcome(failureDetail(result.failure, 'suppression-create'));
  };

  const toggle = async (rule: SuppressionRuleRecord) => {
    const enable = !rule.enabled;
    setBusy(rule.ruleId);
    setOutcome(null);
    const result = await setSuppressionRuleEnabled(session, tenantId, rule.ruleId, enable, rule.version);
    setBusy(null);
    if (result.state === 'ok') {
      setOutcome({
        tone: 'success',
        title: `“${result.value.name}” ${result.value.enabled ? 'enabled' : 'disabled'}`,
        message: `The Core now reports this rule as ${result.value.enabled ? 'enabled' : 'disabled'} (version ${result.value.version}).`,
        technical: null,
      });
      onReload();
      return;
    }
    const copy = operationFailureCopy(result.failure, enable ? 'suppression-enable' : 'suppression-disable');
    setOutcome({ tone: 'error', title: copy.title, message: copy.message, technical: copy.technical });
    if (copy.reload) onReload();
  };

  const unavailable = unavailableStatus('Suppression rules', read.failure);
  const a11y = (name: string, hintId?: string) => ({
    id: `sr-${name}`,
    'aria-invalid': errors[name] ? true : undefined,
    'aria-describedby': [hintId, errors[name] ? `sr-${name}-error` : null].filter(Boolean).join(' ') || undefined,
  });

  return (
    <section className="provisioning__column maintenance-ops__rules" aria-labelledby="sr-heading" data-read-state={unavailable ? 'unavailable' : read.loading ? 'loading' : read.failure ? 'error' : 'ready'}>
      <h2 id="sr-heading">Suppression rules</h2>
      {unavailable ? <FeatureAvailabilityNotice status={unavailable} headingLevel={3} /> : (
        <>
          <p className="provisioning__hint">
            Enabled dependency rules suppress alerts on entities whose upstream dependency is already alerting. Deduplication and flap rules
            are stored but not yet applied by this Core.
          </p>
          <div className="provisioning__toolbar">
            <button type="button" ref={newButtonRef} className="button button--primary" disabled={formOpen || busy !== null}
              onClick={() => { setOutcome(null); setFormOpen(true); }}>
              New suppression rule
            </button>
            <button type="button" className="button button--secondary" disabled={read.loading} onClick={onReload}>Refresh</button>
          </div>

          {outcome ? <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message} technical={outcome.technical} testId="sr-outcome" /> : null}

          {formOpen ? (
            <section className="provisioning__panel" aria-labelledby="sr-form-heading"
              onKeyDown={(event) => { if (event.key === 'Escape' && busy === null && !(event.target instanceof HTMLSelectElement)) closeForm(); }}>
              <h3 id="sr-form-heading">New suppression rule</h3>
              <form className="provisioning__form" onSubmit={submit} noValidate autoComplete="off">
                <div className="provisioning__field">
                  <label htmlFor="sr-name">Name (required)</label>
                  <input ref={nameRef} type="text" maxLength={RULE_NAME_MAX} aria-required {...a11y('name')} value={draft.name}
                    onChange={(event) => setDraft((d) => ({ ...d, name: event.target.value }))} />
                  {errors.name ? <span id="sr-name-error" className="provisioning__field-error">{errors.name}</span> : null}
                </div>
                <div className="provisioning__field">
                  <label htmlFor="sr-type">Type</label>
                  <select {...a11y('type', 'sr-type-hint')} value={draft.type}
                    onChange={(event) => setDraft((d) => ({ ...d, type: event.target.value as SuppressionType }))}>
                    {SUPPRESSION_TYPES.map((t) => <option key={t} value={t}>{SUPPRESSION_TYPE_LABELS[t]}</option>)}
                  </select>
                  <span id="sr-type-hint" className="provisioning__hint">
                    {suppressionTypeApplied(draft.type)
                      ? 'Applies tenant-wide while enabled.'
                      : 'Stored for later use; this Core does not apply this type yet.'}
                    {' '}Scope and match details cannot be set yet because the Core does not define them.
                  </span>
                  {errors.type ? <span id="sr-type-error" className="provisioning__field-error">{errors.type}</span> : null}
                </div>
                <div className="provisioning__field provisioning__choice">
                  <input id="sr-enabled" type="checkbox" checked={draft.enabled}
                    onChange={(event) => setDraft((d) => ({ ...d, enabled: event.target.checked }))} />
                  <label htmlFor="sr-enabled">Enable immediately</label>
                </div>
                <div className="provisioning__actions">
                  <button type="submit" className="button button--primary" disabled={busy !== null}>{busy === 'create' ? 'Creating…' : 'Create rule'}</button>
                  <button type="button" className="button button--secondary" disabled={busy !== null} onClick={closeForm}>Cancel</button>
                </div>
              </form>
            </section>
          ) : null}

          {read.loading && read.items === null ? (
            <PageState kind="loading" title="Loading suppression rules" message="Reading suppression rules for your tenant." />
          ) : read.failure ? (
            <div className="provisioning__read-failure">
              <PageState kind="error" title="Suppression rules could not be loaded"
                message="The Core did not answer as expected. Nothing is shown in their place." actionLabel="Try again" onAction={onReload} />
              <TechnicalDetails summary={technicalSummary(read.failure)} />
            </div>
          ) : read.items && read.items.length === 0 ? (
            <PageState kind="empty" title="No suppression rules" message="The Core reports no suppression rules for your tenant." />
          ) : read.items ? (
            <div className="provisioning__table-scroll" role="region" aria-label="Suppression rules" tabIndex={0}>
              <table className="provisioning__table">
                <caption className="sr-only">Suppression rules for your tenant</caption>
                <thead>
                  <tr>
                    <th scope="col">Name</th>
                    <th scope="col">Type</th>
                    <th scope="col">Status</th>
                    <th scope="col">Last changed</th>
                    <th scope="col">Action</th>
                  </tr>
                </thead>
                <tbody>
                  {read.items.map((rule) => (
                    <tr key={rule.ruleId} data-rule-id={rule.ruleId} data-enabled={String(rule.enabled)}>
                      <td>{rule.name}</td>
                      <td>
                        {SUPPRESSION_TYPE_LABELS[rule.type]}
                        {!suppressionTypeApplied(rule.type) ? <span className="provisioning__hint"> · not applied by this Core yet</span> : null}
                      </td>
                      <td>{rule.enabled ? 'Enabled' : 'Disabled'}</td>
                      <td><time dateTime={rule.updatedAt}>{formatTime(rule.updatedAt)}</time></td>
                      <td>
                        <button type="button" className="button button--secondary" disabled={busy !== null} onClick={() => toggle(rule)}
                          aria-label={`${rule.enabled ? 'Disable' : 'Enable'} ${rule.name}`}>
                          {busy === rule.ruleId ? 'Sending…' : rule.enabled ? 'Disable' : 'Enable'}
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : null}
        </>
      )}
    </section>
  );
};
