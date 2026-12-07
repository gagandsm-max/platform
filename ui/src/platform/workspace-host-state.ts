/**
 * Capability availability is independent of authoritative screen/data state.
 * Integrating a backend capability does not imply Normal telemetry, freshness, or health.
 */

import type { BackendCapabilityStatus } from './workspace-registry.js';

/**
 * Data state when no live query/data-state provider is bound. An unbound provider is a
 * source that is not connected, never an empty estate and never `normal` — including INTEGRATED.
 */
export const foundationDataStateForCapability = (
  _capability: BackendCapabilityStatus,
): 'source-unavailable' => 'source-unavailable';

export const capabilityImpliesNormalDataState = (
  capability: BackendCapabilityStatus,
): boolean => {
  void capability;
  return false;
};

/** Deterministic HTML-safe tab id: workspace stable id + tab index (never display label). */
export const workspaceTabDomId = (workspaceId: string, tabIndex: number): string => {
  if (!/^[a-z0-9-]+$/i.test(workspaceId)) {
    throw new Error(`Unsafe workspace id for DOM id: ${workspaceId}`);
  }
  if (!Number.isInteger(tabIndex) || tabIndex < 0) {
    throw new Error(`Unsafe tab index for DOM id: ${tabIndex}`);
  }
  return `workspace-tab-${workspaceId}-${tabIndex}`;
};

export const workspaceTabPanelDomId = (workspaceId: string, tabIndex: number): string =>
  `workspace-tabpanel-${workspaceId}-${tabIndex}`;


export type WorkspaceTabNavigationKey = 'ArrowLeft' | 'ArrowRight' | 'Home' | 'End';

/**
 * WAI-ARIA horizontal tab-list navigation with wrap-around.
 * Returns the current index for unsupported/invalid input rather than inventing state.
 */
export const nextWorkspaceTabIndex = (
  currentIndex: number,
  tabCount: number,
  key: string,
): number => {
  if (!Number.isInteger(currentIndex) || !Number.isInteger(tabCount) || tabCount <= 0) {
    return currentIndex;
  }

  const boundedCurrent = Math.min(Math.max(currentIndex, 0), tabCount - 1);
  if (key === 'Home') {
    return 0;
  }
  if (key === 'End') {
    return tabCount - 1;
  }
  if (key === 'ArrowRight') {
    return (boundedCurrent + 1) % tabCount;
  }
  if (key === 'ArrowLeft') {
    return (boundedCurrent - 1 + tabCount) % tabCount;
  }
  return boundedCurrent;
};

export type WorkspaceAvailability = 'live' | 'fixture' | 'sign-in' | 'pending' | 'unavailable' | 'loading';

type AvailabilityEvidenceClass = 'CONTROLLED_FIXTURE' | 'LIVE_AUTHORIZED_CORE';

/**
 * Header availability badge: "live" only when the session is a live Core session and the
 * content actually displayed (when known) is live evidence. Non-live surfaces fail closed.
 */
export const workspaceAvailability = (input: {
  readonly liveSurface: boolean;
  readonly capabilityPending: boolean;
  readonly evidenceClass: AvailabilityEvidenceClass | null;
  readonly displayedEvidenceClass?: AvailabilityEvidenceClass | null;
  readonly sourceUnavailable?: boolean;
  readonly displayLoading?: boolean;
}): WorkspaceAvailability => {
  if (!input.liveSurface) {
    return 'pending';
  }
  if (input.evidenceClass === null) {
    return 'sign-in';
  }
  if (input.evidenceClass !== 'LIVE_AUTHORIZED_CORE' || input.displayedEvidenceClass === 'CONTROLLED_FIXTURE') {
    return 'fixture';
  }
  if (input.sourceUnavailable) {
    return 'unavailable';
  }
  return input.displayLoading ? 'loading' : 'live';
};
