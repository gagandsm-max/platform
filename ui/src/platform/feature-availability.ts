/**
 * Customer-facing availability of a product capability, distinct from the data state of a read.
 * live: the capability answered for this session. unconfigured: it works but needs setup first.
 * pending: accepted work is waiting on a server-side step. blocked: a known product boundary
 * prevents it. unavailable: it could not be reached or is not exposed to this account.
 */

import type { CoreFailure } from './core-api-http.js';

export type FeatureAvailability = 'live' | 'unconfigured' | 'pending' | 'blocked' | 'unavailable';

export interface FeatureStatus {
  readonly availability: FeatureAvailability;
  readonly title: string;
  readonly detail: string;
  /** Stable server or boundary code, shown as secondary technical detail only. */
  readonly code: string | null;
}

export const FEATURE_AVAILABILITY_LABEL: Readonly<Record<FeatureAvailability, string>> = {
  live: 'Live',
  unconfigured: 'Needs setup',
  pending: 'Pending',
  blocked: 'Blocked',
  unavailable: 'Unavailable',
};

/** Known delivered-backend boundaries. Each is a source fact, not a guess about the running Core. */
export type KnownBoundary = 'recurring-execution' | 'provisioning-preflight';

const BOUNDARIES: Readonly<Record<KnownBoundary, FeatureStatus>> = {
  'recurring-execution': {
    availability: 'blocked',
    title: 'Recurring collection is not running yet',
    detail: 'Monitoring assignments are saved, but scheduled collection on Sensors cannot start until execution admission is enabled on the Core. No collected values are shown in its place.',
    code: 'SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE',
  },
  'provisioning-preflight': {
    availability: 'pending',
    title: 'Waiting for pre-activation checks',
    detail: 'Approved devices stay in provisioning until licence, capacity and profile checks are available. They are not actively monitored yet.',
    code: 'PENDING_PREFLIGHT',
  },
};

export function knownBoundary(boundary: KnownBoundary): FeatureStatus {
  return BOUNDARIES[boundary];
}

/**
 * Availability of a capability from the outcome of its first read.
 * Route-level permission denials are concealed as 404 by the Core, so a 404 cannot distinguish
 * "not exposed to the browser on this Core" from "not permitted"; the copy says both.
 */
export function availabilityFromRead(capability: string, failure: CoreFailure | null): FeatureStatus {
  if (!failure) {
    return { availability: 'live', title: `${capability} is live`, detail: 'Read from your Core for this session.', code: null };
  }
  switch (failure.kind) {
    case 'not-found':
      return {
        availability: 'unavailable',
        title: `${capability} is not available here`,
        detail: 'Your Core did not expose this capability to your browser session. It may not be enabled on this Core yet, or your account may not be permitted to use it. Nothing is shown in its place.',
        code: failure.code,
      };
    case 'forbidden':
      return {
        availability: 'unavailable',
        title: `You do not have access to ${capability.toLowerCase()}`,
        detail: 'Ask an administrator for the required permission. Nothing is shown in its place.',
        code: failure.code,
      };
    case 'unauthenticated':
      return { availability: 'unavailable', title: 'Your session has ended', detail: 'Sign in again to continue.', code: failure.code };
    default:
      return {
        availability: 'unavailable',
        title: `${capability} could not be reached`,
        detail: 'The Core did not answer as expected. Try again; nothing is shown in its place.',
        code: failure.code,
      };
  }
}
