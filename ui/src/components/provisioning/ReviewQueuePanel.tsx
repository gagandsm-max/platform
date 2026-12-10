import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure, Page } from '../../platform/core-api-http';
import { codeLabel } from '../../platform/customer-labels';
import {
  DECISION_REASON_MAX,
  ONBOARDING_STATES,
  decideCandidate,
  getOnboardingCandidate,
  listOnboardingCandidates,
  type DecisionResultRecord,
  type OnboardingCandidateRecord,
} from '../../platform/onboarding-client';
import { getSite } from '../../platform/sites-client';
import {
  DECISION_LABELS,
  decisionFailure,
  decisionFormIssues,
  decisionInputFromDraft,
  decisionPanelModel,
  decisionResultMessage,
  identityConflictLabel,
  lifecycleLabel,
  readDataState,
  technicalSummary,
  type DecisionFormDraft,
  type DecisionFormIssues,
} from '../../platform/provisioning-vm';
import { ActivationPanel } from './ActivationPanel';
import { BulkDecidePanel } from './BulkDecidePanel';
import { OutcomeNotice, ReadStatus, TechnicalDetails } from './ProvisioningStatus';

const PAGE_SIZE = 25;
const EMPTY_DRAFT: DecisionFormDraft = { decision: null, reason: '', displayName: '' };

const candidateName = (candidate: OnboardingCandidateRecord): string =>
  candidate.proposedDisplayName ?? candidate.discoveredName ?? 'Unnamed candidate';

const when = (iso: string | null): string => (iso ? new Date(iso).toLocaleString() : 'Not reported');

interface ReviewQueuePanelProps {
  session: CoreApiSession;
  tenantId: string;
}

export const ReviewQueuePanel: React.FC<ReviewQueuePanelProps> = ({ session, tenantId }) => {
  const [stateFilter, setStateFilter] = useState<string>('PENDING_APPROVAL');
  const [page, setPage] = useState(1);
  const [pagedByUser, setPagedByUser] = useState(false);
  const [listKey, setListKey] = useState(0);
  const [list, setList] = useState<{ loading: boolean; failure: CoreFailure | null; page: Page<OnboardingCandidateRecord> | null }>(
    { loading: true, failure: null, page: null },
  );

  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [detailKey, setDetailKey] = useState(0);
  const [detail, setDetail] = useState<{ loading: boolean; failure: CoreFailure | null; candidate: OnboardingCandidateRecord | null }>(
    { loading: false, failure: null, candidate: null },
  );

  const [draft, setDraft] = useState<DecisionFormDraft>(EMPTY_DRAFT);
  const [issues, setIssues] = useState<DecisionFormIssues>({});
  const [submitting, setSubmitting] = useState(false);
  const [result, setResult] = useState<DecisionResultRecord | null>(null);
  const [failure, setFailure] = useState<{ failure: CoreFailure; decision: string } | null>(null);
  const [siteName, setSiteName] = useState<string | null>(null);
  const [siteLookup, setSiteLookup] = useState<'idle' | 'loading' | 'ready' | 'unavailable'>('idle');
  const idempotency = useRef<{ fingerprint: string; key: string } | null>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const detailHeadingRef = useRef<HTMLHeadingElement>(null);
  const reasonRef = useRef<HTMLTextAreaElement>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(() => new Set());

  useEffect(() => {
    const controller = new AbortController();
    setList((current) => ({ ...current, loading: true, failure: null }));
    listOnboardingCandidates(session, tenantId, { state: stateFilter || null, page, limit: PAGE_SIZE }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setList(next.kind === 'ok' ? { loading: false, failure: null, page: next.page } : { loading: false, failure: next, page: null });
    });
    return () => controller.abort();
  }, [session, tenantId, stateFilter, page, listKey]);

  useEffect(() => {
    setSelectedIds(new Set());
  }, [stateFilter, page, tenantId]);

  useEffect(() => {
    if (!selectedId) return undefined;
    const controller = new AbortController();
    setDetail((current) => ({ ...current, loading: true, failure: null }));
    setSiteName(null);
    setSiteLookup('idle');
    getOnboardingCandidate(session, tenantId, selectedId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setDetail(next.kind === 'ok'
        ? { loading: false, failure: null, candidate: next.candidate }
        : { loading: false, failure: next, candidate: null });
    });
    return () => controller.abort();
  }, [session, tenantId, selectedId, detailKey]);

  useEffect(() => {
    const siteId = detail.candidate?.proposedSiteId ?? null;
    if (!siteId || detail.loading) {
      setSiteName(null);
      setSiteLookup(siteId ? 'loading' : 'idle');
      return undefined;
    }
    const controller = new AbortController();
    setSiteLookup('loading');
    setSiteName(null);
    void getSite(session, tenantId, siteId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      if (next.kind === 'ok') {
        setSiteName(next.site.name);
        setSiteLookup('ready');
      } else {
        setSiteName(null);
        setSiteLookup('unavailable');
      }
    });
    return () => controller.abort();
  }, [session, tenantId, detail.candidate?.proposedSiteId, detail.loading, detail.candidate?.candidateId]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  const selectedIdRef = useRef<string | null>(null);
  selectedIdRef.current = selectedId;

  const select = (candidateId: string) => {
    setSelectedId(candidateId);
    setDraft(EMPTY_DRAFT);
    setIssues({});
    setResult(null);
    setFailure(null);
    idempotency.current = null;
    setDetailKey((key) => key + 1);
  };

  const reloadCandidate = () => {
    setFailure(null);
    setResult(null);
    idempotency.current = null;
    setDetailKey((key) => key + 1);
    setListKey((key) => key + 1);
    detailHeadingRef.current?.focus();
  };

  const updateDraft = (patch: Partial<DecisionFormDraft>) => {
    setDraft((current) => ({ ...current, ...patch }));
    setIssues({});
  };

  const candidate = detail.candidate;
  const panel = candidate ? decisionPanelModel(candidate) : null;

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!candidate || !panel || submitting) return;
    const found = decisionFormIssues(draft, panel.decisions);
    setIssues(found);
    if (found.decision) {
      document.getElementById('provisioning-decision-0')?.focus();
      return;
    }
    if (found.reason || found.displayName) {
      (found.reason ? reasonRef.current : document.getElementById('provisioning-decision-display-name'))?.focus();
      return;
    }
    const input = decisionInputFromDraft(draft, candidate.revision);
    const fingerprint = JSON.stringify([candidate.candidateId, input]);
    if (idempotency.current?.fingerprint !== fingerprint) {
      idempotency.current = { fingerprint, key: crypto.randomUUID() };
    }
    setSubmitting(true);
    setFailure(null);
    setResult(null);
    const submittedId = candidate.candidateId;
    const outcome = await decideCandidate(session, tenantId, submittedId, input, idempotency.current.key);
    setSubmitting(false);
    if (selectedIdRef.current !== submittedId) {
      setListKey((key) => key + 1);
      return;
    }
    if (outcome.kind === 'decided') {
      idempotency.current = null;
      setResult(outcome.result);
      setDraft(EMPTY_DRAFT);
      setDetailKey((key) => key + 1);
      setListKey((key) => key + 1);
    } else {
      setFailure({ failure: outcome, decision: input.decision });
    }
    setFocusOutcome((count) => count + 1);
  };

  const listState = readDataState(
    { loading: list.loading, failure: list.failure, itemCount: list.page ? list.page.items.length : null },
    'collection',
  );
  const detailState = readDataState({ loading: detail.loading, failure: detail.failure, itemCount: null }, 'item');
  const customerFailure = failure ? decisionFailure(failure.failure, failure.decision) : null;
  const pageItems = list.page?.items ?? [];
  const allPageSelected = pageItems.length > 0 && pageItems.every((item) => selectedIds.has(item.candidateId));

  const toggleSelected = (candidateId: string) => {
    setSelectedIds((current) => {
      const next = new Set(current);
      if (next.has(candidateId)) next.delete(candidateId);
      else next.add(candidateId);
      return next;
    });
  };

  const toggleSelectAllPage = () => {
    setSelectedIds(() => {
      if (allPageSelected) return new Set();
      return new Set(pageItems.map((item) => item.candidateId));
    });
  };

  return (
    <div className="provisioning__split">
      <section className="provisioning__column" aria-labelledby="provisioning-queue-heading">
        <h2 id="provisioning-queue-heading">Candidates</h2>
        <div className="provisioning__toolbar">
          <label htmlFor="provisioning-queue-state">
            Show
            <select
              id="provisioning-queue-state"
              value={stateFilter}
              onChange={(event) => {
                setStateFilter(event.target.value);
                setPagedByUser(false);
                setPage(1);
              }}
            >
              <option value="">All states</option>
              {ONBOARDING_STATES.map((state) => (
                <option key={state} value={state}>{lifecycleLabel(state)}</option>
              ))}
            </select>
          </label>
          <button type="button" onClick={() => setListKey((key) => key + 1)}>Refresh</button>
        </div>
        <ReadStatus
          state={listState}
          failure={list.failure}
          scope="collection"
          loadingTitle="Loading candidates"
          emptyTitle="No candidates in this view"
          emptyMessage="The server returned no onboarding candidates for this filter. Run a discovery or choose another state."
          onRetry={() => setListKey((key) => key + 1)}
        />
        {listState === 'normal' && list.page ? (
          <>
            <div className="provisioning__table-scroll" role="region" aria-label="Onboarding candidates table" tabIndex={0}><table className="provisioning__table">
              <caption className="sr-only">Onboarding candidates</caption>
              <thead>
                <tr>
                  <th scope="col">
                    <label className="provisioning__choice">
                      <input
                        type="checkbox"
                        checked={allPageSelected}
                        onChange={toggleSelectAllPage}
                        aria-label="Select all candidates on this page for bulk decision"
                        data-testid="provisioning-bulk-select-all"
                      />
                      Select
                    </label>
                  </th>
                  <th scope="col">Name</th>
                  <th scope="col">Source</th>
                  <th scope="col">State</th>
                  <th scope="col">Identity</th>
                </tr>
              </thead>
              <tbody>
                {list.page.items.map((item) => (
                  <tr key={item.candidateId} data-candidate-id={item.candidateId}>
                    <td>
                      <input
                        type="checkbox"
                        checked={selectedIds.has(item.candidateId)}
                        onChange={() => toggleSelected(item.candidateId)}
                        aria-label={`Select ${candidateName(item)} for bulk decision`}
                        data-testid={`provisioning-bulk-select-${item.candidateId}`}
                      />
                    </td>
                    <td>
                      <button
                        type="button"
                        className="provisioning__row-link"
                        aria-current={selectedId === item.candidateId ? true : undefined}
                        onClick={() => select(item.candidateId)}
                      >
                        {candidateName(item)}
                      </button>
                    </td>
                    <td>{codeLabel(item.sourceType)}</td>
                    <td data-lifecycle={item.lifecycleState}>{lifecycleLabel(item.lifecycleState)}</td>
                    <td>{identityConflictLabel(item.identityConflictState)}</td>
                  </tr>
                ))}
              </tbody>
            </table></div>
          </>
        ) : null}
        {list.page ? (
          <div className="provisioning__pager" role="group" aria-label="Candidate pages">
            <button type="button" disabled={page <= 1} onClick={() => { setPagedByUser(true); setPage((p) => Math.max(1, p - 1)); }}>Previous</button>
            <span>Page {list.page.page} · {list.page.total} in total</span>
            <button type="button" disabled={!list.page.hasMore} onClick={() => { setPagedByUser(true); setPage((p) => p + 1); }}>Next</button>
          </div>
        ) : null}
        <BulkDecidePanel
          session={session}
          tenantId={tenantId}
          candidates={pageItems}
          selectedIds={selectedIds}
          onSelectedIdsChange={setSelectedIds}
          onSettled={() => setListKey((key) => key + 1)}
        />
        <span className="sr-only" role="status">{pagedByUser && list.page?.page === page ? `Page ${page} shown` : ''}</span>
      </section>

      <section className="provisioning__column" aria-labelledby="provisioning-candidate-heading">
        <h2 id="provisioning-candidate-heading" ref={detailHeadingRef} tabIndex={-1}>
          {candidate ? candidateName(candidate) : 'Candidate review'}
        </h2>
        {!selectedId ? (
          <p className="provisioning__hint">Choose a candidate to review its details and record a decision.</p>
        ) : null}
        {selectedId && detailState !== 'normal' ? (
          <ReadStatus
            state={detailState}
            failure={detail.failure}
            scope="item"
            loadingTitle="Loading candidate"
            emptyTitle="Candidate not available"
            emptyMessage="The candidate could not be shown."
            onRetry={() => setDetailKey((key) => key + 1)}
          />
        ) : null}

        {result ? (
          <OutcomeNotice
            ref={outcomeRef}
            tone="success"
            message={decisionResultMessage(result)}
            testId="provisioning-decision-result"
            technical={`decision ${result.decisionId} · ${result.decision} · state ${result.lifecycleState} · provisioning ${result.provisioningStatus} · revision ${result.afterRevision}`}
          />
        ) : null}
        {customerFailure && failure ? (
          <OutcomeNotice
            ref={outcomeRef}
            tone="error"
            title={customerFailure.title}
            message={customerFailure.message}
            actionLabel={customerFailure.action === 'reload' ? 'Reload candidate' : customerFailure.action === 'retry' ? 'Try again' : undefined}
            onAction={customerFailure.action === 'reload'
              ? reloadCandidate
              : customerFailure.action === 'retry'
                ? () => document.getElementById('provisioning-decision-submit')?.click()
                : undefined}
            technical={technicalSummary(failure.failure)}
            testId="provisioning-decision-failure"
          />
        ) : null}

        {candidate && detailState === 'normal' && panel ? (
          <>
            <dl className="provisioning__facts">
              <div><dt>State</dt><dd data-lifecycle={candidate.lifecycleState}>{lifecycleLabel(candidate.lifecycleState)}</dd></div>
              <div><dt>Identity</dt><dd>{identityConflictLabel(candidate.identityConflictState)}</dd></div>
              <div><dt>Found by</dt><dd>{codeLabel(candidate.sourceType)}</dd></div>
              <div><dt>Discovered name</dt><dd>{candidate.discoveredName ?? 'Not reported'}</dd></div>
              <div><dt>First seen</dt><dd>{when(candidate.firstSeenAt)}</dd></div>
              <div><dt>Last seen</dt><dd>{when(candidate.lastSeenAt)}</dd></div>
              <div>
                <dt>Proposed site</dt>
                <dd data-testid="provisioning-proposed-site">
                  {!candidate.proposedSiteId
                    ? 'Not set'
                    : siteLookup === 'ready' && siteName
                      ? siteName
                      : siteLookup === 'unavailable'
                        ? 'Site set (name unavailable)'
                        : 'Loading site name…'}
                </dd>
              </div>
            </dl>
            <TechnicalDetails
              summary={`candidate ${candidate.candidateId} · revision ${candidate.revision} · source ${candidate.sourceType}${candidate.sourceRef ? ` ${candidate.sourceRef}` : ''}${candidate.entityId ? ` · entity ${candidate.entityId}` : ''}${candidate.proposedSiteId ? ` · site ${candidate.proposedSiteId}` : ''} · identity ${candidate.identityConflictState}`}
            />

            {panel.note ? <p className="provisioning__note" data-testid="provisioning-decision-note">{panel.note}</p> : null}

            <ActivationPanel
              session={session}
              tenantId={tenantId}
              candidate={candidate}
              onActivated={reloadCandidate}
            />

            {panel.decisions.length > 0 ? (
              <form className="provisioning__form" onSubmit={submit} noValidate aria-labelledby="provisioning-decision-legend">
                <fieldset aria-describedby={issues.decision ? 'provisioning-decision-error' : undefined}>
                  <legend id="provisioning-decision-legend">Decision</legend>
                  {panel.decisions.map((decision, index) => (
                    <label key={decision} className="provisioning__choice">
                      <input
                        id={`provisioning-decision-${index}`}
                        type="radio"
                        name="provisioning-decision"
                        value={decision}
                        checked={draft.decision === decision}
                        onChange={() => updateDraft({ decision })}
                      />
                      {DECISION_LABELS[decision]}
                    </label>
                  ))}
                  {issues.decision ? <p id="provisioning-decision-error" className="provisioning__field-error">{issues.decision}</p> : null}
                </fieldset>
                {draft.decision === 'APPROVE' ? (
                  <div className="provisioning__field">
                    <label htmlFor="provisioning-decision-display-name">Display name (optional)</label>
                    <input
                      id="provisioning-decision-display-name"
                      type="text"
                      value={draft.displayName}
                      maxLength={255}
                      placeholder={candidate.proposedDisplayName ?? candidate.discoveredName ?? ''}
                      aria-invalid={issues.displayName ? true : undefined}
                      aria-describedby={issues.displayName ? 'provisioning-decision-display-name-error' : undefined}
                      onChange={(event) => updateDraft({ displayName: event.target.value })}
                    />
                    {issues.displayName ? <span id="provisioning-decision-display-name-error" className="provisioning__field-error">{issues.displayName}</span> : null}
                  </div>
                ) : null}
                <div className="provisioning__field">
                  <label htmlFor="provisioning-decision-reason">Reason (required, recorded in the audit history)</label>
                  <textarea
                    id="provisioning-decision-reason"
                    ref={reasonRef}
                    rows={3}
                    value={draft.reason}
                    maxLength={DECISION_REASON_MAX}
                    aria-required="true"
                    aria-invalid={issues.reason ? true : undefined}
                    aria-describedby={issues.reason ? 'provisioning-decision-reason-error' : 'provisioning-decision-reason-count'}
                    onChange={(event) => updateDraft({ reason: event.target.value })}
                  />
                  <span id="provisioning-decision-reason-count" className="provisioning__hint">
                    {draft.reason.length} of {DECISION_REASON_MAX} characters
                  </span>
                  {issues.reason ? <span id="provisioning-decision-reason-error" className="provisioning__field-error">{issues.reason}</span> : null}
                </div>
                <div className="provisioning__actions">
                  <button id="provisioning-decision-submit" type="submit" className="button button--primary" disabled={submitting}>
                    {submitting ? 'Recording decision…' : 'Record decision'}
                  </button>
                </div>
              </form>
            ) : null}
          </>
        ) : null}
      </section>
    </div>
  );
};
