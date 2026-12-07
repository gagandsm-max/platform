import { codeLabel, freshnessLabel, qualityReasonLabel } from '../../platform/customer-labels';
import React, { useEffect, useMemo, useRef, useState } from 'react';
import type { WorkspaceDefinition } from '../../platform/navigation';
import type { AlertConsoleVm } from '../../platform/alert-console-vm';
import {
  alertConsoleEmptyRowsMessage,
  alertConsoleVisibleQualitySummary,
  alertConsoleCustomerQualitySummary,
  buildAlertConsoleVm,
} from '../../platform/alert-console-vm';
import { loadAlertDetail, type AlertDetailResult } from '../../platform/alert-console-live-client';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import { PageState } from '../PageState';
import type { PageStateKind } from '../../platform/screen-state';

interface AlertConsoleProps {
  readonly workspace: WorkspaceDefinition;
  readonly model?: AlertConsoleVm | null;
  readonly onApplyFilters?: (filters: { state: string; severity: string }) => void;
  /** Authenticated transport for the single-alert detail read. */
  readonly session?: MonitoringSession | null;
}

const LIFECYCLE_OPTIONS = ['', 'NEW', 'ACKNOWLEDGED', 'ASSIGNED', 'INVESTIGATING', 'MONITORING_RECOVERY', 'RESOLVED', 'CLOSED'] as const;
const SEVERITY_OPTIONS = ['', 'CRITICAL', 'MAJOR', 'MINOR', 'WARNING', 'INFO'] as const;

const STATE_TITLES: Partial<Record<PageStateKind, string>> = {
  loading: 'Loading alerts',
  empty: 'No alerts',
  partial: 'Some alert rows could not be read',
  error: 'Alerts could not be loaded',
  'source-unavailable': 'Alerts unavailable',
  'permission-restricted': 'Alerts restricted',
  'session-expired': 'Session expired',
};

const humanize = (code: string): string =>
  code.toLowerCase().replace(/_/g, ' ').replace(/^./, (c) => c.toUpperCase());

const formatTime = (iso: string | null): string => {
  if (!iso) {
    return '—';
  }
  const parsed = Date.parse(iso);
  return Number.isNaN(parsed) ? iso : new Date(parsed).toLocaleString();
};

export const AlertConsole: React.FC<AlertConsoleProps> = ({
  workspace,
  model,
  onApplyFilters,
  session = null,
}) => {
  const view = useMemo(
    () => model ?? buildAlertConsoleVm({
      capabilityStatus: workspace.backendCapability,
      dataBound: false,
    }),
    [model, workspace.backendCapability],
  );
  const [stateDraft, setStateDraft] = useState(view.filters.state);
  const [severityDraft, setSeverityDraft] = useState(view.filters.severity);

  const pageKind = view.presentationState as PageStateKind;
  const visibleQuality = alertConsoleVisibleQualitySummary(view);
  const customerQuality = alertConsoleCustomerQualitySummary(view);
  const [selectedAlertId, setSelectedAlertId] = useState<string | null>(null);
  const [detail, setDetail] = useState<AlertDetailResult | 'loading' | null>(null);
  const detailHeadingRef = useRef<HTMLHeadingElement | null>(null);
  const tableRef = useRef<HTMLTableElement | null>(null);
  const closeDetail = () => {
    const returnTo = selectedAlertId;
    setSelectedAlertId(null);
    if (returnTo) {
      requestAnimationFrame(() => {
        tableRef.current
          ?.querySelector<HTMLButtonElement>(`button[data-alert-id="${CSS.escape(returnTo)}"]`)
          ?.focus();
      });
    }
  };
  const tenantId = view.tenantId;

  useEffect(() => {
    setSelectedAlertId(null);
  }, [model]);

  useEffect(() => {
    if (selectedAlertId) {
      detailHeadingRef.current?.focus();
    }
  }, [selectedAlertId]);

  useEffect(() => {
    let cancelled = false;
    if (!selectedAlertId || !session || !tenantId) {
      setDetail(null);
      return () => {
        cancelled = true;
      };
    }
    setDetail('loading');
    loadAlertDetail(session, tenantId, selectedAlertId).then((result) => {
      if (!cancelled) {
        setDetail(result);
      }
    }).catch(() => {
      if (!cancelled) {
        setDetail({ state: 'unavailable' });
      }
    });
    return () => {
      cancelled = true;
    };
  }, [selectedAlertId, session, tenantId]);

  const selectedRow = view.rows.find((row) => row.alertId === selectedAlertId) ?? null;

  return (
    <section
      className="alert-console"
      aria-labelledby="alert-console-heading"
      data-ui-code="UI-055"
      data-capability={view.capabilityStatus}
      data-freshness={view.freshness ?? 'unknown'}
      data-coverage={view.coverage ?? 'unknown'}
      data-quality-reason={view.qualityReason ?? 'none'}
      data-collection-revision={view.collectionRevision ?? 'none'}
      data-store={view.storeAvailable ? 'available' : 'unavailable'}
      data-correlation={view.correlationAvailable ? 'available' : 'unavailable'}
    >
      <header>
        <h2 id="alert-console-heading">Alert queue</h2>
        <p>{view.evidenceLabel}</p>
        <p role="status">
          {view.dataBound
            ? `Showing ${view.rows.length}${view.hasMore ? '+' : ''} alert${view.rows.length === 1 ? '' : 's'}`
              + `${view.discardedMalformedCount > 0 ? `; ${view.discardedMalformedCount} row(s) could not be read` : ''}.`
            : 'Alerts are not loaded.'}
          {' '}Severity (impact) and confidence (strength of evidence) are shown separately.
          {' '}Incident correlation is {view.correlationAvailable ? 'available' : 'not available in this release'}.
        </p>
        {customerQuality ? (
          <p className="alert-console__evidence-quality" role="status" data-testid="alert-console-customer-quality">
            {customerQuality}
          </p>
        ) : null}
        {visibleQuality ? (
          <details className="technical-details">
            <summary>Technical details</summary>
            <p data-testid="alert-console-evidence-quality">{visibleQuality}</p>
          </details>
        ) : null}
      </header>

      <ul className="alert-console__unsupported" aria-label="Not available in this release">
        {view.unsupported.map((item) => (
          <li key={item} data-capability="unavailable">{item}: not available in this release</li>
        ))}
      </ul>

      <form
        className="alert-console__filters"
        aria-label="Alert inventory filters"
        onSubmit={(event) => {
          event.preventDefault();
          onApplyFilters?.({ state: stateDraft, severity: severityDraft });
        }}
      >
        <label htmlFor="alert-lifecycle-filter">
          Lifecycle
          <select
            id="alert-lifecycle-filter"
            name="state"
            value={stateDraft}
            onChange={(event) => setStateDraft(event.target.value)}
          >
            {LIFECYCLE_OPTIONS.map((option) => (
              <option key={option || 'any'} value={option}>
                {option === '' ? 'Any lifecycle' : codeLabel(option)}
              </option>
            ))}
          </select>
        </label>
        <label htmlFor="alert-severity-filter">
          Severity
          <select
            id="alert-severity-filter"
            name="severity"
            value={severityDraft}
            onChange={(event) => setSeverityDraft(event.target.value)}
          >
            {SEVERITY_OPTIONS.map((option) => (
              <option key={option || 'any'} value={option}>
                {option === '' ? 'Any severity' : codeLabel(option)}
              </option>
            ))}
          </select>
        </label>
        <button type="submit">Apply filters</button>
        <button
          type="button"
          onClick={() => {
            setStateDraft('');
            setSeverityDraft('');
            onApplyFilters?.({ state: '', severity: '' });
          }}
        >
          Clear filters
        </button>
      </form>

      {view.presentationState !== 'normal' ? (
        <PageState
          kind={pageKind}
          title={STATE_TITLES[pageKind] ?? 'Alerts'}
          message={
            view.presentationState === 'empty'
              ? alertConsoleEmptyRowsMessage(view)
              : view.qualityReason
                ? `${view.evidenceLabel} ${qualityReasonLabel(view.qualityReason)}.`
                : view.evidenceLabel
          }
            evidence={[
              `Alert store: ${view.storeAvailable ? 'available' : 'not confirmed available'}`,
              `Rows that could not be read: ${view.discardedMalformedCount}`,
              `Data: ${freshnessLabel(view.freshness)}`,
            ]}
        />
      ) : null}

      <div className="alert-console__table-wrap" role="region" aria-label="Alert results">
        <table ref={tableRef}>
          <caption className="sr-only">Current alerts for your tenant</caption>
          <thead>
            <tr>
              <th scope="col">Alert</th>
              <th scope="col">Entity</th>
              <th scope="col">Severity</th>
              <th scope="col">Confidence</th>
              <th scope="col">State</th>
              <th scope="col">Lifecycle</th>
              <th scope="col">First fired</th>
              <th scope="col">Last evaluated</th>
              <th scope="col">Incident</th>
            </tr>
          </thead>
          <tbody>
            {view.rows.length === 0 ? (
              <tr>
                <td colSpan={9} data-testid="alert-console-empty-rows">
                  {alertConsoleEmptyRowsMessage(view)}
                </td>
              </tr>
            ) : (
              view.rows.map((row) => (
                <tr
                  key={row.alertId}
                  data-source-kind={row.sourceKind}
                  data-selected={row.alertId === selectedAlertId ? 'true' : undefined}
                >
                  <td>
                    <button
                      type="button"
                      className="alert-console__row-link"
                      data-alert-id={row.alertId}
                      onClick={() => setSelectedAlertId(row.alertId === selectedAlertId ? null : row.alertId)}
                      disabled={!session || !tenantId}
                      aria-expanded={row.alertId === selectedAlertId}
                    >
                      {row.alertKey}
                    </button>
                  </td>
                  <td title={row.entityId}>{row.entityName ?? <code>{row.entityId}</code>}</td>
                  <td data-severity={row.severity}>{humanize(row.severity)}</td>
                  <td>{humanize(row.confidence)}</td>
                  <td>{humanize(row.semanticState)}</td>
                  <td>{humanize(row.lifecycleState)}</td>
                  <td title={row.firstFiredAt ?? undefined}>{formatTime(row.firstFiredAt)}</td>
                  <td title={row.lastEvaluatedAt ?? undefined}>{formatTime(row.lastEvaluatedAt)}</td>
                  <td>{row.incidentId ?? 'Not correlated'}</td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>

      {selectedAlertId ? (
        <section className="alert-console__detail" aria-labelledby="alert-detail-heading" data-detail-state={detail === 'loading' ? 'loading' : detail?.state ?? 'none'}>
          <header className="alert-console__detail-header">
            <h3 id="alert-detail-heading" ref={detailHeadingRef} tabIndex={-1}>{selectedRow?.alertKey ?? 'Alert detail'}</h3>
            <button type="button" onClick={closeDetail}>Close</button>
          </header>
          {detail === 'loading' || detail === null ? (
            <p role="status">Loading alert detail…</p>
          ) : detail.state === 'ready' ? (
            <dl className="alert-console__detail-fields">
              <dt>Entity</dt>
              <dd>{selectedRow?.entityName ?? detail.alert.entityId}</dd>
              <dt>Severity / confidence</dt>
              <dd>{humanize(detail.alert.severity)} / {humanize(detail.alert.confidence)}</dd>
              <dt>State</dt>
              <dd>{humanize(detail.alert.semanticState)} ({humanize(detail.alert.lifecycleState)})</dd>
              <dt>Policy</dt>
              <dd>{detail.alert.policyId ?? 'Not reported'}</dd>
              <dt>Evidence reference</dt>
              <dd>{detail.alert.evidenceRef ? <code>{detail.alert.evidenceRef}</code> : 'Not reported'}</dd>
              <dt>Overlays</dt>
              <dd>{detail.alert.overlayFlags.length > 0 ? detail.alert.overlayFlags.map(humanize).join(', ') : 'None'}</dd>
              <dt>Assignee</dt>
              <dd>{detail.alert.assigneeRef ?? 'Unassigned'}</dd>
              <dt>First fired / last evaluated</dt>
              <dd>{formatTime(detail.alert.firstFiredAt)} / {formatTime(detail.alert.lastEvaluatedAt)}</dd>
              <dt>Alert ID</dt>
              <dd><code>{detail.alert.alertId}</code> (version {detail.alert.version})</dd>
            </dl>
          ) : (
            <p role="alert">
              {detail.state === 'not-found'
                ? 'This alert no longer exists.'
                : detail.state === 'unauthenticated'
                  ? 'Your session has expired. Sign in again to view this alert.'
                  : detail.state === 'forbidden'
                  ? 'Your account does not have access to this alert.'
                  : 'Alert detail could not be loaded. Try again.'}
            </p>
          )}
        </section>
      ) : null}
    </section>
  );
};
