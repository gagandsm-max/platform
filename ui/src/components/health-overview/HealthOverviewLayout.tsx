import { coverageLabel, freshnessLabel, qualityReasonLabel } from '../../platform/customer-labels';
import React, { useMemo, useState } from 'react';
import {
  ENTITY_EVIDENCE_STATUS_LABELS,
  HEALTH_OVERVIEW_STATE_LABELS,
  type HealthOverviewColumn,
  type HealthOverviewRowPlaceholder,
  type HealthOverviewVm,
} from '../../platform/health-overview';
import { PageState } from '../PageState';
import type { PageStateKind } from '../../platform/screen-state';

interface HealthOverviewLayoutProps {
  readonly model: HealthOverviewVm;
  readonly onRetry?: () => void;
  readonly onDiagnostic?: () => void;
  /** Present only when an explicit provider classifies the bound values. */
  readonly evidenceLabel?: string;
  /** Bound OP-DAF-HLT quality fields — never invent Device Down from these alone. */
  readonly qualityReason?: string;
  readonly coverage?: string;
  readonly freshness?: string;
  readonly semanticState?: string;
}

const UNBOUND_PANEL_LABELS = new Set(['Not connected', 'Unknown', 'Source unavailable']);

const toPageStateKind = (kind: HealthOverviewVm['presentationState']): PageStateKind => kind;

const cellValue = (
  column: HealthOverviewColumn,
  row: HealthOverviewRowPlaceholder,
): React.ReactNode => {
  if (column.id === 'entity' || column.id === 'host') {
    return (
      <>
        <span className="health-overview__primary">{row.primaryLabel}</span>
        <span className="health-overview__secondary">{row.secondaryLabel}</span>
      </>
    );
  }
  if (column.id === 'status') {
    return (
      <span className="health-overview__status">
        <span className="health-overview__status-text">
          {ENTITY_EVIDENCE_STATUS_LABELS[row.status]}
        </span>
        <span className="sr-only">. {row.statusExplanation}</span>
      </span>
    );
  }
  if (column.id === 'site') {
    return row.siteLabel;
  }
  if (column.id === 'lastUpdate') {
    return row.lastUpdateLabel;
  }
  return row.cells[column.id] ?? '—';
};

export const HealthOverviewLayout: React.FC<HealthOverviewLayoutProps> = ({
  model,
  onRetry,
  onDiagnostic,
  evidenceLabel,
  qualityReason,
  coverage,
  freshness,
  semanticState,
}) => {
  const stateLabel = HEALTH_OVERVIEW_STATE_LABELS[model.presentationState];
  const pageKind = toPageStateKind(model.presentationState);
  const [siteFilter, setSiteFilter] = useState<string>('all');
  const qualityVisible = Boolean(qualityReason || coverage || semanticState);

  const siteOptions = useMemo(() => {
    const values = Array.from(
      new Set(model.rows.map((row) => row.siteLabel).filter((label) => label.trim().length > 0)),
    ).sort();
    return values;
  }, [model.rows]);

  const visibleRows = useMemo(() => {
    if (siteFilter === 'all') {
      return model.rows;
    }
    return model.rows.filter((row) => row.siteLabel === siteFilter);
  }, [model.rows, siteFilter]);

  const showTable = visibleRows.length > 0;
  const clientFilterEnabled = model.dataBound && model.rows.length > 0;

  return (
    <div
      className="health-overview"
      data-ui-code={model.uiCode}
      data-workspace-id={model.workspaceId}
      data-presentation-state={model.presentationState}
      data-data-bound={model.dataBound ? 'true' : 'false'}
      data-quality-reason={qualityReason ?? undefined}
      data-coverage={coverage ?? undefined}
      data-freshness={freshness ?? undefined}
      data-semantic-state={semanticState ?? undefined}
    >
      <section
        className="health-overview__state-banner"
        aria-label={`${model.label} presentation state`}
        data-presentation-state={model.presentationState}
      >
        <span className="health-overview__state-label">{stateLabel}</span>
        <p className="health-overview__state-summary">
          View: <strong>{model.activeTab}</strong>
          <span aria-hidden="true"> · </span>
          {model.dataBound ? 'Data source connected' : 'Data source not connected'}
        </p>
        {evidenceLabel ? <p data-evidence-label="true">{evidenceLabel}</p> : null}
        {qualityVisible ? (
          <>
            <p data-testid="health-overview-customer-quality">
              Evidence coverage: {coverageLabel(coverage)}. Data: {freshnessLabel(freshness)}.
              {qualityReason ? ` ${qualityReasonLabel(qualityReason)}.` : ''} No data and unavailable alert evidence
              are never shown as a device being down.
            </p>
            <details className="technical-details">
              <summary>Technical details</summary>
              <p data-testid="health-overview-evidence-quality">
                Evidence quality reason: {qualityReason ?? 'UNSPECIFIED'}
                ; coverage {coverage ?? 'UNSPECIFIED'}
                ; freshness {freshness ?? 'UNSPECIFIED'}
                ; semantic state {semanticState ?? 'UNSPECIFIED'}
              </p>
            </details>
          </>
        ) : null}
      </section>

      <PageState
        kind={pageKind}
        title={model.stateCopy.title}
        message={model.stateCopy.explanation}
        context={model.stateCopy.nextAction}
        evidence={model.stateCopy.evidence}
        // Do not invent handlers; only expose controls when callers supply them.
        actionLabel={onRetry && model.stateCopy.retryAvailable ? 'Retry' : undefined}
        onAction={onRetry && model.stateCopy.retryAvailable ? onRetry : undefined}
        diagnosticLabel={
          onDiagnostic && model.stateCopy.diagnosticAvailable
            ? 'Open platform diagnostics'
            : undefined
        }
        onDiagnostic={
          onDiagnostic && model.stateCopy.diagnosticAvailable ? onDiagnostic : undefined
        }
      />

      <section className="health-overview__panels" aria-label={`${model.domain} health summary panels`}>
        {model.panels.map((panel) => {
          const isPlaceholder = UNBOUND_PANEL_LABELS.has(panel.valueLabel);
          return (
            <article key={panel.id} className="health-overview__panel surface-card">
              <h3>{panel.title}</h3>
              <p
                className="health-overview__panel-value"
                data-placeholder={isPlaceholder ? 'true' : 'false'}
                data-panel-id={panel.id}
              >
                {panel.valueLabel}
              </p>
              <p className="health-overview__panel-purpose">{panel.purpose}</p>
              <p className="health-overview__panel-note">{panel.evidenceNote}</p>
            </article>
          );
        })}
      </section>

      <section className="health-overview__table-region" aria-label={`${model.label} entity table`}>
        <div className="health-overview__table-header">
          <h3>{model.domain === 'Network' ? 'Network entities' : 'Infrastructure hosts'}</h3>
          <p>
            Up to 50 entities are loaded at a time so large estates stay responsive.
          </p>
          {clientFilterEnabled ? (
            <label className="health-overview__client-filter">
              Site (client-side presentation filter)
              <select
                value={siteFilter}
                onChange={(event) => setSiteFilter(event.target.value)}
                data-filter-kind="client-presentation"
                aria-description="Filters already-bound rows in the browser. This is not a live server query."
              >
                <option value="all">All sites</option>
                {siteOptions.map((site) => (
                  <option key={site} value={site}>
                    {site}
                  </option>
                ))}
              </select>
            </label>
          ) : null}
        </div>

        <div
          className="health-overview__table-scroll"
          role="region"
          tabIndex={0}
          aria-label="Scrollable health table"
        >
          <table className="health-overview__table">
            <caption className="sr-only">
              {model.dataBound
                ? `${model.label} estate grid for ${model.activeTab} from the authorized health summary and grid reads.`
                : `${model.label} columns for ${model.activeTab}. Values are placeholders until a Core read API is bound.`}
            </caption>
            <thead>
              <tr>
                {model.columns.map((column) => (
                  <th key={column.id} scope="col" title={column.description}>
                    {column.label}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {showTable ? (
                visibleRows.map((row) => (
                  <tr key={row.id} data-evidence-status={row.status}>
                    {model.columns.map((column) => (
                      <td key={column.id}>{cellValue(column, row)}</td>
                    ))}
                  </tr>
                ))
              ) : (
                <tr>
                  <td colSpan={model.columns.length}>
                    <div className="health-overview__empty-rows" role="status">
                      No entities are reported for this scope. This is not a healthy-zero estate.
                    </div>
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </section>

      <section
        className="health-overview__safeguards notice notice--info"
        aria-label="How to read this view"
        data-safeguard-count={model.safeguardingNotes.length}
      >
        <strong>How to read this view</strong>
        <ul>
          <li>Missing monitoring evidence or an unavailable collector is never shown as device or host down.</li>
          <li>Severity (impact) and confidence (strength of evidence) are shown separately.</li>
          <li>Evidence labelled as a controlled fixture is not live customer telemetry.</li>
        </ul>
      </section>
    </div>
  );
};
