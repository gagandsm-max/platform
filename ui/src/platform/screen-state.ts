export type ScreenDataState =
  | 'loading'
  | 'empty'
  | 'partial'
  | 'stale'
  | 'permission-restricted'
  | 'not-licensed'
  | 'query-limited'
  | 'error'
  | 'monitoring-degraded'
  | 'normal';

/**
 * Page presentation kinds include Platform_09 §3.2 screen states plus
 * health-overview semantic states (source unavailable / unknown) that must
 * remain distinct from DEVICE_DOWN.
 */
export type PageStateKind =
  | ScreenDataState
  | 'not-found'
  | 'source-unavailable'
  | 'unknown'
  /** Source connected but reported no measurement (server NO_DATA); never zero or down. */
  | 'no-data'
  /** A real measured value of zero, distinct from absent data. */
  | 'measured-zero'
  /** The browser session ended; distinct from a permission restriction. */
  | 'session-expired';

export const REQUIRED_SCREEN_STATES: readonly ScreenDataState[] = [
  'loading',
  'empty',
  'partial',
  'stale',
  'permission-restricted',
  'not-licensed',
  'query-limited',
  'error',
  'monitoring-degraded',
  'normal',
] as const;

export const SCREEN_STATE_LABELS: Readonly<Record<PageStateKind, string>> = {
  loading: 'Loading',
  empty: 'Empty',
  partial: 'Partial Data',
  stale: 'Stale Data',
  'permission-restricted': 'Permission Restricted',
  'not-licensed': 'Not Licensed',
  'query-limited': 'Query Limited',
  error: 'Error',
  'monitoring-degraded': 'Monitoring Degraded',
  normal: 'Normal',
  'not-found': 'Not Found',
  'source-unavailable': 'Source Unavailable',
  unknown: 'Unknown',
  'no-data': 'No Data',
  'measured-zero': 'Measured Zero',
  'session-expired': 'Session Expired',
};

/**
 * Page states that interrupt with assertive live regions.
 * Static unbound `source-unavailable` preview must remain polite/status.
 */
export const isAssertivePageState = (kind: PageStateKind): boolean =>
  kind === 'error' || kind === 'monitoring-degraded';

export interface ScreenStateModel {
  kind: PageStateKind;
  title: string;
  explanation: string;
  evidence?: readonly string[];
  context?: string;
  correlationId?: string;
  errorId?: string;
  affectedSource?: string;
  retryAvailable: boolean;
  diagnosticAvailable?: boolean;
  nextActionText?: string;
}
