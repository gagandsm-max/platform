import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure, Page } from '../../platform/core-api-http';
import { codeLabel } from '../../platform/customer-labels';
import {
  DISCOVERY_CANCEL_REASON_MAX,
  DISCOVERY_INPUT_BOUNDS,
  cancelDiscovery,
  discoveryCancelable,
  getDiscoveryRequest,
  listDiscoveryCandidates,
  listDiscoveryEvidence,
  listDiscoveryRequests,
  submitDiscovery,
  type DiscoveryCandidateRecord,
  type DiscoveryEvidenceRecord,
  type DiscoveryRequestRecord,
} from '../../platform/discovery-client';
import { listCredentialProfiles, type CredentialProfileRecord } from '../../platform/credential-profile-client';
import { listSites, type SiteRecord } from '../../platform/sites-client';
import {
  EMPTY_DISCOVERY_DRAFT,
  discoveryCancelFailure,
  discoveryCancelMessage,
  discoveryFailure,
  discoveryFormIssues,
  discoveryInputFromDraft,
  discoveryStatusView,
  discoverySubmitMessage,
  readDataState,
  snmpAvailability,
  technicalSummary,
  type DiscoveryFormDraft,
  type DiscoveryFormField,
} from '../../platform/provisioning-vm';
import { OutcomeNotice, ReadStatus, TechnicalDetails } from './ProvisioningStatus';

const PAGE_SIZE = 25;
const DETAIL_LIMIT = 50;

type Read<T> = { loading: boolean; failure: CoreFailure | null; page: Page<T> | null };
const LOADING = { loading: true, failure: null, page: null } as const;

const when = (iso: string | null): string => (iso ? new Date(iso).toLocaleString() : 'Not reported');

interface DiscoveryPanelProps {
  session: CoreApiSession;
  tenantId: string;
}

export const DiscoveryPanel: React.FC<DiscoveryPanelProps> = ({ session, tenantId }) => {
  const [page, setPage] = useState(1);
  const [pagedByUser, setPagedByUser] = useState(false);
  const [listKey, setListKey] = useState(0);
  const [list, setList] = useState<Read<DiscoveryRequestRecord>>(LOADING);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [detailKey, setDetailKey] = useState(0);
  const [detail, setDetail] = useState<{ loading: boolean; failure: CoreFailure | null; request: DiscoveryRequestRecord | null }>(
    { loading: false, failure: null, request: null },
  );
  const [candidates, setCandidates] = useState<Read<DiscoveryCandidateRecord>>(LOADING);
  const [evidence, setEvidence] = useState<Read<DiscoveryEvidenceRecord>>(LOADING);

  const [formOpen, setFormOpen] = useState(false);
  const [draft, setDraft] = useState<DiscoveryFormDraft>(EMPTY_DISCOVERY_DRAFT);
  const [issues, setIssues] = useState<Partial<Record<DiscoveryFormField, string>>>({});
  const [profiles, setProfiles] = useState<{ loading: boolean; profiles: readonly CredentialProfileRecord[] | null }>(
    { loading: false, profiles: null },
  );
  const [sites, setSites] = useState<{ loading: boolean; failure: CoreFailure | null; items: readonly SiteRecord[] | null }>(
    { loading: false, failure: null, items: null },
  );
  const [submitting, setSubmitting] = useState(false);
  const [cancelReason, setCancelReason] = useState('');
  const [cancelIssue, setCancelIssue] = useState<string | null>(null);
  const [cancelling, setCancelling] = useState(false);
  const [outcome, setOutcome] = useState<{ tone: 'success' | 'error'; title?: string; message: string; technical: string | null } | null>(null);
  const idempotency = useRef<{ fingerprint: string; key: string } | null>(null);
  const openButtonRef = useRef<HTMLButtonElement>(null);
  const formHeadingRef = useRef<HTMLHeadingElement>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    setList((current) => ({ ...current, loading: true, failure: null }));
    listDiscoveryRequests(session, tenantId, { page, limit: PAGE_SIZE }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setList(next.kind === 'ok' ? { loading: false, failure: null, page: next.page } : { loading: false, failure: next, page: null });
    });
    return () => controller.abort();
  }, [session, tenantId, page, listKey]);

  useEffect(() => {
    if (!selectedId) return undefined;
    const controller = new AbortController();
    const detailWindow = { page: 1, limit: DETAIL_LIMIT };
    setDetail({ loading: true, failure: null, request: null });
    setCancelReason('');
    setCancelIssue(null);
    setCandidates(LOADING);
    setEvidence(LOADING);
    getDiscoveryRequest(session, tenantId, selectedId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setDetail(next.kind === 'ok' ? { loading: false, failure: null, request: next.request } : { loading: false, failure: next, request: null });
    });
    listDiscoveryCandidates(session, tenantId, selectedId, detailWindow, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setCandidates(next.kind === 'ok' ? { loading: false, failure: null, page: next.page } : { loading: false, failure: next, page: null });
    });
    listDiscoveryEvidence(session, tenantId, selectedId, detailWindow, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setEvidence(next.kind === 'ok' ? { loading: false, failure: null, page: next.page } : { loading: false, failure: next, page: null });
    });
    return () => controller.abort();
  }, [session, tenantId, selectedId, detailKey]);

  useEffect(() => {
    if (!formOpen) return undefined;
    const controller = new AbortController();
    setProfiles({ loading: true, profiles: null });
    setSites({ loading: true, failure: null, items: null });
    listCredentialProfiles(session, tenantId, { limit: 100, offset: 0 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setProfiles({ loading: false, profiles: next.kind === 'ok' ? next.profiles : null });
    });
    listSites(session, tenantId, { page: 1, limit: 50 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setSites(next.kind === 'ok'
        ? { loading: false, failure: null, items: next.page.items }
        : { loading: false, failure: next, items: null });
    });
    formHeadingRef.current?.focus();
    return () => controller.abort();
  }, [session, tenantId, formOpen]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  const snmp = snmpAvailability(profiles.loading ? [] : profiles.profiles);
  const snmpReason = profiles.loading ? 'Loading credential profiles…' : snmp.reason;

  const update = (patch: Partial<DiscoveryFormDraft>) => {
    setDraft((current) => ({ ...current, ...patch }));
    setIssues({});
  };

  const closeForm = () => {
    setFormOpen(false);
    setIssues({});
    openButtonRef.current?.focus();
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (submitting) return;
    const effective = snmp.enabled ? draft : { ...draft, snmp: false };
    const found = discoveryFormIssues(effective);
    setIssues(found);
    const firstField = (Object.keys(found) as DiscoveryFormField[])[0];
    if (firstField) {
      document.getElementById(`provisioning-discovery-${firstField}`)?.focus();
      return;
    }
    const input = discoveryInputFromDraft(effective);
    const fingerprint = JSON.stringify(input);
    if (idempotency.current?.fingerprint !== fingerprint) {
      idempotency.current = { fingerprint, key: crypto.randomUUID() };
    }
    setSubmitting(true);
    setOutcome(null);
    const result = await submitDiscovery(session, tenantId, input, idempotency.current.key);
    setSubmitting(false);
    if (result.kind === 'accepted-placed' || result.kind === 'accepted-not-placed') {
      idempotency.current = null;
      setOutcome({
        tone: 'success',
        message: discoverySubmitMessage(result),
        technical: `request ${result.request.requestId} · status ${result.request.status}${result.request.failureReason ? ` · ${result.request.failureReason}` : ''}`,
      });
      setDraft(EMPTY_DISCOVERY_DRAFT);
      setFormOpen(false);
      setPage(1);
      setPagedByUser(false);
      setListKey((key) => key + 1);
      setSelectedId(result.request.requestId);
      setDetailKey((key) => key + 1);
    } else {
      const customer = discoveryFailure(result);
      setOutcome({ tone: 'error', title: customer.title, message: customer.message, technical: technicalSummary(result) });
    }
    setFocusOutcome((count) => count + 1);
  };

  const cancelSelected = async () => {
    if (!selectedId || cancelling || !detail.request || !discoveryCancelable(detail.request.status)) return;
    const trimmed = cancelReason.trim();
    if (trimmed.length === 0 || trimmed.length > DISCOVERY_CANCEL_REASON_MAX) {
      setCancelIssue(`Enter a cancellation reason (1–${DISCOVERY_CANCEL_REASON_MAX} characters).`);
      document.getElementById('provisioning-discovery-cancel-reason')?.focus();
      return;
    }
    setCancelIssue(null);
    setCancelling(true);
    setOutcome(null);
    const result = await cancelDiscovery(session, tenantId, selectedId, trimmed);
    setCancelling(false);
    if (result.kind === 'cancelled') {
      setOutcome({
        tone: 'success',
        message: discoveryCancelMessage(result.request),
        technical: `request ${result.request.requestId} · status ${result.request.status}${result.request.failureReason ? ` · ${result.request.failureReason}` : ''}`,
      });
      setCancelReason('');
      setListKey((key) => key + 1);
      setDetailKey((key) => key + 1);
    } else {
      const customer = discoveryCancelFailure(result);
      setOutcome({ tone: 'error', title: customer.title, message: customer.message, technical: technicalSummary(result) });
    }
    setFocusOutcome((count) => count + 1);
  };

  const listState = readDataState({ loading: list.loading, failure: list.failure, itemCount: list.page ? list.page.items.length : null }, 'collection');
  const detailState = readDataState({ loading: detail.loading, failure: detail.failure, itemCount: null }, 'item');
  const candidateState = readDataState({ loading: candidates.loading, failure: candidates.failure, itemCount: candidates.page ? candidates.page.items.length : null }, 'collection');
  const evidenceState = readDataState({ loading: evidence.loading, failure: evidence.failure, itemCount: evidence.page ? evidence.page.items.length : null }, 'collection');
  const fieldError = (field: DiscoveryFormField) => (issues[field]
    ? <span id={`provisioning-discovery-${field}-error`} className="provisioning__field-error">{issues[field]}</span>
    : null);
  const describedBy = (field: DiscoveryFormField, hint?: string) =>
    [issues[field] ? `provisioning-discovery-${field}-error` : null, hint ?? null].filter(Boolean).join(' ') || undefined;

  return (
    <div className="provisioning__stack">
      <div className="provisioning__toolbar">
        <button
          ref={openButtonRef}
          type="button"
          className="button button--primary"
          aria-expanded={formOpen}
          aria-controls="provisioning-discovery-form"
          onClick={() => (formOpen ? closeForm() : setFormOpen(true))}
        >
          New discovery
        </button>
        <button type="button" onClick={() => setListKey((key) => key + 1)}>Refresh</button>
      </div>

      {outcome ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone={outcome.tone}
          title={outcome.title}
          message={outcome.message}
          technical={outcome.technical}
          testId="provisioning-discovery-outcome"
        />
      ) : null}

      {formOpen ? (
        <section id="provisioning-discovery-form" className="provisioning__panel" aria-labelledby="provisioning-discovery-form-heading"
          onKeyDown={(event) => { if (event.key === 'Escape' && !(event.target instanceof HTMLSelectElement)) closeForm(); }}>
          <h3 id="provisioning-discovery-form-heading" ref={formHeadingRef} tabIndex={-1}>New discovery</h3>
          <form className="provisioning__form" onSubmit={submit} noValidate>
            <div className="provisioning__field">
              <label htmlFor="provisioning-discovery-name">Name</label>
              <input
                id="provisioning-discovery-name"
                type="text"
                value={draft.name}
                maxLength={DISCOVERY_INPUT_BOUNDS.maxNameLength}
                aria-required="true"
                aria-invalid={issues.name ? true : undefined}
                aria-describedby={describedBy('name')}
                onChange={(event) => update({ name: event.target.value })}
              />
              {fieldError('name')}
            </div>
            <div className="provisioning__field">
              <label htmlFor="provisioning-discovery-targets">Targets</label>
              <textarea
                id="provisioning-discovery-targets"
                rows={4}
                value={draft.targetsText}
                aria-required="true"
                aria-invalid={issues.targets ? true : undefined}
                aria-describedby={describedBy('targets', 'provisioning-discovery-targets-hint')}
                onChange={(event) => update({ targetsText: event.target.value })}
              />
              <span id="provisioning-discovery-targets-hint" className="provisioning__hint">
                Up to {DISCOVERY_INPUT_BOUNDS.maxTargets} IP addresses, hostnames or IPv4 CIDR ranges, one per line or separated by commas.
              </span>
              {fieldError('targets')}
            </div>
            <fieldset>
              <legend>Methods</legend>
              <label className="provisioning__choice">
                <input id="provisioning-discovery-methods" type="checkbox" checked={draft.icmp}
                  aria-invalid={issues.methods ? true : undefined} aria-describedby={describedBy('methods')} onChange={(event) => update({ icmp: event.target.checked })} />
                ICMP (reachability)
              </label>
              <label className="provisioning__choice">
                <input
                  type="checkbox"
                  checked={draft.snmp && snmp.enabled}
                  disabled={!snmp.enabled}
                  aria-describedby={snmpReason ? 'provisioning-discovery-snmp-reason' : undefined}
                  onChange={(event) => update({ snmp: event.target.checked })}
                />
                SNMP (device identity)
              </label>
              {snmpReason ? <p id="provisioning-discovery-snmp-reason" className="provisioning__hint">{snmpReason}</p> : null}
              {fieldError('methods')}
            </fieldset>
            {draft.snmp && snmp.enabled ? (
              <div className="provisioning__field">
                <label htmlFor="provisioning-discovery-credentialProfile">Credential profile</label>
                <select
                  id="provisioning-discovery-credentialProfile"
                  value={draft.credentialProfileId}
                  aria-required="true"
                  aria-invalid={issues.credentialProfile ? true : undefined}
                  aria-describedby={describedBy('credentialProfile')}
                  onChange={(event) => update({ credentialProfileId: event.target.value })}
                >
                  <option value="">Choose a profile</option>
                  {snmp.usable.map((profile) => (
                    <option key={profile.profileId} value={profile.profileId}>{profile.displayName}</option>
                  ))}
                </select>
                {fieldError('credentialProfile')}
              </div>
            ) : null}
            <div className="provisioning__inline-fields">
              <div className="provisioning__field">
                <label htmlFor="provisioning-discovery-timeoutMs">Timeout per attempt (ms, optional)</label>
                <input
                  id="provisioning-discovery-timeoutMs"
                  type="number"
                  inputMode="numeric"
                  min={DISCOVERY_INPUT_BOUNDS.minTimeoutMs}
                  max={DISCOVERY_INPUT_BOUNDS.maxTimeoutMs}
                  value={draft.timeoutMs}
                  placeholder="Server default"
                  aria-invalid={issues.timeoutMs ? true : undefined}
                  aria-describedby={describedBy('timeoutMs')}
                  onChange={(event) => update({ timeoutMs: event.target.value })}
                />
                {fieldError('timeoutMs')}
              </div>
              <div className="provisioning__field">
                <label htmlFor="provisioning-discovery-maxRetries">Retries (optional)</label>
                <input
                  id="provisioning-discovery-maxRetries"
                  type="number"
                  inputMode="numeric"
                  min={DISCOVERY_INPUT_BOUNDS.minRetries}
                  max={DISCOVERY_INPUT_BOUNDS.maxRetries}
                  value={draft.maxRetries}
                  placeholder="Server default"
                  aria-invalid={issues.maxRetries ? true : undefined}
                  aria-describedby={describedBy('maxRetries')}
                  onChange={(event) => update({ maxRetries: event.target.value })}
                />
                {fieldError('maxRetries')}
              </div>
            </div>
            <details className="provisioning__advanced" open={Boolean(issues.siteId || issues.sensorPoolId || draft.siteId)}>
              <summary>Advanced: site / sensor pool (optional)</summary>
              <p className="provisioning__hint">
                Choose a site from the authorized inventory when placement should prefer that site. Sensor pool lists are not
                browser-allowlisted yet — leave the pool blank to let the server choose an eligible Sensor.
              </p>
              <div className="provisioning__field">
                <label htmlFor="provisioning-discovery-siteId">Site ID</label>
                <input id="provisioning-discovery-siteId" type="text" value={draft.siteId} aria-invalid={issues.siteId ? true : undefined}
                  aria-describedby={describedBy('siteId', 'provisioning-discovery-site-hint')} onChange={(event) => update({ siteId: event.target.value })} />
                <span id="provisioning-discovery-site-hint" className="provisioning__hint">
                  {sites.loading
                    ? 'Loading sites…'
                    : sites.failure
                      ? 'Site inventory could not be loaded. Paste a site UUID if required.'
                      : sites.items && sites.items.length > 0
                        ? 'Select a site below, or paste a site UUID.'
                        : 'No sites were returned for this tenant; paste a site UUID if required.'}
                </span>
                {sites.failure ? (
                  <p className="provisioning__hint" role="status" data-testid="provisioning-discovery-site-inventory-unavailable">
                    Site inventory could not be loaded for this browser session.
                  </p>
                ) : null}
                {sites.items && sites.items.length > 0 ? (
                  <ul className="provisioning__row-actions" data-testid="provisioning-discovery-site-results">
                    {sites.items.slice(0, 12).map((site) => (
                      <li key={site.siteId}>
                        <button
                          type="button"
                          className="provisioning__row-link"
                          aria-pressed={draft.siteId === site.siteId}
                          data-testid={`provisioning-discovery-site-pick-${site.siteId}`}
                          onClick={() => update({ siteId: draft.siteId === site.siteId ? '' : site.siteId })}
                        >
                          {draft.siteId === site.siteId ? `Selected · ${site.name}` : site.name}
                        </button>
                      </li>
                    ))}
                  </ul>
                ) : null}
                {fieldError('siteId')}
              </div>
              <div className="provisioning__field">
                <label htmlFor="provisioning-discovery-sensorPoolId">Sensor pool ID</label>
                <input id="provisioning-discovery-sensorPoolId" type="text" value={draft.sensorPoolId} aria-invalid={issues.sensorPoolId ? true : undefined}
                  aria-describedby={describedBy('sensorPoolId')} onChange={(event) => update({ sensorPoolId: event.target.value })} />
                {fieldError('sensorPoolId')}
              </div>
            </details>
            <div className="provisioning__actions">
              <button type="submit" className="button button--primary" disabled={submitting}>
                {submitting ? 'Submitting…' : 'Start discovery'}
              </button>
              <button type="button" className="button button--secondary" onClick={closeForm}>Cancel</button>
            </div>
          </form>
        </section>
      ) : null}

      <div className="provisioning__split">
        <section className="provisioning__column" aria-labelledby="provisioning-discovery-list-heading">
          <h2 id="provisioning-discovery-list-heading">Discovery requests</h2>
          <ReadStatus
            state={listState}
            failure={list.failure}
            scope="collection"
            loadingTitle="Loading discovery requests"
            emptyTitle="No discovery requests yet"
            emptyMessage="The server returned no discovery requests for your tenant. Start one with New discovery."
            onRetry={() => setListKey((key) => key + 1)}
          />
          {listState === 'normal' && list.page ? (
            <div className="provisioning__table-scroll" role="region" aria-label="Discovery requests table" tabIndex={0}><table className="provisioning__table">
              <caption className="sr-only">Discovery requests</caption>
              <thead>
                <tr><th scope="col">Name</th><th scope="col">Status</th><th scope="col">Methods</th><th scope="col">Created</th></tr>
              </thead>
              <tbody>
                {list.page.items.map((request) => {
                  const status = discoveryStatusView(request);
                  return (
                    <tr key={request.requestId} data-request-id={request.requestId} data-status={request.status}>
                      <td>
                        <button type="button" className="provisioning__row-link" aria-current={selectedId === request.requestId ? true : undefined}
                          onClick={() => { setSelectedId(request.requestId); setDetailKey((key) => key + 1); }}>
                          {request.name}
                        </button>
                      </td>
                      <td data-waiting-for-sensor={status.waitingForSensor ? 'true' : undefined}>{status.label}</td>
                      <td>{request.requestedMethods.join(', ')}</td>
                      <td>{when(request.createdAt)}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table></div>
          ) : null}
          {list.page ? (
            <div className="provisioning__pager" role="group" aria-label="Discovery request pages">
              <button type="button" disabled={page <= 1} onClick={() => { setPagedByUser(true); setPage((p) => Math.max(1, p - 1)); }}>Previous</button>
              <span>Page {list.page.page} · {list.page.total} in total</span>
              <button type="button" disabled={!list.page.hasMore} onClick={() => { setPagedByUser(true); setPage((p) => p + 1); }}>Next</button>
            </div>
          ) : null}
          <span className="sr-only" role="status">{pagedByUser && list.page?.page === page ? `Page ${page} shown` : ''}</span>
        </section>

        <section className="provisioning__column" aria-labelledby="provisioning-discovery-detail-heading">
          <h2 id="provisioning-discovery-detail-heading">{detail.request ? detail.request.name : 'Request details'}</h2>
          {!selectedId ? <p className="provisioning__hint">Choose a discovery request to see its status, found devices and evidence.</p> : null}
          {selectedId ? (
            <ReadStatus state={detailState} failure={detail.failure} scope="item" loadingTitle="Loading request"
              emptyTitle="Request not available" emptyMessage="The request could not be shown." onRetry={() => setDetailKey((key) => key + 1)} />
          ) : null}
          {detail.request && detailState === 'normal' ? (
            <>
              <dl className="provisioning__facts">
                <div><dt>Status</dt><dd data-testid="provisioning-discovery-status">{discoveryStatusView(detail.request).label}</dd></div>
                <div><dt>Details</dt><dd>{discoveryStatusView(detail.request).detail}</dd></div>
                <div><dt>Methods</dt><dd>{detail.request.requestedMethods.join(', ')}</dd></div>
                <div><dt>Created</dt><dd>{when(detail.request.createdAt)}</dd></div>
                <div><dt>Started</dt><dd>{when(detail.request.startedAt)}</dd></div>
                <div><dt>Completed</dt><dd>{when(detail.request.completedAt)}</dd></div>
              </dl>
              <TechnicalDetails summary={`request ${detail.request.requestId} · status ${detail.request.status}${detail.request.failureReason ? ` · ${detail.request.failureReason}` : ''}${detail.request.assignedSensorId ? ` · sensor ${detail.request.assignedSensorId}` : ''}${detail.request.correlationId ? ` · correlation ${detail.request.correlationId}` : ''}`} />

              {discoveryCancelable(detail.request.status) ? (
                <div className="provisioning__cancel" data-testid="provisioning-discovery-cancel">
                  <h3 id="provisioning-discovery-cancel-heading">Cancel discovery</h3>
                  <p className="provisioning__hint">Stops further placement and probes for this request. Completed or failed discoveries cannot be cancelled.</p>
                  <label htmlFor="provisioning-discovery-cancel-reason">Cancellation reason</label>
                  <textarea
                    id="provisioning-discovery-cancel-reason"
                    data-testid="provisioning-discovery-cancel-reason"
                    value={cancelReason}
                    maxLength={DISCOVERY_CANCEL_REASON_MAX}
                    rows={2}
                    disabled={cancelling}
                    aria-invalid={cancelIssue ? true : undefined}
                    aria-describedby={cancelIssue ? 'provisioning-discovery-cancel-reason-error' : undefined}
                    onChange={(event) => {
                      setCancelReason(event.target.value);
                      setCancelIssue(null);
                    }}
                  />
                  {cancelIssue ? (
                    <span id="provisioning-discovery-cancel-reason-error" className="provisioning__field-error">{cancelIssue}</span>
                  ) : null}
                  <button
                    type="button"
                    className="provisioning__button provisioning__button--danger"
                    data-testid="provisioning-discovery-cancel-submit"
                    disabled={cancelling}
                    onClick={() => { void cancelSelected(); }}
                  >
                    {cancelling ? 'Cancelling…' : 'Cancel discovery'}
                  </button>
                </div>
              ) : null}

              <h3>Found devices</h3>
              <ReadStatus state={candidateState} failure={candidates.failure} scope="collection" loadingTitle="Loading found devices"
                emptyTitle="No devices found yet" emptyMessage="The server reports no discovered devices for this request so far."
                onRetry={() => setDetailKey((key) => key + 1)} />
              {candidateState === 'normal' && candidates.page ? (
                <div className="provisioning__table-scroll" role="region" aria-label="Found devices table" tabIndex={0}><table className="provisioning__table">
                  <caption className="sr-only">Devices found by this discovery</caption>
                  <thead><tr><th scope="col">Address</th><th scope="col">Name</th><th scope="col">Confidence</th><th scope="col">Review</th></tr></thead>
                  <tbody>
                    {candidates.page.items.map((item) => (
                      <tr key={item.candidateId}>
                        <td>{item.targetAddress}</td>
                        <td>{item.discoveredName ?? 'Not reported'}</td>
                        <td>{codeLabel(item.confidence)}</td>
                        <td>{codeLabel(item.reviewStatus)}{item.conflictDetected ? ' · identity conflict' : ''}</td>
                      </tr>
                    ))}
                  </tbody>
                </table></div>
              ) : null}
              {candidates.page?.hasMore ? <p className="provisioning__hint">Showing the first {DETAIL_LIMIT} of {candidates.page.total}.</p> : null}

              <h3>Evidence</h3>
              <ReadStatus state={evidenceState} failure={evidence.failure} scope="collection" loadingTitle="Loading evidence"
                emptyTitle="No evidence recorded yet" emptyMessage="The server reports no probe evidence for this request so far."
                onRetry={() => setDetailKey((key) => key + 1)} />
              {evidenceState === 'normal' && evidence.page ? (
                <div className="provisioning__table-scroll" role="region" aria-label="Evidence table" tabIndex={0}><table className="provisioning__table">
                  <caption className="sr-only">Probe evidence for this discovery</caption>
                  <thead><tr><th scope="col">Protocol</th><th scope="col">Result</th><th scope="col">Reachability</th><th scope="col">Observed</th></tr></thead>
                  <tbody>
                    {evidence.page.items.map((item) => (
                      <tr key={item.evidenceId}>
                        <td>{item.protocol}</td>
                        <td>{codeLabel(item.status)}</td>
                        <td>{codeLabel(item.reachabilityKind)}</td>
                        <td>{when(item.observedAt)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table></div>
              ) : null}
              {evidence.page?.hasMore ? <p className="provisioning__hint">Showing the first {DETAIL_LIMIT} of {evidence.page.total}.</p> : null}
            </>
          ) : null}
        </section>
      </div>
    </div>
  );
};
