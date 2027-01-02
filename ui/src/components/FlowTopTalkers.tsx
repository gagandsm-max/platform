import React, { useEffect, useState } from 'react';
import {
  FLOW_ACCESS_DENIED,
  FLOW_DEFAULT_LIMIT,
  FLOW_DIMENSION_LABEL,
  FLOW_EMPTY_STATE,
  flowBytes,
  flowCount,
  flowFailureMessage,
  flowProtocolLabel,
  flowTabPlan,
  flowTime,
  flowWindow,
  loadTopTalkers,
  type FlowDimension,
  type FlowMetric,
  type FlowTalkerPage,
  type FlowTalkerRow,
  type FlowWindowHours,
} from '../platform/flow-read';
import { demoFailureText, demoModeEnabled, demoTenantTruncationNotice } from '../platform/demo-mode';
import {
  loadTenants,
  tenantOptionLabel,
  type ReadFailureKind,
  type TenantChoice,
} from '../platform/entity-read';

export type TalkerState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'no-tenant' }
  | { readonly kind: 'failed'; readonly failure: ReadFailureKind; readonly message: string }
  | {
      readonly kind: 'ready';
      readonly dimension: FlowDimension;
      readonly metric: FlowMetric;
      readonly page: FlowTalkerPage;
    };

interface Column {
  readonly label: string;
  readonly value: (row: FlowTalkerRow) => string;
}

const source: Column = { label: 'Source', value: (row) => row.srcIp ?? '—' };
const destination: Column = { label: 'Destination', value: (row) => row.dstIp ?? '—' };
const sourcePort: Column = { label: 'Source port', value: (row) => String(row.srcPort ?? '—') };
const destinationPort: Column = { label: 'Destination port', value: (row) => String(row.dstPort ?? '—') };
const protocol: Column = {
  label: 'Protocol',
  value: (row) => (row.proto === null ? '—' : flowProtocolLabel(row.proto)),
};

const COLUMNS: Readonly<Record<FlowDimension, readonly Column[]>> = {
  source: [source],
  destination: [destination],
  conversation: [source, sourcePort, destination, destinationPort, protocol],
  port_protocol: [protocol, sourcePort, destinationPort],
};

export const FlowTalkersResult: React.FC<{
  readonly state: TalkerState;
  readonly demoMode: boolean;
  readonly onRetry: () => void;
}> = ({ state, demoMode, onRetry }) => {
  if (state.kind === 'loading') {
    return (
      <p className="device-list__status" role="status">
        {demoMode ? 'Loading top talkers...' : 'Reading authorized Top Talkers from Core.'}
      </p>
    );
  }
  if (state.kind === 'no-tenant') {
    return (
      <p className="device-list__status" role="status">
        {demoMode
          ? 'No tenants available for this account.'
          : 'Core returned no authorized tenants. No Top Talkers query was requested.'}
      </p>
    );
  }
  if (state.kind === 'failed' && state.failure === 'not-found') {
    return (
      <div role="alert">
        <p>{FLOW_ACCESS_DENIED}</p>
      </div>
    );
  }
  if (state.kind === 'failed') {
    return (
      <div role="alert">
        <p>{demoFailureText(state.message, state.failure, 'top talkers', demoMode)}</p>
        <p>
          {demoMode
            ? 'Traffic data is unavailable. This does not mean there was no traffic.'
            : 'No flow rows are shown. This is not an empty traffic window.'}
        </p>
        {state.failure === 'unauthorized' ? null : (
          <button type="button" className="button button--secondary" onClick={onRetry}>
            Try again
          </button>
        )}
      </div>
    );
  }

  const { dimension, metric, page } = state;
  const range = `${flowTime(page.from)} to ${flowTime(page.to)}`;
  if (page.items.length === 0) {
    return (
      <div className="health-overview__empty-rows" role="status" data-flow-empty="true">
        {demoMode
          ? `No flow data for ${range}. Flow collection may be off, or no traffic was recorded in this window.`
          : `${FLOW_EMPTY_STATE} Window: ${range}.`}
      </div>
    );
  }

  const columns = COLUMNS[dimension];
  return (
    <>
      {page.truncated ? (
        <p className="device-list__status" role="status">
          {`Showing the top ${page.items.length}. More traffic exists beyond this list.`}
        </p>
      ) : null}
      <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Top talkers">
        <table className="health-overview__table">
          <caption>{`${FLOW_DIMENSION_LABEL[dimension]} by ${metric}, ${range}`}</caption>
          <thead>
            <tr>
              <th scope="col">#</th>
              {columns.map((column) => (
                <th key={column.label} scope="col">
                  {column.label}
                </th>
              ))}
              <th scope="col" className="flow-talkers__number">Bytes</th>
              <th scope="col" className="flow-talkers__number">Packets</th>
              <th scope="col" className="flow-talkers__number">Flows</th>
            </tr>
          </thead>
          <tbody>
            {page.items.map((row, index) => (
              <tr key={row.key}>
                <td>{index + 1}</td>
                {columns.map((column) => (
                  <td key={column.label}>{column.value(row)}</td>
                ))}
                <td className="flow-talkers__number" title={`${flowCount(row.observedBytes)} bytes`}>
                  {flowBytes(row.observedBytes)}
                </td>
                <td className="flow-talkers__number">{flowCount(row.observedPackets)}</td>
                <td className="flow-talkers__number">{flowCount(row.flowCount)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
};

export const FlowTopTalkers: React.FC<{ readonly activeTab?: string }> = ({ activeTab = 'Sources' }) => {
  const demoMode = demoModeEnabled();
  const [chosenTenant, setChosenTenant] = useState('');
  const [tenants, setTenants] = useState<readonly TenantChoice[]>([]);
  const [tenantsTruncated, setTenantsTruncated] = useState(false);
  const [windowHours, setWindowHours] = useState<FlowWindowHours>(1);
  const [metric, setMetric] = useState<FlowMetric>('bytes');
  const [reload, setReload] = useState(0);
  const tabPlan = flowTabPlan(activeTab);
  const dimension = tabPlan.kind === 'query' ? tabPlan.dimension : null;
  const requestKey = [chosenTenant, windowHours, metric, reload, dimension].join('|');
  const [loaded, setLoaded] = useState<{ readonly key: string; readonly state: TalkerState }>({
    key: '',
    state: { kind: 'loading' },
  });

  useEffect(() => {
    if (dimension === null) return undefined;
    const controller = new AbortController();
    setLoaded({ key: '', state: { kind: 'loading' } });
    const settle = (state: TalkerState) => {
      if (!controller.signal.aborted) setLoaded({ key: requestKey, state });
    };
    const fail = (failure: ReadFailureKind) =>
      settle({ kind: 'failed', failure, message: flowFailureMessage(failure) });

    const run = async () => {
      const list = await loadTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!list.ok) {
        setTenants([]);
        setTenantsTruncated(false);
        fail(list.kind);
        return;
      }
      setTenants(list.value.items);
      setTenantsTruncated(list.value.hasMore);
      const selected = list.value.items.some((tenant) => tenant.tenantId === chosenTenant)
        ? chosenTenant
        : list.value.items[0]?.tenantId;
      if (!selected) {
        settle({ kind: 'no-tenant' });
        return;
      }
      const talkers = await loadTopTalkers(
        selected,
        { ...flowWindow(windowHours), dimension, metric, limit: FLOW_DEFAULT_LIMIT },
        controller.signal,
      );
      if (!talkers.ok) {
        fail(talkers.kind);
        return;
      }
      settle({ kind: 'ready', dimension, metric, page: talkers.value });
    };

    void run().catch(() => fail('unavailable'));
    return () => controller.abort();
  }, [chosenTenant, windowHours, metric, dimension, requestKey]);

  if (tabPlan.kind === 'unavailable') {
    return (
      <div className="device-list" data-flow-talkers-state="unavailable-tab">
        <p className="device-list__status" role="status">
          {`${tabPlan.message} No flow rows are shown.`}
        </p>
      </div>
    );
  }

  // Rows from an earlier tenant, tab or filter are never shown under the new selection.
  const state: TalkerState = loaded.key === requestKey ? loaded.state : { kind: 'loading' };
  const refresh = () => setReload((count) => count + 1);
  const selectedTenant = tenants.some((tenant) => tenant.tenantId === chosenTenant)
    ? chosenTenant
    : tenants[0]?.tenantId ?? '';

  return (
    <div
      className="device-list"
      data-flow-talkers-state={state.kind === 'failed' ? state.failure : state.kind}
    >
      <p className="device-list__status">
        {demoMode
          ? 'Top talkers from recorded flow data. Counts are as observed and are not scaled up for sampling.'
          : 'Top Talkers reads observed bytes and packets from Core. Estimated totals are not shown.'}
        {activeTab === 'Overview' ? ' The Overview tab shows top sources.' : ''}
      </p>
      <div className="flow-talkers__controls">
        {tenants.length > 1 ? (
          <label className="notify-settings__field">
            Tenant
            <select value={selectedTenant} onChange={(event) => setChosenTenant(event.target.value)}>
              {tenants.map((tenant) => (
                <option key={tenant.tenantId} value={tenant.tenantId}>
                  {tenantOptionLabel(tenants, tenant)}
                </option>
              ))}
            </select>
          </label>
        ) : null}
        <label className="notify-settings__field">
          Window
          <select
            value={String(windowHours)}
            onChange={(event) => setWindowHours(event.target.value === '24' ? 24 : 1)}
          >
            <option value="1">Last hour</option>
            <option value="24">Last 24 hours</option>
          </select>
        </label>
        <label className="notify-settings__field">
          Rank by
          <select value={metric} onChange={(event) => setMetric(event.target.value === 'packets' ? 'packets' : 'bytes')}>
            <option value="bytes">Bytes</option>
            <option value="packets">Packets</option>
          </select>
        </label>
        <button type="button" className="button button--secondary" onClick={refresh} disabled={state.kind === 'loading'}>
          Refresh
        </button>
      </div>
      {tenantsTruncated ? <p role="status">{demoTenantTruncationNotice(demoMode)}</p> : null}
      <FlowTalkersResult state={state} demoMode={demoMode} onRetry={refresh} />
    </div>
  );
};
