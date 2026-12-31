import React, { useEffect, useState } from 'react';
import {
  demoFailureText,
  demoModeEnabled,
  demoObservationStatusText,
  demoShouldHideEmptyMetricChart,
  demoShouldShowNoHourlyData,
  demoTenantTruncationNotice,
  readDemoDeviceSelection,
} from '../platform/demo-mode';
import { InterfaceCharts } from './InterfaceCharts';
import {
  failureMessage,
  loadDevices,
  loadTenants,
  tenantOptionLabel,
  type DeviceRow,
  type PageSlice,
  type TenantChoice,
} from '../platform/entity-read';
import {
  CHART_HEIGHT,
  CHART_WIDTH,
  CPU_METRIC_ID,
  MEMORY_METRIC_ID,
  loadMetricSeries,
  utilizationPlot,
  type MetricSeries,
} from '../platform/metric-read';

type ChartState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly message: string }
  | {
      readonly kind: 'ready';
      readonly entityId: string;
      readonly cpu: MetricSeries | null;
      readonly memory: MetricSeries | null;
      readonly cpuError: string | null;
      readonly memoryError: string | null;
    };

interface Selection {
  readonly tenantId: string;
  readonly page: number;
  readonly entityId: string;
}

interface Inventory {
  readonly tenantId: string;
  readonly page: number;
  readonly data: PageSlice<DeviceRow>;
}

const hourWindow = (): { fromIso: string; toIso: string } => {
  const to = new Date();
  const from = new Date(to.getTime() - 60 * 60 * 1000);
  return { fromIso: from.toISOString(), toIso: to.toISOString() };
};

const emptyReady = (entityId = ''): ChartState => ({
  kind: 'ready',
  entityId,
  cpu: null,
  memory: null,
  cpuError: null,
  memoryError: null,
});

export const SeriesChart: React.FC<{
  readonly title: string;
  readonly series: MetricSeries | null;
  readonly error: string | null;
  readonly demoMode: boolean;
}> = ({
  title,
  series,
  error,
  demoMode,
}) => {
  if (demoShouldHideEmptyMetricChart(demoMode, series?.points.length ?? 0, error)) {
    return null;
  }
  if (error) {
    return (
      <section className="device-chart" aria-label={title}>
        <h3>{title}</h3>
        <p role="alert">{error} No chart points are shown.</p>
      </section>
    );
  }
  if (!series) {
    return (
      <section className="device-chart" aria-label={title}>
        <h3>{title}</h3>
        <p role="status">{demoMode ? 'Select a device to view telemetry.' : 'Select a device to read this series from Core.'}</p>
      </section>
    );
  }
  const plot = utilizationPlot(series.points);
  const polyline = plot.coordinates.map((point) => `${point.x},${point.y}`).join(' ');
  let observedMin = 0;
  let observedMax = 0;
  let latest = series.points[0];
  if (latest) {
    observedMin = latest.value;
    observedMax = latest.value;
    for (const point of series.points) {
      if (point.value < observedMin) observedMin = point.value;
      if (point.value > observedMax) observedMax = point.value;
      if (Date.parse(point.timestamp) >= Date.parse(latest.timestamp)) latest = point;
    }
  }
  const scale = `Scale ${plot.min}% to ${plot.max}%.`;

  return (
    <section className="device-chart" aria-label={title}>
      <h3>{title}</h3>
      <p role="status">
        {demoMode
          ? demoObservationStatusText(series.observationState, series.freshness, series.truncated)
          : (
            <>
              Observation state {series.observationState}. Freshness {series.freshness}.
              {series.truncated ? ' Core truncated this window.' : ''}
              {series.qualityNote ? ` ${series.qualityNote}` : ''}
            </>
          )}
      </p>
      {!latest ? (
        <p role="status">
          {demoMode ? 'No data in the last hour.' : 'Core returned no numeric points for this window. This is not a zero reading.'}
        </p>
      ) : (
        <>
          <p>
            {scale} Latest {latest.value}% at {latest.timestamp}. Minimum {observedMin}%. Maximum {observedMax}%.
          </p>
          <svg
            className="device-chart__svg"
            viewBox={`-6 -6 ${CHART_WIDTH + 12} ${CHART_HEIGHT + 12}`}
            role="img"
            aria-label={
              demoMode
                ? `${title}. ${scale} Latest ${latest.value}%.`
                : `${title} from returned Core points. ${scale} Latest ${latest.value}%.`
            }
          >
            <line x1="0" y1="0" x2={CHART_WIDTH} y2="0" stroke="currentColor" strokeOpacity="0.25" />
            <line x1="0" y1={CHART_HEIGHT} x2={CHART_WIDTH} y2={CHART_HEIGHT} stroke="currentColor" strokeOpacity="0.25" />
            {plot.coordinates.length > 1 ? (
              <polyline fill="none" stroke="currentColor" strokeWidth="2" points={polyline} />
            ) : null}
            {plot.coordinates.map((point, index) => (
              <circle
                key={`${point.timestamp}-${index}`}
                cx={point.x}
                cy={point.y}
                r={plot.coordinates.length === 1 ? 4 : 2}
                fill="currentColor"
              >
                <title>{`${point.timestamp}: ${point.value}%`}</title>
              </circle>
            ))}
          </svg>
        </>
      )}
      <p>{demoMode ? `${series.points.length} samples` : `${series.points.length} points returned by Core.`}</p>
    </section>
  );
};

export const DeviceCharts: React.FC<{ readonly locationSearch?: string }> = ({ locationSearch = '' }) => {
  const demoMode = demoModeEnabled();
  const [selection, setSelection] = useState<Selection>(() =>
    demoMode ? readDemoDeviceSelection(locationSearch) : { tenantId: '', page: 1, entityId: '' },
  );
  const [tenants, setTenants] = useState<PageSlice<TenantChoice> | null>(null);
  const [activeTenant, setActiveTenant] = useState('');
  const [inventory, setInventory] = useState<Inventory | null>(null);
  const [state, setState] = useState<ChartState>({ kind: 'loading' });

  useEffect(() => {
    if (!demoMode) return;
    const next = readDemoDeviceSelection(locationSearch);
    if (!next.entityId && !next.tenantId) return;
    setSelection((prev) =>
      prev.tenantId === next.tenantId && prev.entityId === next.entityId && prev.page === next.page
        ? prev
        : next,
    );
  }, [demoMode, locationSearch]);

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });

    const run = async () => {
      const loadedTenants = await loadTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!loadedTenants.ok) {
        setTenants(null);
        setActiveTenant('');
        setInventory(null);
        setState({
          kind: 'failed',
          message: demoFailureText(loadedTenants.message, loadedTenants.kind, 'tenants', demoMode),
        });
        return;
      }
      setTenants(loadedTenants.value);
      if (loadedTenants.value.items.length === 0) {
        setActiveTenant('');
        setInventory(null);
        setState(emptyReady());
        return;
      }
      const tenantId = selection.tenantId || loadedTenants.value.items[0].tenantId;
      if (!loadedTenants.value.items.some((tenant) => tenant.tenantId === tenantId)) {
        setActiveTenant('');
        setInventory(null);
        setState({
          kind: 'failed',
          message: demoMode
            ? 'The selected tenant is no longer available. Select another tenant.'
            : 'The selected tenant is no longer in the authorized tenant list. Select another tenant.',
        });
        return;
      }
      setActiveTenant(tenantId);
      const devices = await loadDevices(tenantId, controller.signal, fetch, selection.page);
      if (controller.signal.aborted) return;
      if (!devices.ok) {
        setInventory(null);
        setState({
          kind: 'failed',
          message: demoFailureText(devices.message, devices.kind, 'devices', demoMode),
        });
        return;
      }
      setInventory({ tenantId, page: selection.page, data: devices.value });
      const selected = devices.value.items.some((device) => device.entityId === selection.entityId)
        ? selection.entityId
        : devices.value.items[0]?.entityId ?? '';
      if (!selected) {
        setState(emptyReady());
        return;
      }
      const window = hourWindow();
      const cpu = await loadMetricSeries(tenantId, selected, CPU_METRIC_ID, window.fromIso, window.toIso, controller.signal);
      if (controller.signal.aborted) return;
      const memory = await loadMetricSeries(tenantId, selected, MEMORY_METRIC_ID, window.fromIso, window.toIso, controller.signal);
      if (controller.signal.aborted) return;
      setState({
        kind: 'ready',
        entityId: selected,
        cpu: cpu.ok ? cpu.value : null,
        memory: memory.ok ? memory.value : null,
        cpuError: cpu.ok ? null : demoFailureText(cpu.message, cpu.kind, 'CPU telemetry', demoMode),
        memoryError: memory.ok ? null : demoFailureText(memory.message, memory.kind, 'memory telemetry', demoMode),
      });
    };

    void run().catch(() => {
      if (controller.signal.aborted) return;
      setInventory(null);
      setState({
        kind: 'failed',
        message: demoMode ? 'Unable to load device telemetry.' : failureMessage('unavailable'),
      });
    });
    return () => controller.abort();
  }, [selection]);

  const tenantId = selection.tenantId || activeTenant;
  const tenantInventory = inventory && inventory.tenantId === tenantId ? inventory : null;
  const devices = tenantInventory && tenantInventory.page === selection.page ? tenantInventory.data : null;
  const showPagination =
    selection.page > 1 || Boolean(tenantInventory && (tenantInventory.data.hasMore || tenantInventory.data.total > tenantInventory.data.items.length));

  const changeTenant = (next: string) => {
    setInventory(null);
    setState({ kind: 'loading' });
    setSelection({ tenantId: next, page: 1, entityId: '' });
  };
  const changePage = (next: number) => {
    setState({ kind: 'loading' });
    setSelection({ tenantId, page: next, entityId: '' });
  };

  return (
    <div className="device-charts" data-device-chart-state={state.kind}>
      {tenants && tenants.items.length > 0 && (!demoMode || tenants.items.length > 1) ? (
        <label className="device-list__tenant">
          Tenant
          <select value={tenantId} onChange={(event) => changeTenant(event.target.value)}>
            {tenantId && !tenants.items.some((tenant) => tenant.tenantId === tenantId) ? (
              <option value={tenantId} disabled>Selected tenant unavailable</option>
            ) : null}
            {tenants.items.map((tenant) => (
              <option key={tenant.tenantId} value={tenant.tenantId}>
                {tenantOptionLabel(tenants.items, tenant)}
              </option>
            ))}
          </select>
        </label>
      ) : null}
      {tenants?.hasMore ? <p role="status">{demoTenantTruncationNotice(demoMode)}</p> : null}
      {devices && devices.items.length > 0 ? (
        <label>
          Device
          <select
            value={
              state.kind === 'ready'
                ? state.entityId
                : devices.items.some((device) => device.entityId === selection.entityId)
                  ? selection.entityId
                  : devices.items[0].entityId
            }
            onChange={(event) => setSelection({ tenantId, page: selection.page, entityId: event.target.value })}
          >
            {devices.items.map((device) => (
              <option key={device.entityId} value={device.entityId}>
                {device.displayName}
              </option>
            ))}
          </select>
        </label>
      ) : null}
      {showPagination && activeTenant ? (
        <nav aria-label="Chart device pages">
          <button
            type="button"
            disabled={selection.page <= 1 || state.kind === 'loading'}
            onClick={() => changePage(selection.page - 1)}
          >
            Previous devices
          </button>{' '}
          <span>
            Page {selection.page}.
            {devices
              ? ` Showing ${devices.items.length} of ${devices.total} devices.${devices.hasMore ? ' More devices exist beyond this page.' : ''}`
              : ''}
          </span>{' '}
          <button
            type="button"
            disabled={!devices?.hasMore || state.kind === 'loading'}
            onClick={() => changePage(selection.page + 1)}
          >
            Next devices
          </button>
        </nav>
      ) : null}
      {state.kind === 'loading' ? (
        <p role="status">{demoMode ? 'Loading device telemetry...' : 'Reading device CPU and memory observations from Core.'}</p>
      ) : state.kind === 'failed' ? (
        <div role="alert" data-device-chart-state="failed">
          <p>{state.message}</p>
          <p>{demoMode ? 'Device telemetry could not be loaded.' : 'No CPU or memory chart is shown.'}</p>
        </div>
      ) : (
        <>
          {devices && devices.items.length > 0 ? null : (
            <p role="status">{demoMode ? 'No devices available.' : 'Core returned no devices for the authorized tenant. No chart is drawn.'}</p>
          )}
          {demoShouldShowNoHourlyData(
            demoMode,
            Boolean(devices && devices.items.length > 0),
            state.cpu?.points.length ?? 0,
            state.cpuError,
            state.memory?.points.length ?? 0,
            state.memoryError,
          ) ? (
            <p role="status">No data in the last hour.</p>
          ) : null}
          <SeriesChart title="CPU utilization" series={state.cpu} error={state.cpuError} demoMode={demoMode} />
          <SeriesChart title="Memory utilization" series={state.memory} error={state.memoryError} demoMode={demoMode} />
        </>
      )}
      {state.kind === 'ready' && state.entityId && tenantId ? (
        <InterfaceCharts key={`${tenantId}:${state.entityId}`} tenantId={tenantId} entityId={state.entityId} />
      ) : (
        <section className="device-chart" aria-label="Interface charts">
          <h3>Interface charts</h3>
          <p role="status">
            {demoMode
              ? 'Select a device to view interface telemetry.'
              : 'Select a device to read stored interfaces from Core. No interface chart is drawn.'}
          </p>
        </section>
      )}
    </div>
  );
};
