import { codeLabel, freshnessLabel, qualityReasonLabel } from '../../platform/customer-labels';
import React, { useEffect, useMemo, useRef, useState } from 'react';
import type { WorkspaceDefinition } from '../../platform/navigation';
import type { AlertConsoleVm } from '../../platform/alert-console-vm';
import {
  alertConsoleEmptyRowsMessage,
  alertConsoleFiltersForTab,
  alertConsoleTabPinsLifecycle,
  alertConsoleVisibleQualitySummary,
  alertConsoleCustomerQualitySummary,
  buildAlertConsoleVm,
} from '../../platform/alert-console-vm';
import { loadAlertDetail, type AlertDetailResult } from '../../platform/alert-console-live-client';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import { PageState } from '../PageState';
import type { PageStateKind } from '../../platform/screen-state';
import { AlertOperationsPanel } from './AlertOperationsPanel';
import { BULK_MAX, bulkAlertAction, type AlertRecord, type BulkItemResult } from '../../platform/alert-operations-client';
import { operationFailureCopy, overlayLabel } from '../../platform/alert-operations-vm';
import { OutcomeNotice } from '../provisioning/ProvisioningStatus';

interface AlertConsoleProps {
  readonly workspace: WorkspaceDefinition;
  readonly model?: AlertConsoleVm | null;
  /** True while WorkspaceHost is fetching a new list for the active tab/filters (FEA4-R1). */
  readonly listPending?: boolean;
  /** Active workspace tab — drives lifecycle/overlay list filters via host. */
  readonly activeTab?: string;
  readonly onApplyFilters?: (filters: { state: string; severity: string; overlay?: string }) => void;
  /** Re-read the alert list with the current filters. */
  readonly onReload?: () => void;
  /** Authenticated transport for the single-alert detail read. */
  readonly session?: MonitoringSession | null;
}

type RowPatch = Pick<AlertRecord, 'lifecycleState' | 'assigneeRef' | 'overlayFlags' | 'version'>;
type BulkOutcome =
  | { readonly kind: 'results'; readonly items: readonly (BulkItemResult & { readonly alertKey: string })[] }
  | { readonly kind: 'failed'; readonly title: string; readonly message: string; readonly technical: string };

const BULK_ERROR_COPY: Readonly<Record<string, string>> = {
  STALE_VERSION: 'not applied: it changed after the list was loaded',
  ALERT_CLOSED: 'not applied: the alert is closed',
  ALERT_NOT_FOUND: 'not applied: the alert no longer exists',
  VALIDATION_FAILED: 'not applied: the Core rejected the request',
};

const bulkItemText = (item: BulkItemResult): string => {
  if (item.result === 'APPLIED') {
    return item.noChange ? 'already acknowledged — no change' : `acknowledged (version ${item.version})`;
  }
  return item.errorCode && BULK_ERROR_COPY[item.errorCode] ? BULK_ERROR_COPY[item.errorCode] : 'not applied';
};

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
  listPending = false,
  activeTab = 'All',
  onApplyFilters,
  onReload,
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
  // FEA497-R1: pin from activeTab at action time — never from a stale async alertModel.
  const tabContract = alertConsoleFiltersForTab(activeTab);
  const lifecyclePinned = alertConsoleTabPinsLifecycle(activeTab);
  const pinnedLifecycleState = lifecyclePinned ? tabContract.state : stateDraft;
  const tabOverlay = tabContract.overlay;

  useEffect(() => {
    setStateDraft(lifecyclePinned ? tabContract.state : view.filters.state);
    setSeverityDraft(view.filters.severity);
  }, [view.filters.state, view.filters.severity, activeTab, lifecyclePinned, tabContract.state]);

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
  const [detailKey, setDetailKey] = useState(0);
  const [patches, setPatches] = useState<ReadonlyMap<string, RowPatch>>(new Map());
  const [checked, setChecked] = useState<ReadonlySet<string>>(new Set());
  const [bulkBusy, setBulkBusy] = useState(false);
  const [bulkOutcome, setBulkOutcome] = useState<BulkOutcome | null>(null);
  const bulkOutcomeRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    setSelectedAlertId(null);
    setPatches(new Map());
    setChecked(new Set());
  }, [model]);

  useEffect(() => {
    if (!listPending) return;
    // FEA4-R1: drop selection while a new list is in flight. Keep bulkOutcome until dismiss —
    // onReload after bulk ack must not erase the applied/failed report.
    setSelectedAlertId(null);
    setChecked(new Set());
  }, [listPending]);

  useEffect(() => {
    if (!bulkOutcome) return undefined;
    // Double rAF: commit paints OutcomeNotice, then focus after layout. A sync focus
    // on the same tick can miss the ref under suite load (alerts-ops bulk failure path).
    let inner = 0;
    const outer = requestAnimationFrame(() => {
      inner = requestAnimationFrame(() => {
        bulkOutcomeRef.current?.focus();
      });
    });
    return () => {
      cancelAnimationFrame(outer);
      cancelAnimationFrame(inner);
    };
  }, [bulkOutcome]);

  const rows = useMemo(() => view.rows.map((row) => {
    const patch = patches.get(row.alertId);
    return patch ? { ...row, ...patch } : row;
  }), [view.rows, patches]);

  const applyServerState = (record: AlertRecord) => {
    const patch: RowPatch = {
      lifecycleState: record.lifecycleState,
      assigneeRef: record.assigneeRef,
      overlayFlags: record.overlayFlags,
      version: record.version,
    };
    setPatches((current) => new Map(current).set(record.alertId, patch));
    setDetail((current) => (current && current !== 'loading' && current.state === 'ready' && current.alert.alertId === record.alertId
      ? { state: 'ready', alert: { ...current.alert, ...patch, semanticState: record.semanticState, severity: record.severity, confidence: record.confidence } }
      : current));
  };

  const bulkAcknowledge = async () => {
    if (!session || !tenantId) return;
    const targets = rows.filter((row) => checked.has(row.alertId)).map((row) => ({ alertId: row.alertId, expectedVersion: row.version }));
    const keys = new Map(rows.map((row) => [row.alertId.toLowerCase(), row.alertKey]));
    setBulkBusy(true);
    setBulkOutcome(null);
    const result = await bulkAlertAction(session, tenantId, 'ACKNOWLEDGE', targets);
    setBulkBusy(false);
    if (result.state === 'ok') {
      setBulkOutcome({ kind: 'results', items: result.value.map((item) => ({ ...item, alertKey: keys.get(item.alertId.toLowerCase()) ?? item.alertId })) });
      onReload?.();
      return;
    }
    const copy = operationFailureCopy(result.failure, 'bulk-acknowledge');
    setBulkOutcome({ kind: 'failed', title: copy.title, message: copy.message, technical: copy.technical });
    if (copy.reload) onReload?.();
  };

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
    // A reload of the open alert keeps its panel (and any outcome) mounted until the new read lands.
    setDetail((current) => (current && current !== 'loading' && current.state === 'ready' && current.alert.alertId === selectedAlertId
      ? current
      : 'loading'));
    loadAlertDetail(session, tenantId, selectedAlertId).then((result) => {
      if (!cancelled) {
        setDetail(result);
        if (result.state === 'ready') {
          const { lifecycleState, assigneeRef, overlayFlags, version } = result.alert;
          setPatches((current) => new Map(current).set(result.alert.alertId, {
            lifecycleState: lifecycleState as RowPatch['lifecycleState'], assigneeRef, overlayFlags, version,
          }));
        }
      }
    }).catch(() => {
      if (!cancelled) {
        setDetail({ state: 'unavailable' });
      }
    });
    return () => {
      cancelled = true;
    };
  }, [selectedAlertId, session, tenantId, detailKey]);

  const selectedRow = rows.find((row) => row.alertId === selectedAlertId) ?? null;
  const canOperate = Boolean(session && tenantId) && !listPending;
  const checkedCount = rows.filter((row) => checked.has(row.alertId)).length;
  const toggleChecked = (alertId: string) => setChecked((current) => {
    const next = new Set(current);
    if (next.has(alertId)) next.delete(alertId); else next.add(alertId);
    return next;
  });

  return (
    <section
      className="alert-console"
      aria-labelledby="alert-console-heading"
      data-ui-code="UI-055"
      data-capability={view.capabilityStatus}
      data-list-pending={listPending ? 'true' : 'false'}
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
          {listPending
            ? 'Loading alerts for the selected tab and filters. Previous results are not shown while the list updates.'
            : view.dataBound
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
          onApplyFilters?.({
            state: pinnedLifecycleState,
            severity: severityDraft,
            overlay: tabOverlay,
          });
        }}
      >
        <label htmlFor="alert-lifecycle-filter">
          Lifecycle
          <select
            id="alert-lifecycle-filter"
            name="state"
            value={lifecyclePinned ? tabContract.state : stateDraft}
            onChange={(event) => setStateDraft(event.target.value)}
            disabled={lifecyclePinned}
            aria-description={
              lifecyclePinned
                ? 'Lifecycle is pinned by the active Alert Console tab and cannot be cleared here.'
                : undefined
            }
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
        {tabOverlay ? (
          <p className="alert-console__hint" data-testid="alert-console-tab-overlay">
            Tab filter: overlay <code>{tabOverlay}</code> (exact Core list filter).
          </p>
        ) : null}
        {lifecyclePinned && tabContract.state ? (
          <p className="alert-console__hint" data-testid="alert-console-tab-lifecycle">
            Tab filter: lifecycle <code>{tabContract.state}</code> (exact Core list filter).
          </p>
        ) : null}
        <button type="submit">Apply filters</button>
        <button
          type="button"
          data-testid="alert-console-clear-severity"
          onClick={() => {
            setSeverityDraft('');
            onApplyFilters?.({
              state: pinnedLifecycleState,
              severity: '',
              overlay: tabOverlay,
            });
          }}
        >
          Clear severity
        </button>
      </form>

      {listPending ? (
        <PageState
          kind="loading"
          title="Loading alerts"
          message="Waiting for the alert list that matches the selected tab and filters. No prior-tab rows are actionable during this update."
        />
      ) : view.presentationState !== 'normal' ? (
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

      {canOperate && !listPending && rows.length > 0 ? (
        <div className="alert-console__bulk provisioning__actions" role="group" aria-label="Bulk alert actions">
          <button type="button" disabled={bulkBusy || checkedCount === 0 || checkedCount > BULK_MAX} onClick={bulkAcknowledge}>
            {bulkBusy ? 'Acknowledging…' : `Acknowledge selected (${checkedCount})`}
          </button>
          {checkedCount > 0 ? (
            <button type="button" disabled={bulkBusy} onClick={() => setChecked(new Set())}>Clear selection</button>
          ) : null}
        </div>
      ) : null}

      {bulkOutcome?.kind === 'failed' ? (
        <OutcomeNotice ref={bulkOutcomeRef} tone="error" title={bulkOutcome.title}
          message={`${bulkOutcome.message} No selected alert was acknowledged.`}
          technical={bulkOutcome.technical} testId="alert-bulk-outcome" />
      ) : bulkOutcome?.kind === 'results' ? (
        <div ref={bulkOutcomeRef} tabIndex={-1} data-testid="alert-bulk-outcome"
          className={`provisioning__outcome provisioning__outcome--${bulkOutcome.items.every((i) => i.result === 'APPLIED') ? 'success' : 'error'}`}>
          <strong>
            {`Bulk acknowledge: ${bulkOutcome.items.filter((i) => i.result === 'APPLIED').length} applied, `
              + `${bulkOutcome.items.filter((i) => i.result === 'FAILED').length} not applied`}
          </strong>
          <ul>
            {bulkOutcome.items.map((item) => (
              <li key={item.alertId} data-bulk-result={item.result}>{item.alertKey}: {bulkItemText(item)}</li>
            ))}
          </ul>
          <button type="button" className="button button--secondary" onClick={() => setBulkOutcome(null)}>Dismiss</button>
        </div>
      ) : null}

      <div className="alert-console__table-wrap provisioning__table-scroll" role="region" aria-label="Alert results" tabIndex={0}>
        <table ref={tableRef}>
          <caption className="sr-only">Current alerts for your tenant</caption>
          <thead>
            <tr>
              {canOperate ? <th scope="col"><span className="sr-only">Select</span></th> : null}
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
            {listPending || rows.length === 0 ? (
              <tr>
                <td colSpan={canOperate ? 10 : 9} data-testid={listPending ? 'alert-console-list-pending' : 'alert-console-empty-rows'}>
                  {listPending
                    ? 'Loading alerts for the selected filters…'
                    : alertConsoleEmptyRowsMessage(view)}
                </td>
              </tr>
            ) : (
              rows.map((row) => (
                <tr
                  key={row.alertId}
                  data-source-kind={row.sourceKind}
                  data-selected={row.alertId === selectedAlertId ? 'true' : undefined}
                >
                  {canOperate ? (
                    <td>
                      <input type="checkbox" className="alert-console__select" data-select-alert={row.alertId}
                        aria-label={`Select ${row.alertKey}`} checked={checked.has(row.alertId)}
                        disabled={bulkBusy} onChange={() => toggleChecked(row.alertId)} />
                    </td>
                  ) : null}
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
                  <td data-lifecycle={row.lifecycleState}>
                    {humanize(row.lifecycleState)}
                    {(row.overlayFlags ?? []).includes('MUTED') ? <span className="alert-console__overlay"> · {overlayLabel('MUTED')}</span> : null}
                  </td>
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
            <>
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
              <dd data-testid="alert-detail-overlays">{detail.alert.overlayFlags.length > 0 ? detail.alert.overlayFlags.map(overlayLabel).join(', ') : 'None'}</dd>
              <dt>Assignee</dt>
              <dd>{detail.alert.assigneeRef ?? 'Unassigned'}</dd>
              <dt>First fired / last evaluated</dt>
              <dd>{formatTime(detail.alert.firstFiredAt)} / {formatTime(detail.alert.lastEvaluatedAt)}</dd>
              <dt>Alert ID</dt>
              <dd><code>{detail.alert.alertId}</code> (version {detail.alert.version})</dd>
            </dl>
            {session && tenantId ? (
              <AlertOperationsPanel
                session={session}
                tenantId={tenantId}
                alert={detail.alert}
                onUpdated={applyServerState}
                onReload={() => setDetailKey((key) => key + 1)}
              />
            ) : null}
            </>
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
