/**
 * Shared customer data-state semantics for every workspace (Platform_09 §3.2).
 * An unbound or unavailable provider is never an empty estate; NO_DATA is never zero or down.
 */

import type { PageStateKind } from './screen-state.js';

export type ReadOutcome = 'ok' | 'unauthenticated' | 'forbidden' | 'not-found' | 'unavailable' | 'error';

export interface DataStateInput {
  readonly loading?: boolean;
  /** A read path exists for this session. */
  readonly bound: boolean;
  readonly outcome?: ReadOutcome;
  /** Authoritative item count of a list result. */
  readonly itemCount?: number | null;
  /** Single-value measurement: absent, measured zero, or a non-zero value. */
  readonly measured?: 'none' | 'zero' | 'value';
  readonly freshness?: string | null;
  readonly coverage?: string | null;
  readonly semanticState?: string | null;
  readonly truncated?: boolean;
}

export type CustomerDataState = Extract<
  PageStateKind,
  | 'loading'
  | 'empty'
  | 'source-unavailable'
  | 'stale'
  | 'partial'
  | 'permission-restricted'
  | 'session-expired'
  | 'no-data'
  | 'measured-zero'
  | 'not-found'
  | 'error'
  | 'normal'
>;

export const CUSTOMER_DATA_STATES: readonly CustomerDataState[] = [
  'loading',
  'empty',
  'source-unavailable',
  'stale',
  'partial',
  'permission-restricted',
  'session-expired',
  'no-data',
  'measured-zero',
  'not-found',
  'error',
  'normal',
];

const OUTCOME_STATE: Readonly<Record<Exclude<ReadOutcome, 'ok'>, CustomerDataState>> = {
  unauthenticated: 'session-expired',
  forbidden: 'permission-restricted',
  'not-found': 'not-found',
  unavailable: 'source-unavailable',
  error: 'error',
};

/** Only these coverage values make a zero-item result an authoritative empty. */
const COMPLETE_COVERAGE: ReadonlySet<string> = new Set(['FULL', 'COMPLETE']);

export function classifyDataState(input: DataStateInput): CustomerDataState {
  if (input.loading) {
    return 'loading';
  }
  if (!input.bound) {
    return 'source-unavailable';
  }
  const outcome = input.outcome ?? 'ok';
  if (outcome !== 'ok') {
    return OUTCOME_STATE[outcome];
  }
  if (input.semanticState === 'NO_DATA' || input.freshness === 'MISSING' || input.measured === 'none') {
    return 'no-data';
  }
  if (input.freshness === 'STALE') {
    return 'stale';
  }
  if (input.coverage === 'PARTIAL' || input.truncated) {
    return 'partial';
  }
  if (input.coverage === 'NONE') {
    return 'no-data';
  }
  if (input.coverage != null && !COMPLETE_COVERAGE.has(input.coverage)) {
    return input.itemCount === 0 ? 'no-data' : 'partial';
  }
  if (input.measured === 'zero') {
    return 'measured-zero';
  }
  if (input.itemCount === 0) {
    return 'empty';
  }
  return 'normal';
}

export interface DataStateCopy {
  readonly title: string;
  readonly message: string;
}

export const DATA_STATE_COPY: Readonly<Record<CustomerDataState, DataStateCopy>> = {
  loading: { title: 'Loading', message: 'Reading the latest data for your tenant.' },
  empty: {
    title: 'Nothing to show',
    message: 'The data source answered and returned no matching records for your tenant. This is an authoritative empty result.',
  },
  'source-unavailable': {
    title: 'Data source not connected',
    message: 'This view has no connected data source for your session, so nothing can be shown. This is not an empty estate.',
  },
  stale: {
    title: 'Data is out of date',
    message: 'The newest data is older than expected. Values are shown with their timestamps and may not reflect current conditions.',
  },
  partial: {
    title: 'Partial data',
    message: 'Only part of the requested data was available. Missing parts are marked; do not read them as zero or healthy.',
  },
  'permission-restricted': {
    title: 'Access restricted',
    message: 'Your role does not allow this view for your tenant. Ask an administrator if you need access.',
  },
  'session-expired': {
    title: 'Session expired',
    message: 'Your sign-in has ended. Sign in again to continue; nothing was changed.',
  },
  'no-data': {
    title: 'No data reported',
    message: 'The source is connected but has not reported measurements for this scope. No data is not the same as down or zero.',
  },
  'measured-zero': {
    title: 'Measured zero',
    message: 'The source reported a measured value of zero.',
  },
  'not-found': {
    title: 'Not found',
    message: 'The requested item does not exist for your tenant, or it has been removed.',
  },
  error: {
    title: 'Could not load',
    message: 'An unexpected error occurred while reading this data. Try again.',
  },
  normal: { title: 'Up to date', message: 'Showing the latest data for your tenant.' },
};
