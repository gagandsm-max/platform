import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import {
  BULK_ONBOARDING_DECISIONS,
  BULK_ONBOARDING_MAX_ITEMS,
  cancelBulkOnboarding,
  getBulkOnboardingStatus,
  isBulkOperationActive,
  submitBulkDecide,
  type BulkOnboardingStatus,
} from '../../platform/bulk-onboarding-client';
import { DECISION_REASON_MAX, type OnboardingCandidateRecord } from '../../platform/onboarding-client';
import {
  DECISION_LABELS,
  decisionFailure,
  technicalSummary,
} from '../../platform/provisioning-vm';
import { OutcomeNotice } from './ProvisioningStatus';

const POLL_MS = 2000;

interface BulkDecidePanelProps {
  session: CoreApiSession;
  tenantId: string;
  candidates: readonly OnboardingCandidateRecord[];
  selectedIds: ReadonlySet<string>;
  onSelectedIdsChange: (next: Set<string>) => void;
  onSettled: () => void;
}

export const BulkDecidePanel: React.FC<BulkDecidePanelProps> = ({
  session,
  tenantId,
  candidates,
  selectedIds,
  onSelectedIdsChange,
  onSettled,
}) => {
  const [decision, setDecision] = useState<string>('APPROVE');
  const [reason, setReason] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [failure, setFailure] = useState<CoreFailure | null>(null);
  const [status, setStatus] = useState<BulkOnboardingStatus | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const idempotency = useRef<{ fingerprint: string; key: string } | null>(null);
  const cancelIdempotency = useRef<string | null>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const pollAbort = useRef<AbortController | null>(null);
  const onSettledRef = useRef(onSettled);
  onSettledRef.current = onSettled;

  useEffect(() => () => {
    pollAbort.current?.abort();
  }, []);

  useEffect(() => {
    // Poll while the operation remains active even when Core returns an unchanged revision.
    // Version is intentionally omitted from deps so an identical QUEUED/RUNNING response cannot
    // permanently stop the schedule (Codex FE9FFE-F1).
    if (!status || !isBulkOperationActive(status.state)) return undefined;
    pollAbort.current?.abort();
    const controller = new AbortController();
    pollAbort.current = controller;
    const operationId = status.operationId;
    let cancelled = false;
    let timer: number | undefined;

    const schedule = () => {
      timer = window.setTimeout(() => {
        void getBulkOnboardingStatus(session, tenantId, operationId, controller.signal).then((next) => {
          if (cancelled || controller.signal.aborted) return;
          if (next.kind === 'ok') {
            setStatus(next.status);
            setFailure(null);
            if (!isBulkOperationActive(next.status.state)) {
              onSettledRef.current();
              return;
            }
            schedule();
            return;
          }
          // Transient read failure: keep polling; show recovery without inventing a terminal state.
          setFailure(next);
          schedule();
        });
      }, POLL_MS);
    };
    schedule();
    return () => {
      cancelled = true;
      if (timer !== undefined) window.clearTimeout(timer);
      controller.abort();
    };
  }, [session, tenantId, status?.operationId, status?.state]);

  const selected = candidates.filter((c) => selectedIds.has(c.candidateId));
  const overLimit = selected.length > BULK_ONBOARDING_MAX_ITEMS;
  const customerFailure = failure ? decisionFailure(failure, decision) : null;

  const clearSelection = () => onSelectedIdsChange(new Set());

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (submitting || selected.length === 0) return;
    if (overLimit) {
      setFormError(`Select at most ${BULK_ONBOARDING_MAX_ITEMS} candidates.`);
      return;
    }
    if (!reason.trim()) {
      setFormError('A reason is required for bulk decisions.');
      return;
    }
    setFormError(null);
    const input = {
      items: selected.map((c) => ({ candidateId: c.candidateId, expectedRevision: c.revision })),
      decision,
      reason: reason.trim(),
      displayName: decision === 'APPROVE' && displayName.trim() ? displayName.trim() : null,
    };
    const fingerprint = JSON.stringify(input);
    if (idempotency.current?.fingerprint !== fingerprint) {
      idempotency.current = { fingerprint, key: crypto.randomUUID() };
    }
    setSubmitting(true);
    setFailure(null);
    const outcome = await submitBulkDecide(session, tenantId, input, idempotency.current.key);
    setSubmitting(false);
    if (outcome.kind === 'ok') {
      idempotency.current = null;
      cancelIdempotency.current = null;
      setStatus(outcome.status);
      clearSelection();
      setReason('');
      setDisplayName('');
      if (!isBulkOperationActive(outcome.status.state)) {
        onSettled();
      }
      outcomeRef.current?.focus();
    } else {
      setFailure(outcome);
      outcomeRef.current?.focus();
    }
  };

  const requestCancel = async () => {
    if (!status || cancelling || !isBulkOperationActive(status.state)) return;
    if (!cancelIdempotency.current) cancelIdempotency.current = crypto.randomUUID();
    setCancelling(true);
    setFailure(null);
    const outcome = await cancelBulkOnboarding(
      session,
      tenantId,
      status.operationId,
      status.version,
      'Operator cancelled bulk onboarding from the review queue',
      cancelIdempotency.current,
    );
    setCancelling(false);
    if (outcome.kind === 'ok') {
      setStatus(outcome.status);
      if (!isBulkOperationActive(outcome.status.state)) onSettled();
    } else {
      setFailure(outcome);
    }
  };

  if (selectedIds.size === 0 && !status && !failure) {
    return null;
  }

  return (
    <section className="provisioning__panel" aria-labelledby="provisioning-bulk-heading" data-testid="provisioning-bulk-panel">
      <h3 id="provisioning-bulk-heading">Bulk decision</h3>
      <p className="provisioning__hint">
        Applies one audited decision to every selected candidate. Core processes the batch asynchronously;
        single-candidate review remains available in the detail column.
      </p>

      {selectedIds.size > 0 ? (
        <form className="provisioning__form" onSubmit={submit} noValidate>
          <p data-testid="provisioning-bulk-selection-count">
            {selected.length} selected
            {overLimit ? ` (limit ${BULK_ONBOARDING_MAX_ITEMS})` : ''}
          </p>
          <fieldset>
            <legend>Decision</legend>
            {BULK_ONBOARDING_DECISIONS.map((value, index) => (
              <label key={value} className="provisioning__choice">
                <input
                  id={`provisioning-bulk-decision-${index}`}
                  type="radio"
                  name="provisioning-bulk-decision"
                  value={value}
                  checked={decision === value}
                  onChange={() => setDecision(value)}
                />
                {DECISION_LABELS[value]}
              </label>
            ))}
          </fieldset>
          {decision === 'APPROVE' ? (
            <div className="provisioning__field">
              <label htmlFor="provisioning-bulk-display-name">Shared display name (optional)</label>
              <input
                id="provisioning-bulk-display-name"
                type="text"
                value={displayName}
                maxLength={255}
                onChange={(event) => setDisplayName(event.target.value)}
              />
            </div>
          ) : null}
          <div className="provisioning__field">
            <label htmlFor="provisioning-bulk-reason">Reason (required)</label>
            <textarea
              id="provisioning-bulk-reason"
              rows={2}
              value={reason}
              maxLength={DECISION_REASON_MAX}
              aria-required="true"
              onChange={(event) => setReason(event.target.value)}
            />
          </div>
          {formError ? <p className="provisioning__field-error" role="alert">{formError}</p> : null}
          <div className="provisioning__actions">
            <button type="submit" className="button button--primary" disabled={submitting || overLimit || selected.length === 0}>
              {submitting ? 'Submitting bulk decision…' : 'Apply to selected'}
            </button>
            <button type="button" onClick={clearSelection} disabled={submitting}>Clear selection</button>
          </div>
        </form>
      ) : null}

      {customerFailure && failure ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone="error"
          title={customerFailure.title}
          message={customerFailure.message}
          technical={technicalSummary(failure)}
          testId="provisioning-bulk-failure"
        />
      ) : null}

      {status ? (
        <div
          ref={outcomeRef}
          tabIndex={-1}
          className="provisioning__note"
          data-testid="provisioning-bulk-status"
          role="status"
        >
          <p>
            Bulk operation {status.state.replace(/_/g, ' ').toLowerCase()}
            {' · '}
            {status.successCount} succeeded, {status.failedCount} failed, {status.skippedCount} skipped
            {' of '}
            {status.totalCount}
            {status.cancelRequested ? ' · cancel requested' : ''}
          </p>
          {status.errorCode ? <p>Error code: {status.errorCode}</p> : null}
          <TechnicalOpId operationId={status.operationId} correlationId={status.correlationId} version={status.version} />
          {isBulkOperationActive(status.state) ? (
            <div className="provisioning__actions">
              <button type="button" onClick={() => void requestCancel()} disabled={cancelling || status.cancelRequested}>
                {cancelling ? 'Requesting cancel…' : status.cancelRequested ? 'Cancel requested' : 'Cancel remaining'}
              </button>
            </div>
          ) : null}
          {status.results.length > 0 ? (
            <ul data-testid="provisioning-bulk-item-results">
              {status.results.slice(0, 25).map((item) => (
                <li key={`${item.index}-${item.candidateId}`}>
                  {item.candidateId.slice(0, 8)}… · {item.result}
                  {item.errorCode ? ` (${item.errorCode})` : ''}
                </li>
              ))}
              {status.results.length > 25 ? <li>…and {status.results.length - 25} more</li> : null}
            </ul>
          ) : null}
        </div>
      ) : null}
    </section>
  );
};

const TechnicalOpId: React.FC<{ operationId: string; correlationId: string; version: number }> = ({
  operationId,
  correlationId,
  version,
}) => (
  <p className="provisioning__hint">
    operation {operationId} · version {version} · correlation {correlationId}
  </p>
);
