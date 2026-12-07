import type {
  HealthOverviewBuildInput,
  HealthOverviewPresentationState,
  HealthOverviewStateCopy,
} from './types.js';

export const HEALTH_OVERVIEW_PRESENTATION_STATES: readonly HealthOverviewPresentationState[] = [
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
  'source-unavailable',
  'unknown',
  'no-data',
] as const;

export const HEALTH_OVERVIEW_STATE_LABELS: Readonly<
  Record<HealthOverviewPresentationState, string>
> = {
  loading: 'Loading',
  empty: 'Nothing in scope',
  partial: 'Partial evidence',
  stale: 'Stale data',
  'permission-restricted': 'Permission restricted',
  'not-licensed': 'Not licensed',
  'query-limited': 'Query limited',
  error: 'Error',
  'monitoring-degraded': 'Monitoring degraded',
  normal: 'Data available',
  'source-unavailable': 'Source unavailable',
  unknown: 'Unknown',
  'no-data': 'No data reported',
};

const baseEvidence = (
  domain: 'Network' | 'Infrastructure',
  input: HealthOverviewBuildInput,
): string[] => {
  const bindingNote = !input.dataBound
    ? `${domain} health is not connected until a tenant-scoped Core read API is bound.`
    : input.evidenceClass === 'LIVE_AUTHORIZED_CORE'
      ? `${domain} health values come from the authenticated, tenant-scoped health query. Panels without measured evidence say so explicitly.`
      : `${domain} health is showing a bound provider data-state from a controlled fixture; it is not live customer telemetry.`;
  const evidence = [
    bindingNote,
    'Access is enforced by the server for your tenant and role; on-screen filtering is not access control.',
    'Missing collector or telemetry evidence must not be presented as device or host down.',
  ];
  if (input.affectedSource) {
    evidence.push(`Affected source: ${input.affectedSource}`);
  }
  if (input.correlationId) {
    evidence.push(`Correlation ID: ${input.correlationId}`);
  }
  if (input.errorId) {
    evidence.push(`Error ID: ${input.errorId}`);
  }
  return evidence;
};

/** Recovery controls stay non-interactive until Core handlers exist (#105). */
const recoveryNotInteractive =
  'Retry and platform diagnostics remain non-interactive until Core recovery handlers are bound.';

export const buildHealthOverviewStateCopy = (
  domain: 'Network' | 'Infrastructure',
  kind: HealthOverviewPresentationState,
  input: HealthOverviewBuildInput = {},
): HealthOverviewStateCopy => {
  const evidence = baseEvidence(domain, input);
  const subject =
    domain === 'Network' ? 'network device and interface monitoring' : 'Linux host and infrastructure monitoring';

  switch (kind) {
    case 'loading':
      return {
        kind,
        title: `Loading ${domain.toLowerCase()} health`,
        explanation: `Requesting authorized ${subject} evidence. No operational conclusion is drawn while the query is in flight.`,
        nextAction: 'Wait for the bounded server query to complete. Cancel/retry controls appear only when Core recovery handlers are bound.',
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'empty':
      return {
        kind,
        title: 'Nothing in scope',
        explanation: `The health source answered and no ${subject} rows exist in your authorized scope. This is an authoritative empty result, not an outage.`,
        nextAction: `Confirm that devices and hosts are onboarded and assigned to monitoring. ${recoveryNotInteractive}`,
        evidence,
        // No interactive Retry until Core handlers exist (#105).
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'partial':
      return {
        kind,
        title: 'Partial evidence',
        explanation: `Some ${subject} sources returned incomplete evidence. Incomplete panels remain visible and labelled; missing sources are not treated as target failure.`,
        nextAction: `Inspect the affected Sensor/Agent source before asserting resource health. ${recoveryNotInteractive}`,
        evidence: [
          ...evidence,
          input.affectedSource
            ? `Partial source identified: ${input.affectedSource}`
            : 'The affected source was not identified in this response.',
        ],
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'stale':
      return {
        kind,
        title: 'Stale data',
        explanation: `Last-known ${subject} evidence is older than its freshness window. Stale evidence stays visible and labelled; it is never shown as a healthy zero.`,
        nextAction: `Investigate collector lag, then reload this view. ${recoveryNotInteractive}`,
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'permission-restricted':
      return {
        kind,
        title: 'Permission restricted',
        explanation: `Your account cannot view this ${domain.toLowerCase()} health scope.`,
        nextAction: 'Request the required workspace permission from an authorized administrator.',
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'not-licensed':
      return {
        kind,
        title: 'Not licensed',
        explanation: `This ${domain.toLowerCase()} health capability is not included in your current licence.`,
        nextAction: 'Review licence entitlement with an authorized administrator.',
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'query-limited':
      return {
        kind,
        title: 'Query limited',
        explanation: `The ${domain.toLowerCase()} health query reached its row limit. Results are truncated to keep large estates responsive.`,
        nextAction: `Narrow the site or group scope. ${recoveryNotInteractive}`,
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'error':
      return {
        kind,
        title: `${domain} health query error`,
        explanation: `The ${subject} request failed. No device or host down conclusion is inferred from this transport/query failure alone.`,
        nextAction: `Retain correlation/error identifiers for support. ${recoveryNotInteractive}`,
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'monitoring-degraded':
      return {
        kind,
        title: 'Monitoring degraded',
        explanation: `Collector or telemetry quality for ${subject} is degraded. Degraded monitoring is not the same as a device or host being down.`,
        nextAction: `Inspect Sensor/Agent health and evidence quality before changing operational severity. ${recoveryNotInteractive}`,
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'normal':
      return {
        kind,
        title: 'Data available / query normal',
        explanation: `Authorized ${subject} query completed normally. Data available / query normal is not a DEVICE_UP, HOST_UP, availability-success, or healthy-metrics claim; per-entity operational status requires corroborating source evidence.`,
        nextAction: `Inspect entity evidence rows and collector freshness before asserting target health. ${recoveryNotInteractive}`,
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'source-unavailable':
      return {
        kind,
        title: 'Source unavailable',
        explanation: `Health evidence for ${subject} is not available from the server. No metrics, alerts or availability are shown in its place.`,
        nextAction: 'Sign in, or ask an administrator to confirm the health service is running for your tenant.',
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'no-data':
      return {
        kind,
        title: 'No data reported',
        explanation: `The health source is connected but has no evidence for ${subject} yet. No data is not the same as down or healthy.`,
        nextAction: `Confirm that devices and hosts are onboarded and that collection has started. ${recoveryNotInteractive}`,
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    case 'unknown':
      return {
        kind,
        title: 'Unknown health evidence',
        explanation: `Evidence for ${subject} is insufficient to classify its operational state. Unknown is shown explicitly and is never treated as down.`,
        nextAction: `Gather corroborating collector and reachability evidence before asserting failure. ${recoveryNotInteractive}`,
        evidence,
        retryAvailable: false,
        diagnosticAvailable: false,
      };
    default: {
      const _exhaustive: never = kind;
      return _exhaustive;
    }
  }
};

/**
 * Default unbound presentation for PENDING_BACKEND health overviews.
 * Capability integration alone never implies Normal.
 */
export const resolveUnboundHealthPresentation = (
  capabilityStatus: 'PENDING_BACKEND' | 'INTEGRATED',
  explicit?: HealthOverviewPresentationState,
): HealthOverviewPresentationState => {
  if (explicit) {
    return explicit;
  }
  void capabilityStatus;
  return 'source-unavailable';
};
