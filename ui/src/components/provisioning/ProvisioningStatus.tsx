import React, { forwardRef } from 'react';
import { PageState } from '../PageState';
import type { CoreFailure } from '../../platform/core-api-http';
import { DATA_STATE_COPY, type CustomerDataState } from '../../platform/data-state-semantics';
import { readFailureCopy, technicalSummary, type CustomerFailure, type ReadScope } from '../../platform/provisioning-vm';

export const TechnicalDetails: React.FC<{ summary: string | null }> = ({ summary }) =>
  summary ? (
    <details className="technical-details">
      <summary>Technical details</summary>
      <p>{summary}</p>
    </details>
  ) : null;

interface ReadStatusProps {
  state: CustomerDataState;
  failure: CoreFailure | null;
  scope: ReadScope;
  loadingTitle: string;
  emptyTitle: string;
  emptyMessage: string;
  onRetry: () => void;
  copy?: CustomerFailure;
}

/** Renders every non-normal read state; returns nothing when data is ready to show. */
export const ReadStatus: React.FC<ReadStatusProps> = ({
  state, failure, scope, loadingTitle, emptyTitle, emptyMessage, onRetry, copy,
}) => {
  if (state === 'normal') {
    return null;
  }
  if (state === 'loading') {
    return <PageState kind="loading" title={loadingTitle} message="Reading the latest data for your tenant." />;
  }
  if (state === 'empty') {
    return <PageState kind="empty" title={emptyTitle} message={emptyMessage} />;
  }
  if (!failure) {
    return <PageState kind={state} title={DATA_STATE_COPY[state].title} message={DATA_STATE_COPY[state].message} />;
  }
  const customer = copy ?? readFailureCopy(failure, scope);
  return (
    <div className="provisioning__read-failure">
      <PageState
        kind={customer.state}
        title={customer.title}
        message={customer.message}
        actionLabel={customer.action === 'none' ? undefined : 'Try again'}
        onAction={customer.action === 'none' ? undefined : onRetry}
      />
      <TechnicalDetails summary={technicalSummary(failure)} />
    </div>
  );
};

interface OutcomeNoticeProps {
  tone: 'success' | 'error';
  title?: string;
  message: string;
  actionLabel?: string;
  onAction?: () => void;
  technical?: string | null;
  testId?: string;
}

/**
 * Focusable outcome of a mutation; callers move focus here when the request completes.
 * No live-region role: the focus move announces it, and a role would announce it twice.
 */
export const OutcomeNotice = forwardRef<HTMLDivElement, OutcomeNoticeProps>(
  ({ tone, title, message, actionLabel, onAction, technical = null, testId }, ref) => (
    <div
      ref={ref}
      className={`provisioning__outcome provisioning__outcome--${tone}`}
      tabIndex={-1}
      data-testid={testId}
    >
      {title ? <strong>{title}</strong> : null}
      <p>{message}</p>
      {actionLabel && onAction ? (
        <button type="button" className="button button--secondary" onClick={onAction}>{actionLabel}</button>
      ) : null}
      <TechnicalDetails summary={technical} />
    </div>
  ),
);
OutcomeNotice.displayName = 'OutcomeNotice';
