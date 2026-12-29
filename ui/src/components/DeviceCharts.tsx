import React, { useEffect, useState } from 'react';
import { loadDevices, loadTenants, type DeviceRow } from '../platform/entity-read';
import {
  CPU_METRIC_ID,
  MEMORY_METRIC_ID,
  loadMetricSeries,
  type MetricSeries,
} from '../platform/metric-read';
import { InterfaceCharts } from './InterfaceCharts';

type ChartState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly message: string }
  | {
      readonly kind: 'ready';
      readonly tenantId: string;
      readonly devices: readonly DeviceRow[];
      readonly entityId: string;
      readonly cpu: MetricSeries | null;
      readonly memory: MetricSeries | null;
      readonly cpuError: string | null;
      readonly memoryError: string | null;
    };

const hourWindow = (): { fromIso: string; toIso: string } => {
  const to = new Date();
  const from = new Date(to.getTime() - 60 * 60 * 1000);
  return { fromIso: from.toISOString(), toIso: to.toISOString() };
};

const SeriesChart: React.FC<{ readonly title: string; readonly series: MetricSeries | null; readonly error: string | null }> = ({
  title,
  series,
  error,
}) => {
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
        <p role="status">Select a device to read this series from Core.</p>
      </section>
    );
  }
  const values = series.points.map((point) => point.value);
  const min = values.length > 0 ? Math.min(...values) : 0;
  const max = values.length > 0 ? Math.max(...values) : 0;
  const span = max - min || 1;
  const width = 320;
  const height = 80;
  const polyline = series.points
    .map((point, index) => {
      const x = series.points.length === 1 ? width / 2 : (index / (series.points.length - 1)) * width;
      const y = height - ((point.value - min) / span) * height;
      return `${x},${y}`;
    })
    .join(' ');

  return (
    <section className="device-chart" aria-label={title}>
      <h3>{title}</h3>
      <p role="status">
        Observation state {series.observationState}. Freshness {series.freshness}.
        {series.truncated ? ' Core truncated this window.' : ''}
        {series.qualityNote ? ` ${series.qualityNote}` : ''}
      </p>
      {series.points.length === 0 ? (
        <p role="status">Core returned no numeric points for this window. This is not a zero reading.</p>
      ) : (
        <svg className="device-chart__svg" viewBox={`0 0 ${width} ${height}`} role="img" aria-label={`${title} from returned Core points`}>
          <polyline fill="none" stroke="currentColor" strokeWidth="2" points={polyline} />
        </svg>
      )}
      <p>{series.points.length} points returned by Core.</p>
    </section>
  );
};

export const DeviceCharts: React.FC = () => {
  const [entityId, setEntityId] = useState('');
  const [state, setState] = useState<ChartState>({ kind: 'loading' });

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });

    const run = async () => {
      const tenants = await loadTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!tenants.ok) {
        setState({ kind: 'failed', message: tenants.message });
        return;
      }
      if (tenants.value.items.length === 0) {
        setState({
          kind: 'ready',
          tenantId: '',
          devices: [],
          entityId: '',
          cpu: null,
          memory: null,
          cpuError: null,
          memoryError: null,
        });
        return;
      }
      const tenantId = tenants.value.items[0].tenantId;
      const devices = await loadDevices(tenantId, controller.signal);
      if (controller.signal.aborted) return;
      if (!devices.ok) {
        setState({ kind: 'failed', message: devices.message });
        return;
      }
      const selected = devices.value.items.some((device) => device.entityId === entityId)
        ? entityId
        : devices.value.items[0]?.entityId ?? '';
      if (!selected) {
        setState({
          kind: 'ready',
          tenantId,
          devices: devices.value.items,
          entityId: '',
          cpu: null,
          memory: null,
          cpuError: null,
          memoryError: null,
        });
        return;
      }
      if (selected !== entityId) setEntityId(selected);
      const window = hourWindow();
      const cpu = await loadMetricSeries(tenantId, selected, CPU_METRIC_ID, window.fromIso, window.toIso, controller.signal);
      const memory = await loadMetricSeries(tenantId, selected, MEMORY_METRIC_ID, window.fromIso, window.toIso, controller.signal);
      if (controller.signal.aborted) return;
      setState({
        kind: 'ready',
        tenantId,
        devices: devices.value.items,
        entityId: selected,
        cpu: cpu.ok ? cpu.value : null,
        memory: memory.ok ? memory.value : null,
        cpuError: cpu.ok ? null : cpu.message,
        memoryError: memory.ok ? null : memory.message,
      });
    };

    void run();
    return () => controller.abort();
  }, [entityId]);

  if (state.kind === 'loading') {
    return <p role="status">Reading device CPU and memory observations from Core.</p>;
  }
  if (state.kind === 'failed') {
    return (
      <div role="alert" data-device-chart-state="failed">
        <p>{state.message}</p>
        <p>No CPU or memory chart is shown.</p>
      </div>
    );
  }

  return (
    <div className="device-charts" data-device-chart-state="ready">
      {state.devices.length > 0 ? (
        <label>
          Device
          <select value={state.entityId} onChange={(event) => setEntityId(event.target.value)}>
            {state.devices.map((device) => (
              <option key={device.entityId} value={device.entityId}>
                {device.displayName}
              </option>
            ))}
          </select>
        </label>
      ) : (
        <p role="status">Core returned no devices for the authorized tenant. No chart is drawn.</p>
      )}
      <SeriesChart title="CPU utilization" series={state.cpu} error={state.cpuError} />
      <SeriesChart title="Memory utilization" series={state.memory} error={state.memoryError} />
      {state.entityId && state.tenantId ? (
        <InterfaceCharts key={`${state.tenantId}:${state.entityId}`} tenantId={state.tenantId} entityId={state.entityId} />
      ) : (
        <section className="device-chart" aria-label="Interface charts">
          <h3>Interface charts</h3>
          <p role="status">Select a device to read stored interfaces from Core. No interface chart is drawn.</p>
        </section>
      )}
    </div>
  );
};
