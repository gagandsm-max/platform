import React, { useMemo, useState } from 'react';
import type { WorkspaceDefinition } from '../../platform/navigation';
import type { AlertConsoleVm } from '../../platform/alert-console-vm';
import {
  alertConsoleEmptyRowsMessage,
  alertConsoleVisibleQualitySummary,
  buildAlertConsoleVm,
} from '../../platform/alert-console-vm';
import { PageState } from '../PageState';
import type { PageStateKind } from '../../platform/screen-state';

interface AlertConsoleProps {
  readonly workspace: WorkspaceDefinition;
  readonly model?: AlertConsoleVm | null;
  readonly onApplyFilters?: (filters: { state: string; severity: string }) => void;
}

const LIFECYCLE_OPTIONS = ['', 'NEW', 'ACKNOWLEDGED', 'ASSIGNED', 'INVESTIGATING', 'MONITORING_RECOVERY', 'RESOLVED', 'CLOSED'] as const;
const SEVERITY_OPTIONS = ['', 'CRITICAL', 'MAJOR', 'MINOR', 'WARNING', 'INFO'] as const;

export const AlertConsole: React.FC<AlertConsoleProps> = ({
  workspace,
  model,
  onApplyFilters,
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
          Severity and confidence are separate dimensions. Unavailable store is not an authoritative empty queue.
          {view.authoritativeEmpty
            ? ' Authoritative empty result from available alert_current.'
            : ` Shown rows ${view.rows.length}; discarded malformed ${view.discardedMalformedCount}; store ${view.storeAvailable ? 'available' : 'unavailable'}.`}
          {' '}Source alerts are distinct from correlated incidents
          (correlation {view.correlationAvailable ? 'available' : 'unavailable'}).
          {view.bindingOnly ? ' Registry integration is binding-only pending live qualification.' : ''}
        </p>
        {visibleQuality ? (
          <p
            className="alert-console__evidence-quality"
            role="status"
            data-testid="alert-console-evidence-quality"
          >
            {visibleQuality}
          </p>
        ) : null}
      </header>

      <ul className="alert-console__unsupported" aria-label="Unavailable alert capabilities">
        {view.unsupported.map((item) => (
          <li key={item} data-capability="unavailable">{item}: unavailable</li>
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
                {option === '' ? 'Any lifecycle' : option}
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
                {option === '' ? 'Any severity' : option}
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
          title="Alert Console"
          message={
            view.qualityReason
              ? `Alert list quality reason: ${view.qualityReason}.`
              : `Authoritative data state is ${view.presentationState}.`
          }
            evidence={[
              `Capability: ${view.capabilityStatus} (binding-only=${view.bindingOnly})`,
              `Store available: ${view.storeAvailable}`,
              `Authoritative empty: ${view.authoritativeEmpty}`,
              `Discarded malformed rows: ${view.discardedMalformedCount}`,
              `Correlation available: ${view.correlationAvailable}`,
              `Source-event store available: ${view.sourceEventStoreAvailable}`,
              view.freshness ? `Freshness: ${view.freshness}` : 'Freshness: unknown',
            ]}
        />
      ) : null}

      <div className="alert-console__table-wrap" role="region" aria-label="Alert results">
        <table>
          <caption className="sr-only">Tenant-scoped alert current rows</caption>
          <thead>
            <tr>
              <th scope="col">Alert</th>
              <th scope="col">Severity</th>
              <th scope="col">Confidence</th>
              <th scope="col">Lifecycle</th>
              <th scope="col">Semantic</th>
              <th scope="col">First fired</th>
              <th scope="col">Last evaluated</th>
              <th scope="col">Incident link</th>
              <th scope="col">Source kind</th>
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
                <tr key={row.alertId}>
                  <td>
                    <span>{row.alertKey}</span>
                    <code>{row.alertId}</code>
                  </td>
                  <td>{row.severity}</td>
                  <td>{row.confidence}</td>
                  <td>{row.lifecycleState}</td>
                  <td>{row.semanticState}</td>
                  <td>{row.firstFiredAt ?? '—'}</td>
                  <td>{row.lastEvaluatedAt ?? '—'}</td>
                  <td>{row.incidentId ?? 'none (source alert)'}</td>
                  <td>{row.sourceKind}</td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
    </section>
  );
};
