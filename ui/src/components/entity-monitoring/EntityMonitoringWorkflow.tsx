import React, { useEffect, useMemo, useState } from 'react';
import { AGENT_METRIC_SELECTORS, SNMP_COUNTER64_OBJECT_ARCS } from '../../platform/metric-observations';
import { MonitoringSession } from '../../platform/entity-monitoring';
import {
  EntityMonitoringController,
  EntityMonitoringView,
} from '../../platform/entity-monitoring-state';

interface EntityMonitoringWorkflowProps {
  session: MonitoringSession;
}

const COUNTER_OPTION = `${SNMP_COUNTER64_OBJECT_ARCS[0]}.1`;
const LIFECYCLE_OPTIONS = ['', 'DISCOVERED', 'ACTIVE', 'QUIESCED', 'RETIRED'] as const;

export const EntityMonitoringWorkflow: React.FC<EntityMonitoringWorkflowProps> = ({ session }) => {
  const controller = useMemo(() => new EntityMonitoringController(), []);
  const [view, setView] = useState<EntityMonitoringView>(() => controller.getView());
  const [searchDraft, setSearchDraft] = useState('');
  const [lifecycleDraft, setLifecycleDraft] = useState('');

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
  }, [view.entityFilters.q, view.entityFilters.lifecycleState]);

  const onMetricChange = (value: string) => {
    if (value === COUNTER_OPTION) {
      controller.setDraft({ metricId: COUNTER_OPTION, valueKind: 'COUNTER64' });
      return;
    }
    controller.setDraft({
      metricId: AGENT_METRIC_SELECTORS.CPU_UTILIZATION.metricId,
      valueKind: 'NUMERIC',
    });
  };

  const applyFilters = (event: React.FormEvent) => {
    event.preventDefault();
    controller.setEntityFilters({
      q: searchDraft.trim() || undefined,
      lifecycleState: lifecycleDraft || undefined,
      siteId: view.entityFilters.siteId,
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
    >
      <header className="entity-monitoring__header">
        <h2 id="entity-monitoring-heading">Network device inventory and observations</h2>
        <p>{view.evidenceLabel}</p>
      </header>

      <ul className="entity-monitoring__unsupported" aria-label="Unavailable capabilities">
        {view.unsupported.map((item) => (
          <li key={item} data-capability="unavailable">{item}: unavailable</li>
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
          <button type="submit" disabled={!view.selectedTenantId}>Apply filters</button>
          <button
            type="button"
            disabled={!view.selectedTenantId}
            onClick={() => {
              setSearchDraft('');
              setLifecycleDraft('');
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
                <span data-lifecycle={entity.lifecycleState}>{entity.lifecycleState}</span>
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
              <dd>{view.entityDetail.lifecycleState}</dd>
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
              value={view.draft.valueKind === 'COUNTER64' ? COUNTER_OPTION : AGENT_METRIC_SELECTORS.CPU_UTILIZATION.metricId}
              onChange={(event) => onMetricChange(event.target.value)}
            >
              <option value={AGENT_METRIC_SELECTORS.CPU_UTILIZATION.metricId}>CPU utilization (%)</option>
              <option value={COUNTER_OPTION}>ifHCInOctets instance 1 (Counter64)</option>
            </select>
          </label>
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
          <button type="submit">Run observation query</button>
          <button type="button" onClick={() => controller.retry()} disabled={!view.retryAvailable}>
            Retry
          </button>
        </fieldset>
      </form>

      {view.lastRequestPath ? <p>Last request <code>{view.lastRequestPath}</code></p> : null}
      {view.truncated ? (
        <p data-truncated="true" data-state="partial" role="status">
          Results truncated. Returned rows are limited; the limit remains visible ({view.observation?.returned ?? view.observationRows.length} of limit {view.draft.limit}). Truncation is partial evidence, not device down.
        </p>
      ) : null}
      {view.observation ? (
        <p data-freshness={view.dataFreshnessState} role="status">
          Observation state {view.observationState}; freshness {view.freshness} ({view.dataFreshnessState}). Freshness is separate from device reachability and must not be read as DOWN.
        </p>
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
    </section>
  );
};
