import React, { useEffect, useState } from 'react';
import {
  FLOW_DEFAULT_LIMIT,
  FLOW_EMPTY_STATE,
  flowFailureMessage,
  flowTabPlan,
  flowWindow,
  loadTopTalkers,
  type FlowMetric,
  type FlowTalkerRow,
  type FlowWindowHours,
} from '../platform/flow-read';
import { demoModeEnabled } from '../platform/demo-mode';
import {
  loadTenants,
  tenantOptionLabel,
  type ReadFailureKind,
  type TenantChoice,
} from '../platform/entity-read';

type TalkerState =
  | { readonly kind: 'loading' }
  | {
      readonly kind: 'failed';
      readonly failure: ReadFailureKind;
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
    }
  | {
      readonly kind: 'unavailable-tab';
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
    }
  | {
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly rows: readonly FlowTalkerRow[];
      readonly truncated: boolean;
      readonly from: string;
      readonly to: string;
      readonly dimension: string;
      readonly metric: string;
      readonly tenantReadEmpty: boolean;
    };

const cell = (value: string | number | null): string => (value === null ? '—' : String(value));

export const FlowTopTalkers: React.FC<{ readonly activeTab?: string }> = ({ activeTab = 'Sources' }) => {
  const demoMode = demoModeEnabled();
  const [tenantId, setTenantId] = useState('');
  const [windowHours, setWindowHours] = useState<FlowWindowHours>(1);
  const [metric, setMetric] = useState<FlowMetric>('bytes');
  const [state, setState] = useState<TalkerState>({ kind: 'loading' });
  const tabPlan = flowTabPlan(activeTab);

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });

    const run = async () => {
      if (tabPlan.kind === 'unavailable') {
        setState({
          kind: 'unavailable-tab',
          message: tabPlan.message,
          tenants: [],
          tenantId: '',
        });
        return;
      }
      const tenants = await loadTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!tenants.ok) {
        setState({
          kind: 'failed',
          failure: tenants.kind,
          message: flowFailureMessage(tenants.kind),
          tenants: [],
          tenantId: '',
        });
        return;
      }
      const selected = tenants.value.items.some((tenant) => tenant.tenantId === tenantId)
        ? tenantId
        : tenants.value.items[0]?.tenantId ?? '';
      if (selected !== tenantId) setTenantId(selected);
      if (tenants.value.items.length === 0) {
        setState({
          kind: 'ready',
          tenants: [],
          tenantId: '',
          rows: [],
          truncated: false,
          from: '',
          to: '',
          dimension: tabPlan.kind === 'query' ? tabPlan.dimension : 'source',
          metric,
          tenantReadEmpty: true,
        });
        return;
      }
      const window = flowWindow(windowHours);
      const talkers = await loadTopTalkers(
        selected,
        {
          from: window.from,
          to: window.to,
          dimension: tabPlan.kind === 'query' ? tabPlan.dimension : 'source',
          metric,
          limit: FLOW_DEFAULT_LIMIT,
        },
        controller.signal,
      );
      if (controller.signal.aborted) return;
      if (!talkers.ok) {
        setState({
          kind: 'failed',
          failure: talkers.kind,
          message: talkers.message,
          tenants: tenants.value.items,
          tenantId: selected,
        });
        return;
      }
      setState({
        kind: 'ready',
        tenants: tenants.value.items,
        tenantId: selected,
        rows: talkers.value.items,
        truncated: talkers.value.truncated,
        from: talkers.value.from,
        to: talkers.value.to,
        dimension: talkers.value.dimension,
        metric: talkers.value.metric,
        tenantReadEmpty: false,
      });
    };

    void run().catch(() => {
      if (controller.signal.aborted) return;
      setState({
        kind: 'failed',
        failure: 'unavailable',
        message: 'The Top Talkers list could not be read from Core. No flow rows are shown.',
        tenants: [],
        tenantId: '',
      });
    });
    return () => controller.abort();
  }, [tenantId, windowHours, metric, activeTab, tabPlan.kind, tabPlan.kind === 'query' ? tabPlan.dimension : tabPlan.message]);

  const tenants = state.kind === 'loading' ? [] : state.tenants;
  const selectedTenant = state.kind === 'loading' ? tenantId : state.tenantId;

  return (
    <div className="device-list" data-flow-talkers-state={state.kind === 'failed' ? state.failure : state.kind}>
      <p className="device-list__status" role="status">
        {demoMode
          ? 'Top Talkers reads observed flow counters from Core. Demo mode does not invent traffic numbers.'
          : 'Top Talkers reads observed bytes and packets from Core. Estimated totals are not shown.'}
      </p>
      {tenants.length > 1 ? (
        <label className="device-list__tenant">
          Tenant
          <select value={selectedTenant} onChange={(event) => setTenantId(event.target.value)}>
            {tenants.map((tenant) => (
              <option key={tenant.tenantId} value={tenant.tenantId}>
                {tenantOptionLabel(tenants, tenant)}
              </option>
            ))}
          </select>
        </label>
      ) : null}
      <label className="device-list__tenant">
        Time window
        <select
          value={String(windowHours)}
          onChange={(event) => setWindowHours(event.target.value === '24' ? 24 : 1)}
        >
          <option value="1">Last 1 hour</option>
          <option value="24">Last 24 hours</option>
        </select>
      </label>
      <label className="device-list__tenant">
        Rank by
        <select value={metric} onChange={(event) => setMetric(event.target.value === 'packets' ? 'packets' : 'bytes')}>
          <option value="bytes">Observed bytes</option>
          <option value="packets">Observed packets</option>
        </select>
      </label>
      {state.kind === 'loading' ? (
        <p className="device-list__status" role="status">
          {demoMode ? 'Loading Top Talkers...' : 'Reading authorized Top Talkers from Core.'}
        </p>
      ) : null}
      {state.kind === 'failed' ? (
        <div role="alert">
          <p>{state.message}</p>
          <p>No flow rows are shown. This is not an empty traffic window.</p>
        </div>
      ) : null}
      {state.kind === 'unavailable-tab' ? (
        <p className="device-list__status" role="status">
          {state.message} No flow rows are shown.
        </p>
      ) : null}
      {state.kind === 'ready' && state.tenantReadEmpty ? (
        <p className="device-list__status" role="status">
          Core returned no authorized tenants. No Top Talkers query was requested.
        </p>
      ) : null}
      {state.kind === 'ready' && !state.tenantReadEmpty ? (
        <>
          <p className="device-list__status" role="status">
            Rows are observed counters from {state.from} to {state.to}, ranked by {state.metric}.
            Dimension {state.dimension}.
            {activeTab === 'Overview' ? ' The Overview tab shows top sources until a separate overview contract exists.' : ''}
            Estimated totals are not included.
            {state.truncated ? ' The result is bounded; more talkers may exist beyond this page.' : ''}
          </p>
          <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Top Talkers">
            <table className="health-overview__table">
              <caption>
                Observed Top Talkers returned by Core for the selected tenant. {state.rows.length} rows.
              </caption>
              <thead>
                <tr>
                  <th scope="col">Talker</th>
                  <th scope="col">Source</th>
                  <th scope="col">Destination</th>
                  <th scope="col">Source port</th>
                  <th scope="col">Destination port</th>
                  <th scope="col">Protocol</th>
                  <th scope="col">Observed bytes</th>
                  <th scope="col">Observed packets</th>
                  <th scope="col">Flows</th>
                </tr>
              </thead>
              <tbody>
                {state.rows.length === 0 ? (
                  <tr>
                    <td colSpan={9}>
                      <div className="health-overview__empty-rows" role="status">
                        {FLOW_EMPTY_STATE}
                      </div>
                    </td>
                  </tr>
                ) : (
                  state.rows.map((row) => (
                    <tr key={row.key}>
                      <td>{row.key}</td>
                      <td>{cell(row.srcIp)}</td>
                      <td>{cell(row.dstIp)}</td>
                      <td>{cell(row.srcPort)}</td>
                      <td>{cell(row.dstPort)}</td>
                      <td>{cell(row.proto)}</td>
                      <td>{row.observedBytes}</td>
                      <td>{row.observedPackets}</td>
                      <td>{row.flowCount}</td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </div>
        </>
      ) : null}
    </div>
  );
};
