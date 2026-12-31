import React, { useEffect, useState } from 'react';
import {
  demoFailureText,
  demoInterfaceTruncationNotice,
  demoModeEnabled,
  demoObservationStatusText,
} from '../platform/demo-mode';
import {
  interfaceKey,
  interfaceLabel,
  interfaceMetricLabel,
  interfacePlot,
  loadInterfaceInventory,
  loadInterfaceSeries,
  type InterfaceInventory,
  type InterfaceSeries,
} from '../platform/interface-read';

type Load<T> =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly message: string }
  | { readonly kind: 'ready'; readonly value: T };

const WIDTH = 320;
const HEIGHT = 80;

const operationalStatus: Record<string, string> = {
  '1': 'up',
  '2': 'down',
  '3': 'testing',
  '4': 'unknown',
  '5': 'dormant',
  '6': 'notPresent',
  '7': 'lowerLayerDown',
};

export const InterfaceCharts: React.FC<{ readonly tenantId: string; readonly entityId: string }> = ({
  tenantId,
  entityId,
}) => {
  const demoMode = demoModeEnabled();
  const [inventory, setInventory] = useState<Load<InterfaceInventory>>({ kind: 'loading' });
  const [selectedKey, setSelectedKey] = useState('');
  const [selectedMetric, setSelectedMetric] = useState('');
  const [series, setSeries] = useState<Load<InterfaceSeries>>({ kind: 'loading' });

  useEffect(() => {
    const controller = new AbortController();
    setInventory({ kind: 'loading' });
    const to = new Date();
    const from = new Date(to.getTime() - 60 * 60 * 1000);
    void loadInterfaceInventory(tenantId, entityId, from.toISOString(), to.toISOString(), controller.signal)
      .then((result) => {
        if (controller.signal.aborted) return;
        setInventory(
          result.ok
            ? { kind: 'ready', value: result.value }
            : {
                kind: 'failed',
                message: demoFailureText(result.message, result.kind, 'interface telemetry', demoMode),
              },
        );
      })
      .catch(() => {
        if (!controller.signal.aborted) {
          setInventory({
            kind: 'failed',
            message: demoMode ? 'Interface telemetry could not be loaded.' : 'Interface data could not be read from Core.',
          });
        }
      });
    return () => controller.abort();
  }, [tenantId, entityId]);

  const data = inventory.kind === 'ready' ? inventory.value : null;
  const item = data?.items.find((candidate) => interfaceKey(candidate) === selectedKey) ?? data?.items[0] ?? null;
  const metric = item?.metrics.find((candidate) => candidate.metricId === selectedMetric) ?? item?.metrics[0] ?? null;

  useEffect(() => {
    if (!data || !item || !metric) return;
    const controller = new AbortController();
    setSeries({ kind: 'loading' });
    void loadInterfaceSeries(tenantId, entityId, item, metric, data, controller.signal)
      .then((result) => {
        if (controller.signal.aborted) return;
        setSeries(
          result.ok
            ? { kind: 'ready', value: result.value }
            : {
                kind: 'failed',
                message: demoFailureText(result.message, result.kind, 'interface telemetry', demoMode),
              },
        );
      })
      .catch(() => {
        if (!controller.signal.aborted) {
          setSeries({
            kind: 'failed',
            message: demoMode ? 'Interface telemetry could not be loaded.' : 'Interface data could not be read from Core.',
          });
        }
      });
    return () => controller.abort();
  }, [tenantId, entityId, data, item, metric]);

  const renderSeries = () => {
    if (!item || !metric) return null;
    if (series.kind === 'loading') return <p role="status">{demoMode ? 'Loading interface metrics...' : 'Reading interface observations from Core.'}</p>;
    if (series.kind === 'failed') return <p role="alert">{series.message} No interface chart is shown.</p>;
    const value = series.value;
    const plot = interfacePlot(value.points, metric.valueKind, WIDTH, HEIGHT);
    const isStatus = metric.valueKind === 'NUMERIC';
    const display = (raw: string) =>
      isStatus ? `${raw} (${operationalStatus[raw] ?? 'unrecognized'})` : raw;
    const groups = new Map<string, typeof plot.coordinates>();
    for (const coordinate of plot.coordinates) {
      const group = groups.get(coordinate.point.sensorId) ?? [];
      group.push(coordinate);
      groups.set(coordinate.point.sensorId, group);
    }
    const latest = value.points.reduce<(typeof value.points)[number] | null>(
      (current, point) =>
        !current || Date.parse(point.timestamp) >= Date.parse(current.timestamp) ? point : current,
      null,
    );
    const imperfect = value.points.filter((point) => point.quality !== 1).length;
    return (
      <>
        <p role="status">
          {demoMode ? (
            demoObservationStatusText(value.observationState, value.freshness, value.truncated)
          ) : (
            <>
              {item.source === 'AGENT' ? 'Shared Agent metric response' : 'Observation response'}: state {value.observationState}.
              Freshness {value.freshness}.
              {value.truncated ? ' Core truncated this window to the latest observations.' : ''}
              {value.qualityNote ? ` ${value.qualityNote}` : ''}
            </>
          )}
        </p>
        {item.source === 'AGENT' && !demoMode ? (
          <p>
            Core returns Agent network observations for all interfaces of this device together.
            This chart shows only returned observations labeled for {item.interfaceName}.
          </p>
        ) : null}
        {!latest ? (
          <p role="status">
            {demoMode
              ? 'No data in the last hour.'
              : 'No observations for this interface were returned in this window. This is not a zero reading.'}
          </p>
        ) : (
          <>
            <p>
              {isStatus ? 'Operational status' : 'Raw cumulative bytes'}. Scale {plot.min} to {plot.max}.
              {' '}Latest {display(latest.value)} at {latest.timestamp}.
            </p>
            <svg
              className="device-chart__svg"
              viewBox={`-6 -6 ${WIDTH + 12} ${HEIGHT + 12}`}
              role="img"
              aria-label={`${interfaceLabel(item)}, ${interfaceMetricLabel(metric)}. Latest ${display(latest.value)}.`}
            >
              {[...groups.entries()].map(([sensor, coordinates]) =>
                coordinates.length > 1 ? (
                  <polyline
                    key={sensor}
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    points={coordinates.map((c) => `${c.x},${c.y}`).join(' ')}
                  />
                ) : null,
              )}
              {plot.coordinates.map((coordinate, index) => (
                <circle
                  key={`${coordinate.point.timestamp}-${index}`}
                  cx={coordinate.x}
                  cy={coordinate.y}
                  r={plot.coordinates.length === 1 ? 4 : 2}
                  fill="currentColor"
                >
                  <title>{`${coordinate.point.timestamp}: ${display(coordinate.point.value)}`}</title>
                </circle>
              ))}
            </svg>
            {groups.size > 1 ? <p>Observations from {groups.size} sensors are drawn as separate lines.</p> : null}
            {imperfect > 0 ? (
              <p>
                {imperfect} displayed {demoMode ? 'samples' : 'observations'} have unknown or degraded quality.
              </p>
            ) : null}
          </>
        )}
        <p>{value.points.length} points shown for this interface.</p>
      </>
    );
  };

  return (
    <section className="device-chart" aria-label="Interface charts">
      <h3>Interface charts</h3>
      {inventory.kind === 'loading' ? <p role="status">{demoMode ? 'Loading interfaces...' : 'Reading stored interfaces from Core.'}</p> : null}
      {inventory.kind === 'failed' ? <p role="alert">{inventory.message} No interface chart is shown.</p> : null}
      {data && data.items.length === 0 ? (
        <p role="status">
          {demoMode
            ? 'No interface telemetry recorded in the last hour.'
            : 'Core returned no stored interface observations for this device in the last hour.'}
        </p>
      ) : null}
      {data && item && metric ? (
        <>
          <label>
            Interface
            <select
              value={interfaceKey(item)}
              onChange={(event) => {
                if (event.target.value === interfaceKey(item)) return;
                setSeries({ kind: 'loading' });
                setSelectedKey(event.target.value);
                setSelectedMetric('');
              }}
            >
              {data.items.map((candidate) => (
                <option key={interfaceKey(candidate)} value={interfaceKey(candidate)}>
                  {interfaceLabel(candidate)}
                </option>
              ))}
            </select>
          </label>
          <label>
            Interface metric
            <select
              value={metric.metricId}
              onChange={(event) => {
                if (event.target.value === metric.metricId) return;
                setSeries({ kind: 'loading' });
                setSelectedMetric(event.target.value);
              }}
            >
              {item.metrics.map((candidate) => (
                <option key={candidate.metricId} value={candidate.metricId}>
                  {interfaceMetricLabel(candidate)}
                </option>
              ))}
            </select>
          </label>
          <p>
            {demoMode
              ? `Observed from ${data.from} to ${data.to}.`
              : `Interfaces observed in stored telemetry from ${data.from} to ${data.to}. SNMP ifIndex values are protocol indexes and can change.`}
            {data.truncated ? demoInterfaceTruncationNotice(demoMode) : ''}
          </p>
          {renderSeries()}
        </>
      ) : null}
    </section>
  );
};
