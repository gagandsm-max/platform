import { codeLabel, freshnessLabel } from '../../platform/customer-labels';
import React, { useEffect, useMemo, useState } from 'react';
import {
  METRIC_SELECTOR_OPTIONS,
  metricDisplayLabel,
  metricIdForOption,
  metricOptionIndexFor,
} from '../../platform/metric-observations';
import { MonitoringSession } from '../../platform/entity-monitoring';
import { buildMetricChart, seriesKeyOf } from '../../platform/metric-chart';
import {
  EntityMonitoringController,
  EntityMonitoringView,
} from '../../platform/entity-monitoring-state';
import { listSites, type SiteRecord } from '../../platform/sites-client';
import { IcmpTypedEvidencePanel } from './IcmpTypedEvidencePanel';

interface EntityMonitoringWorkflowProps {
  session: MonitoringSession;
}

const LIFECYCLE_OPTIONS = ['', 'DISCOVERED', 'ACTIVE', 'QUIESCED', 'RETIRED'] as const;

export const EntityMonitoringWorkflow: React.FC<EntityMonitoringWorkflowProps> = ({ session }) => {
  const controller = useMemo(() => new EntityMonitoringController(), []);
  const [view, setView] = useState<EntityMonitoringView>(() => controller.getView());
  const [searchDraft, setSearchDraft] = useState('');
  const [lifecycleDraft, setLifecycleDraft] = useState('');
  const [siteDraft, setSiteDraft] = useState('');
  const [sites, setSites] = useState<readonly SiteRecord[] | null>(null);
  const [sitesLoad, setSitesLoad] = useState<'idle' | 'loading' | 'ready' | 'unavailable'>('idle');
  const [optionIndex, setOptionIndex] = useState(0);
  const [instanceDraft, setInstanceDraft] = useState('1');
  const [instanceError, setInstanceError] = useState<string | null>(null);
  const [seriesKey, setSeriesKey] = useState<string | null>(null);

  useEffect(() => {
    const unsubscribe = controller.subscribe(setView);
    return () => {
      unsubscribe();
      controller.dispose();
    };
  }, [controller]);

  useEffect(() => {
    controller.setSession(session);
  }, [controller, session]);

  useEffect(() => {
    setSearchDraft(view.entityFilters.q ?? '');
    setLifecycleDraft(view.entityFilters.lifecycleState ?? '');
    setSiteDraft(view.entityFilters.siteId ?? '');
  }, [view.entityFilters.q, view.entityFilters.lifecycleState, view.entityFilters.siteId]);

  useEffect(() => {
    if (!view.selectedTenantId) {
      setSites(null);
      setSitesLoad('idle');
      return undefined;
    }
    const abort = new AbortController();
    setSitesLoad('loading');
    setSites(null);
    void listSites(session, view.selectedTenantId, { page: 1, limit: 50 }, abort.signal).then((next) => {
      if (abort.signal.aborted) return;
      if (next.kind === 'ok') {
        setSites(next.page.items);
        setSitesLoad('ready');
        return;
      }
      setSites(null);
      setSiteDraft('');
      setSitesLoad('unavailable');
    });
    return () => abort.abort();
  }, [session, view.selectedTenantId]);

  const applyMetric = (index: number, instance: string) => {
    const option = METRIC_SELECTOR_OPTIONS[index];
    setOptionIndex(index);
    setInstanceDraft(instance);
    try {
      controller.setDraft({ metricId: metricIdForOption(option, instance), valueKind: option.valueKind });
      setInstanceError(null);
    } catch {
      setInstanceError('Interface index must be a positive whole number.');
    }
  };

  const applyRange = (minutes: number) => {
    const to = new Date();
    const from = new Date(to.getTime() - minutes * 60_000);
    controller.setDraft({ from: from.toISOString(), to: to.toISOString() });
  };

  const draftIndex = metricOptionIndexFor(view.draft.metricId, view.draft.valueKind);
  const effectiveIndex = instanceError || draftIndex < 0 ? optionIndex : draftIndex;
  const selectedOption = METRIC_SELECTOR_OPTIONS[effectiveIndex];

  useEffect(() => {
    setSeriesKey(null);
  }, [view.observation]);

  const chartSize = { width: 640, height: 160 };
  const chartState = useMemo(() => {
    if (!view.observation) {
      return null;
    }
    const { observations, valueKind, metricId } = view.observation;
    const keys = [...new Set(observations.map(seriesKeyOf))].sort();
    const activeSeries = keys.length > 1
      ? (seriesKey !== null && keys.includes(seriesKey) ? seriesKey : keys[0])
      : null;
    const chart = buildMetricChart(observations, valueKind, chartSize, activeSeries ?? undefined);
    return {
      label: metricDisplayLabel(metricId, valueKind),
      keys: keys.length > 1 ? keys : [],
      activeSeries,
      chart: chart.kind === 'multi-series' ? null : chart,
    };
    // chartSize is a constant literal
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [view.observation, seriesKey]);
  const chart = chartState?.chart ?? null;

  const applyFilters = (event: React.FormEvent) => {
    event.preventDefault();
    controller.setEntityFilters({
      q: searchDraft.trim() || undefined,
      lifecycleState: lifecycleDraft || undefined,
      siteId: siteDraft.trim() || undefined,
    });
  };

  return (
    <section
      className="entity-monitoring"
      aria-labelledby="entity-monitoring-heading"
      data-phase={view.phase}
      data-evidence={view.evidenceClass ?? 'none'}
      data-live={view.liveIntegration}
      data-freshness={view.dataFreshnessState}
      data-last-request={view.lastRequestPath ?? undefined}
    >
      <header className="entity-monitoring__header">
        <h2 id="entity-monitoring-heading">Inventory and telemetry</h2>
        <p>{view.evidenceLabel}</p>
      </header>

      <ul className="entity-monitoring__unsupported" aria-label="Not provided by this view">
        {view.unsupported.map((item) => (
          <li key={item} data-capability="unavailable">{item}: not provided by this view</li>
        ))}
      </ul>

      {view.phase === 'loading' ? (
        <p role="status" data-state="loading">Loading {view.loadingTarget ?? 'workflow'}.</p>
      ) : null}
      {view.phase === 'empty' ? (
        <p role="status" data-state="empty">{view.errorMessage ?? 'Nothing to show.'}</p>
      ) : null}
      {view.phase === 'error' ? (
        <p role="alert" data-error-code={view.errorCode ?? 'error'}>{view.errorMessage}</p>
      ) : null}

      <fieldset>
        <legend>Authorized tenants</legend>
        {view.tenants && view.tenants.items.length > 0 ? (
          <ul>
            {view.tenants.items.map((tenant) => (
              <li key={tenant.tenantId}>
                <button
                  type="button"
                  aria-pressed={view.selectedTenantId === tenant.tenantId}
                  onClick={() => controller.selectTenant(tenant.tenantId)}
                >
                  {tenant.name}
                </button>
                <code>{tenant.tenantId}</code>
              </li>
            ))}
          </ul>
        ) : (
          <p>No tenants are displayed.</p>
        )}
      </fieldset>

      <fieldset>
        <legend>Entities</legend>
        <form className="entity-monitoring__filters" onSubmit={applyFilters} aria-label="Entity inventory filters">
          <label htmlFor="entity-search-q">
            Search display name
            <input
              id="entity-search-q"
              name="q"
              type="search"
              value={searchDraft}
              maxLength={128}
              autoComplete="off"
              disabled={!view.selectedTenantId}
              onChange={(event) => setSearchDraft(event.target.value)}
            />
          </label>
          <label htmlFor="entity-lifecycle-filter">
            Lifecycle
            <select
              id="entity-lifecycle-filter"
              name="lifecycleState"
              value={lifecycleDraft}
              disabled={!view.selectedTenantId}
              onChange={(event) => setLifecycleDraft(event.target.value)}
            >
              {LIFECYCLE_OPTIONS.map((option) => (
                <option key={option || 'any'} value={option}>
                  {option === '' ? 'Any lifecycle' : option}
                </option>
              ))}
            </select>
          </label>
          <label htmlFor="entity-site-filter">
            Site
            <select
              id="entity-site-filter"
              name="siteId"
              value={siteDraft}
              disabled={!view.selectedTenantId || sitesLoad === 'loading' || sitesLoad === 'unavailable'}
              data-testid="entity-site-filter"
              aria-describedby={sitesLoad === 'unavailable' ? 'entity-site-filter-unavailable' : undefined}
              onChange={(event) => setSiteDraft(event.target.value)}
            >
              <option value="">
                {sitesLoad === 'loading'
                  ? 'Loading sites…'
                  : sitesLoad === 'unavailable'
                    ? 'Sites unavailable'
                    : 'Any site'}
              </option>
              {(sites ?? []).map((site) => (
                <option key={site.siteId} value={site.siteId}>{site.name}</option>
              ))}
            </select>
          </label>
          {sitesLoad === 'unavailable' ? (
            <p
              id="entity-site-filter-unavailable"
              role="status"
              data-testid="entity-site-filter-unavailable"
            >
              Site catalogue could not be loaded for this tenant. Inventory still lists entities;
              site filtering is not offered until the catalogue read succeeds. No site list is invented.
            </p>
          ) : null}
          <button type="submit" disabled={!view.selectedTenantId}>Apply filters</button>
          <button
            type="button"
            disabled={!view.selectedTenantId}
            onClick={() => {
              setSearchDraft('');
              setLifecycleDraft('');
              setSiteDraft('');
              controller.setEntityFilters({});
            }}
          >
            Clear filters
          </button>
        </form>
        <p aria-live="polite">
          Page {view.entities?.page ?? view.entityPage}
          {view.entities ? ` of window ${view.entities.limit}, total ${view.entities.total}` : ''}
          {view.entities?.hasMore ? ', more pages exist' : ''}
        </p>
        <div role="group" aria-label="Entity inventory pagination">
          <button
            type="button"
            onClick={() => controller.setEntityPage(Math.max(1, view.entityPage - 1))}
            disabled={!view.selectedTenantId || view.entityPage <= 1}
          >
            Previous entities
          </button>
          <button
            type="button"
            onClick={() => controller.setEntityPage(view.entityPage + 1)}
            disabled={!view.selectedTenantId || view.entities?.hasMore !== true}
          >
            Next entities
          </button>
        </div>
        {view.entities && view.entities.items.length > 0 ? (
          <ul>
            {view.entities.items.map((entity) => (
              <li key={entity.entityId}>
                <button
                  type="button"
                  aria-pressed={view.selectedEntityId === entity.entityId}
                  onClick={() => controller.selectEntity(entity.entityId)}
                >
                  {entity.displayName}
                </button>
                <code>{entity.entityId}</code>
                <span data-lifecycle={entity.lifecycleState}>{codeLabel(entity.lifecycleState)}</span>
              </li>
            ))}
          </ul>
        ) : (
          <p>No entities are displayed for the current page.</p>
        )}
        {view.entityDetail ? (
          <dl>
            <div>
              <dt>Selected entity</dt>
              <dd><code>{view.entityDetail.entityId}</code></dd>
            </div>
            <div>
              <dt>Type</dt>
              <dd>{view.entityDetail.entityType}</dd>
            </div>
            <div>
              <dt>Lifecycle</dt>
              <dd>{codeLabel(view.entityDetail.lifecycleState)}</dd>
            </div>
            <div>
              <dt>Site</dt>
              <dd>{view.entityDetail.siteId ?? 'Not supplied'}</dd>
            </div>
            <div>
              <dt>Criticality</dt>
              <dd>{view.entityDetail.criticality ?? 'Not supplied'}</dd>
            </div>
          </dl>
        ) : null}
      </fieldset>

      <form
        onSubmit={(event) => {
          event.preventDefault();
          controller.executeQuery();
        }}
      >
        <fieldset>
          <legend>Metric query</legend>
          <label htmlFor="entity-metric-selector">
            Metric
            <select
              id="entity-metric-selector"
              value={effectiveIndex}
              onChange={(event) => applyMetric(Number(event.target.value), instanceDraft)}
            >
              {METRIC_SELECTOR_OPTIONS.map((option, index) => (
                <option key={option.metricId} value={index}>{option.label}</option>
              ))}
            </select>
          </label>
          {selectedOption.requiresInstance ? (
            <label htmlFor="entity-metric-instance">
              Interface index
              <input
                id="entity-metric-instance"
                type="text"
                inputMode="numeric"
                value={instanceDraft}
                aria-invalid={instanceError ? true : undefined}
                aria-describedby={instanceError ? 'entity-metric-instance-error' : undefined}
                onChange={(event) => applyMetric(optionIndex, event.target.value)}
              />
              {instanceError ? <span id="entity-metric-instance-error" role="alert">{instanceError}</span> : null}
            </label>
          ) : null}
          <div role="group" aria-label="Quick time range" className="entity-monitoring__ranges">
            <button type="button" onClick={() => applyRange(15)}>Last 15 min</button>
            <button type="button" onClick={() => applyRange(60)}>Last hour</button>
            <button type="button" onClick={() => applyRange(24 * 60)}>Last 24 h</button>
          </div>
          <label htmlFor="entity-metric-from">
            From
            <input
              id="entity-metric-from"
              type="text"
              value={view.draft.from}
              onChange={(event) => controller.setDraft({ from: event.target.value })}
            />
          </label>
          <label htmlFor="entity-metric-to">
            To
            <input
              id="entity-metric-to"
              type="text"
              value={view.draft.to}
              onChange={(event) => controller.setDraft({ to: event.target.value })}
            />
          </label>
          <label htmlFor="entity-metric-limit">
            Limit
            <input
              id="entity-metric-limit"
              type="number"
              min={1}
              max={500}
              value={view.draft.limit}
              onChange={(event) => controller.setDraft({ limit: Number(event.target.value) })}
            />
          </label>
          <button type="submit" disabled={instanceError != null}>Show telemetry</button>
          <button type="button" onClick={() => controller.retry()} disabled={!view.retryAvailable}>
            Retry
          </button>
        </fieldset>
      </form>

      {view.truncated ? (
        <p data-truncated="true" data-state="partial" role="status">
          Results truncated. Returned rows are limited; the limit remains visible ({view.observation?.returned ?? view.observationRows.length} of limit {view.draft.limit}). Truncation is partial evidence, not device down.
        </p>
      ) : null}
      {view.observation ? (
        <p data-freshness={view.dataFreshnessState} role="status">
          Measurements: {codeLabel(view.observationState)}. Data: {freshnessLabel(view.freshness)}. How recent the data is says
          nothing about whether the device is reachable, and is never read as down.
        </p>
      ) : null}
      {chartState && chartState.keys.length > 0 ? (
        <label htmlFor="entity-metric-series">
          Series ({chartState.keys.length} reported; one is charted at a time)
          <select
            id="entity-metric-series"
            value={chartState.activeSeries ?? ''}
            onChange={(event) => setSeriesKey(event.target.value)}
          >
            {chartState.keys.map((key) => (
              <option key={key} value={key}>{key.replace(/=/g, ' ').replace(/,/g, ', ') || 'Unlabelled'}</option>
            ))}
          </select>
        </label>
      ) : null}
      {chartState && chart ? (
        chart.kind === 'series' ? (
          <figure className="metric-chart" data-chart-points={chart.points.length}>
            <svg viewBox="0 0 640 160" preserveAspectRatio="none" role="img" aria-label={`${chartState.label} over the selected range`}>
              <path d={chart.path} fill="none" stroke="currentColor" strokeWidth="2" vectorEffect="non-scaling-stroke" />
            </svg>
            <figcaption>
              {chartState.label}{chart.unitSuffix ? ' per second' : ''}: min {chart.min.toLocaleString()}, max {chart.max.toLocaleString()}
              {' '}from <time dateTime={chart.firstTimestamp}>{new Date(chart.firstTimestamp).toLocaleString()}</time>
              {' '}to <time dateTime={chart.lastTimestamp}>{new Date(chart.lastTimestamp).toLocaleString()}</time>.
              {chart.skipped > 0 ? ` ${chart.skipped} sample(s) had no value and are not plotted.` : ''}
              {chart.resets > 0 ? ` ${chart.resets} counter reset(s) shown as gaps.` : ''}
            </figcaption>
          </figure>
        ) : (
          <p role="status" data-chart="insufficient">
            Not enough measured samples to draw a chart ({chart.plottable} plottable).
          </p>
        )
      ) : null}
      {view.observationRows.length > 0 ? (
        <table>
          <caption>Observations</caption>
          <thead>
            <tr>
              <th scope="col">Timestamp</th>
              <th scope="col">Value</th>
              <th scope="col">Source</th>
              <th scope="col">Sequence</th>
              <th scope="col">Protocol</th>
            </tr>
          </thead>
          <tbody>
            {view.observationRows.map((row) => (
              <tr key={`${row.timestamp}-${row.sequenceId ?? row.displayValue}`} data-value-kind={row.valueKind}>
                <td><time dateTime={row.timestamp}>{row.timestamp}</time></td>
                <td>{row.displayValue}</td>
                <td>{row.sensorId ?? 'Not supplied'}</td>
                <td>{row.sequenceId ?? 'Not supplied'}</td>
                <td>{row.sourceProtocol ?? 'Not supplied'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : null}

      <IcmpTypedEvidencePanel
        session={session}
        tenantId={view.selectedTenantId}
        entityId={view.selectedEntityId}
        from={view.draft.from}
        to={view.draft.to}
      />
    </section>
  );
};
