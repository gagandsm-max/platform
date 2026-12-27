/**
 * Chart geometry for metric observation series. Plots measured values only:
 * missing samples are skipped (never interpolated to zero) and Counter64 series are
 * converted to per-second rates with exact BigInt deltas; a decreasing counter is a
 * reset/wrap and starts a new path segment instead of producing a negative rate.
 * Core returns stored rows only, so a collection outage leaves no rows at all: an interval
 * longer than OUTAGE_INTERVAL_FACTOR x the median sample interval also starts a new segment
 * and is never averaged into a counter rate.
 */

import { isExactCounter64Decimal, type MetricObservationItem, type MetricValueKind } from './metric-observations.js';

export interface ChartPoint {
  readonly x: number;
  readonly y: number;
  readonly value: number;
  readonly timestamp: string;
  /** True when the line must not connect this point to the previous one. */
  readonly gapBefore: boolean;
}

export interface ChartSeriesOption {
  /** Stable key from the sorted observation labels, e.g. "device=eth0". */
  readonly key: string;
  readonly sampleCount: number;
}

export type MetricChart =
  | { readonly kind: 'insufficient'; readonly plottable: number }
  | { readonly kind: 'multi-series'; readonly series: readonly ChartSeriesOption[] }
  | {
      readonly kind: 'series';
      readonly points: readonly ChartPoint[];
      readonly path: string;
      readonly min: number;
      readonly max: number;
      readonly skipped: number;
      readonly resets: number;
      readonly unitSuffix: '' | '/s';
      readonly firstTimestamp: string;
      readonly lastTimestamp: string;
    };

const OUTAGE_INTERVAL_FACTOR = 2;

/** Interval above which consecutive rows are treated as a collection outage; null when undeterminable. */
function outageThresholdMs(items: readonly MetricObservationItem[]): number | null {
  const times = items.map((item) => Date.parse(item.timestamp)).filter((t) => !Number.isNaN(t));
  const intervals: number[] = [];
  for (let i = 1; i < times.length; i += 1) {
    if (times[i] > times[i - 1]) intervals.push(times[i] - times[i - 1]);
  }
  if (intervals.length < 2) {
    return null;
  }
  intervals.sort((a, b) => a - b);
  const mid = Math.floor(intervals.length / 2);
  const median = intervals.length % 2 === 1 ? intervals[mid] : (intervals[mid - 1] + intervals[mid]) / 2;
  return median * OUTAGE_INTERVAL_FACTOR;
}

interface Sample {
  readonly t: number;
  readonly timestamp: string;
  readonly value: number;
  readonly gapBefore: boolean;
}

export function seriesKeyOf(item: MetricObservationItem): string {
  if (!item.labels) {
    return '';
  }
  return Object.keys(item.labels)
    .sort()
    .map((name) => `${escapeKeyPart(name)}=${escapeKeyPart(String(item.labels?.[name]))}`)
    .join(',');
}

function escapeKeyPart(part: string): string {
  return part.replace(/[\\=,]/g, (ch) => `\\${ch}`);
}

function numericSamples(items: readonly MetricObservationItem[]): { samples: Sample[]; skipped: number } {
  const samples: Sample[] = [];
  const outageMs = outageThresholdMs(items);
  let skipped = 0;
  let gapPending = false;
  let lastT: number | null = null;
  for (const item of items) {
    const t = Date.parse(item.timestamp);
    const outage = outageMs !== null && lastT !== null && !Number.isNaN(t) && t - lastT > outageMs;
    if (!Number.isNaN(t)) lastT = t;
    if (typeof item.value !== 'number' || !Number.isFinite(item.value) || Number.isNaN(t)) {
      skipped += 1;
      gapPending = samples.length > 0;
      continue;
    }
    samples.push({ t, timestamp: item.timestamp, value: item.value, gapBefore: gapPending || (outage && samples.length > 0) });
    gapPending = false;
  }
  return { samples, skipped };
}

function counterRateSamples(
  items: readonly MetricObservationItem[],
): { samples: Sample[]; skipped: number; resets: number } {
  const samples: Sample[] = [];
  let skipped = 0;
  let resets = 0;
  const outageMs = outageThresholdMs(items);
  let previous: { t: number; value: bigint } | null = null;
  let gapPending = false;
  for (const item of items) {
    const t = Date.parse(item.timestamp);
    if (previous && outageMs !== null && !Number.isNaN(t) && t - previous.t > outageMs) {
      gapPending = true;
      previous = null;
    }
    if (item.counterValue == null || !isExactCounter64Decimal(item.counterValue) || Number.isNaN(t)) {
      skipped += 1;
      gapPending = gapPending || previous != null;
      previous = null;
      continue;
    }
    const value = BigInt(item.counterValue);
    if (previous) {
      const seconds = (t - previous.t) / 1000;
      if (value < previous.value) {
        resets += 1;
        gapPending = true;
      } else if (seconds > 0) {
        samples.push({
          t,
          timestamp: item.timestamp,
          value: Number(value - previous.value) / seconds,
          gapBefore: gapPending,
        });
        gapPending = false;
      }
    }
    previous = { t, value };
  }
  return { samples, skipped, resets };
}

/**
 * Agent dimensional metrics (interface/device/mount/zone) share one metric id and differ
 * only by labels; series are never mixed. With several series a {@code seriesKey} is required.
 */
export function buildMetricChart(
  items: readonly MetricObservationItem[],
  valueKind: MetricValueKind,
  size: { readonly width: number; readonly height: number },
  seriesKey?: string,
): MetricChart {
  const counts = new Map<string, number>();
  for (const item of items) {
    const key = seriesKeyOf(item);
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  if (counts.size > 1 && (seriesKey === undefined || !counts.has(seriesKey))) {
    return {
      kind: 'multi-series',
      series: [...counts.entries()]
        .sort(([a], [b]) => a.localeCompare(b))
        .map(([key, sampleCount]) => ({ key, sampleCount })),
    };
  }
  const selected = counts.size > 1 ? items.filter((item) => seriesKeyOf(item) === seriesKey) : items;
  const ordered = [...selected].sort((a, b) => Date.parse(a.timestamp) - Date.parse(b.timestamp));
  const counter = valueKind === 'COUNTER64';
  const { samples, skipped, resets } = counter
    ? counterRateSamples(ordered)
    : { ...numericSamples(ordered), resets: 0 };
  if (samples.length < 2) {
    return { kind: 'insufficient', plottable: samples.length };
  }
  const t0 = samples[0].t;
  const t1 = samples[samples.length - 1].t;
  const values = samples.map((sample) => sample.value);
  const min = Math.min(...values);
  const max = Math.max(...values);
  const points = samples.map((sample) => ({
    x: t1 === t0 ? 0 : ((sample.t - t0) / (t1 - t0)) * size.width,
    y: max === min ? size.height / 2 : size.height - ((sample.value - min) / (max - min)) * size.height,
    value: sample.value,
    timestamp: sample.timestamp,
    gapBefore: sample.gapBefore,
  }));
  const path = points
    .map((point, index) => `${index === 0 || point.gapBefore ? 'M' : 'L'}${point.x.toFixed(1)},${point.y.toFixed(1)}`)
    .join(' ');
  return {
    kind: 'series',
    points,
    path,
    min,
    max,
    skipped,
    resets,
    unitSuffix: counter ? '/s' : '',
    firstTimestamp: samples[0].timestamp,
    lastTimestamp: samples[samples.length - 1].timestamp,
  };
}
