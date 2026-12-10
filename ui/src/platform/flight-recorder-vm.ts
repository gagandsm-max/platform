/**
 * Customer-facing Flight Recorder pin outcome copy.
 * Definitive "nothing was saved" is reserved for proven pre-execution rejections.
 * Transport/5xx/parse failures after POST may have committed — outcome is unconfirmed.
 */

import type { CoreFailure } from './core-api-http.js';
import { technicalSummary } from './provisioning-vm.js';

export type PinOutcomeTone = 'success' | 'error';

export interface PinOutcomeCopy {
  readonly tone: PinOutcomeTone;
  readonly message: string;
  readonly technical: string | null;
  readonly shouldRefresh: boolean;
}

/** Pre-execution rejections where Core did not accept the pin write. */
export function isProvenPinRejection(failure: CoreFailure): boolean {
  return failure.kind === 'forbidden'
    || failure.kind === 'unauthenticated'
    || failure.kind === 'not-found'
    || failure.kind === 'invalid-input';
}

export function pinFailureOutcome(failure: CoreFailure): PinOutcomeCopy {
  const technical = technicalSummary(failure);
  if (failure.kind === 'forbidden' || failure.kind === 'unauthenticated') {
    return {
      tone: 'error',
      message: 'Your role does not allow pinning flight-recorder evidence (incidents.manage). Nothing was saved.',
      technical,
      shouldRefresh: false,
    };
  }
  if (failure.kind === 'not-found') {
    return {
      tone: 'error',
      message: 'Flight Recorder is not available on this Core for the browser session. Nothing was saved.',
      technical,
      shouldRefresh: false,
    };
  }
  if (failure.kind === 'invalid-input') {
    return {
      tone: 'error',
      message: 'The pin request was rejected before Core accepted it. Nothing was saved.',
      technical,
      shouldRefresh: false,
    };
  }
  // unavailable / invalid-response / conflict / etc. — write may already have committed.
  return {
    tone: 'error',
    message: 'Pin outcome is unconfirmed. The evidence window may already be saved. Refresh pinned windows before retrying — another pin can create a second durable window.',
    technical,
    shouldRefresh: true,
  };
}
