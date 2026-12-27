/**
 * UI-055 Alert Console view-model. Never synthesizes alert rows or incident correlation.
 * Missing/malformed quality metadata must never imply an available store or authoritative zero.
 */

import { coverageLabel, freshnessLabel, qualityReasonLabel } from './customer-labels.js';
import type { PageStateKind } from './screen-state.js';

export type AlertConsoleUnsupported =
  | 'Incident correlation / merge'
  | 'Source-event store reads'
  | 'Alert policy lifecycle (BACKTEST/SHADOW)';

/** Alert lifecycle actions are attempted against the Core and report their own availability. */
export const ALERT_CONSOLE_UNSUPPORTED: readonly AlertConsoleUnsupported[] = [
  'Incident correlation / merge',
  'Source-event store reads',
  'Alert policy lifecycle (BACKTEST/SHADOW)',
] as const;

export type AlertConsoleRow = {
  readonly alertId: string;
  readonly alertKey: string;
  readonly entityId: string;
  readonly severity: string;
  readonly confidence: string;
  readonly lifecycleState: string;
  readonly semanticState: string;
  readonly firstFiredAt: string | null;
  readonly lastEvaluatedAt: string | null;
  readonly incidentId: string | null;
  readonly sourceKind: string;
  readonly version: number;
  /** Overlay flags such as MUTED, as reported by the Core; absent when not reported. */
  readonly overlayFlags?: readonly string[];
  /** Display name from the authorized entity read; null when unresolved. */
  readonly entityName?: string | null;
};

export type AlertConsoleVm = {
  readonly uiCode: 'UI-055';
  readonly workspaceId: 'ui-055';
  readonly capabilityStatus: 'PENDING_BACKEND' | 'INTEGRATED';
  readonly bindingOnly: boolean;
  readonly presentationState: PageStateKind;
  readonly dataBound: boolean;
  readonly storeAvailable: boolean;
  readonly correlationAvailable: boolean;
  readonly sourceEventStoreAvailable: boolean;
  readonly qualityReason: string | null;
  readonly freshness: string | null;
  readonly coverage: string | null;
  readonly collectionRevision: string | null;
  readonly rows: readonly AlertConsoleRow[];
  readonly discardedMalformedCount: number;
  readonly authoritativeEmpty: boolean;
  readonly tenantId: string | null;
  /** True when the server reported more rows than this page holds. */
  readonly hasMore: boolean;
  readonly unsupported: readonly AlertConsoleUnsupported[];
  readonly filters: {
    readonly state: string;
    readonly severity: string;
    /** Exact Core overlay flag when a workspace tab maps to OP-ALERT-LIST overlay=. */
    readonly overlay?: string;
  };
  readonly evidenceLabel: string;
};

/**
 * Map UI-055 workspace tabs onto reviewed OP-ALERT-LIST filters only.
 * Suppressed/Maintenance use exact overlay enum strings Core filters on — no OR invention.
 */
export function alertConsoleFiltersForTab(tab: string): { readonly state: string; readonly overlay: string } {
  switch (tab) {
    case 'Unacknowledged':
      return { state: 'NEW', overlay: '' };
    case 'Assigned':
      return { state: 'ASSIGNED', overlay: '' };
    case 'Suppressed':
      return { state: '', overlay: 'SUPPRESSED_DEPENDENCY' };
    case 'Maintenance':
      return { state: '', overlay: 'SUPPRESSED_MAINTENANCE' };
    case 'All':
    default:
      return { state: '', overlay: '' };
  }
}

/**
 * Tabs that pin OP-ALERT-LIST lifecycle/overlay filters must not let Clear severity
 * or the lifecycle selector replace that tab contract with an unconstrained All query.
 */
export function alertConsoleTabPinsLifecycle(tab: string): boolean {
  return tab === 'Unacknowledged'
    || tab === 'Assigned'
    || tab === 'Suppressed'
    || tab === 'Maintenance';
}

export type AlertConsoleVmInput = {
  readonly capabilityStatus?: 'PENDING_BACKEND' | 'INTEGRATED';
  readonly bindingOnly?: boolean;
  readonly dataBound?: boolean;
  readonly storeAvailable?: boolean;
  readonly correlationAvailable?: boolean;
  readonly sourceEventStoreAvailable?: boolean;
  readonly qualityReason?: string | null;
  readonly freshness?: string | null;
  readonly coverage?: string | null;
  readonly collectionRevision?: string | null;
  readonly rows?: readonly AlertConsoleRow[];
  readonly discardedMalformedCount?: number;
  readonly tenantId?: string | null;
  readonly hasMore?: boolean;
  readonly filters?: { readonly state?: string; readonly severity?: string; readonly overlay?: string };
  readonly evidenceLabel?: string;
  readonly presentationState?: PageStateKind;
};

/**
 * Visible evidence-quality summary. Must remain visible for populated rows when
 * quality is STORAGE_ONLY / UNEVALUATED — not only when PageState is non-normal.
 */
export function alertConsoleVisibleQualitySummary(vm: Pick<
  AlertConsoleVm,
  'dataBound' | 'qualityReason' | 'freshness' | 'coverage' | 'collectionRevision'
>): string | null {
  if (!vm.dataBound) {
    return null;
  }
  const parts: string[] = [];
  if (vm.qualityReason) {
    parts.push(`Evidence quality reason: ${vm.qualityReason}`);
  }
  if (vm.coverage) {
    parts.push(`coverage ${vm.coverage}`);
  }
  if (vm.freshness) {
    parts.push(`freshness ${vm.freshness}`);
  }
  if (vm.collectionRevision) {
    parts.push(`collection revision ${vm.collectionRevision}`);
  }
  return parts.length > 0 ? `${parts.join('; ')}.` : null;
}

/** Primary customer-language quality line; raw codes stay in {@link alertConsoleVisibleQualitySummary}. */
export function alertConsoleCustomerQualitySummary(vm: Pick<
  AlertConsoleVm,
  'dataBound' | 'qualityReason' | 'freshness' | 'coverage'
>): string | null {
  if (!vm.dataBound) {
    return null;
  }
  const parts = [`Alert evaluation: ${coverageLabel(vm.coverage)}.`, `Data: ${freshnessLabel(vm.freshness)}.`];
  if (vm.qualityReason) {
    parts.push(`${qualityReasonLabel(vm.qualityReason)}.`);
  }
  return parts.join(' ');
}

/**
 * Empty-row copy must never claim authoritative empty when the store is unavailable.
 */
export function alertConsoleEmptyRowsMessage(vm: Pick<
  AlertConsoleVm,
  'storeAvailable' | 'authoritativeEmpty'
>): string {
  if (!vm.storeAvailable) {
    return 'No alert rows. Store unavailable — this is not an authoritative empty result.';
  }
  if (vm.authoritativeEmpty) {
    return 'No alerts match the current filters. The alert store is available, so this is an authoritative empty result.';
  }
  return 'No alert rows. Empty is not authoritative while store availability or row integrity is unresolved.';
}

export function buildAlertConsoleVm(input: AlertConsoleVmInput = {}): AlertConsoleVm {
  const capabilityStatus = input.capabilityStatus ?? 'PENDING_BACKEND';
  const bindingOnly = input.bindingOnly !== false;
  const dataBound = input.dataBound === true;
  const rows = dataBound ? (input.rows ?? []) : [];
  const discardedMalformedCount = dataBound ? Math.max(0, input.discardedMalformedCount ?? 0) : 0;
  // storeAvailable requires an explicit true from validated quality metadata.
  const storeAvailable = dataBound && input.storeAvailable === true;
  const correlationAvailable = dataBound && input.correlationAvailable === true;
  const sourceEventStoreAvailable = dataBound && input.sourceEventStoreAvailable === true;
  const authoritativeEmpty = storeAvailable && rows.length === 0 && discardedMalformedCount === 0;

  let presentationState: PageStateKind = input.presentationState
    ?? (dataBound
      ? (!storeAvailable
        ? 'source-unavailable'
        : discardedMalformedCount > 0
          ? (rows.length === 0 ? 'error' : 'partial')
          : (rows.length === 0 ? 'empty' : 'normal'))
      : 'source-unavailable');

  if (!dataBound && presentationState === 'normal') {
    presentationState = 'source-unavailable';
  }
  if (dataBound && !storeAvailable && presentationState === 'empty') {
    presentationState = 'source-unavailable';
  }
  if (dataBound && discardedMalformedCount > 0 && rows.length === 0 && presentationState === 'empty') {
    presentationState = 'error';
  }

  return {
    uiCode: 'UI-055',
    workspaceId: 'ui-055',
    capabilityStatus,
    bindingOnly,
    presentationState,
    dataBound,
    storeAvailable,
    correlationAvailable,
    sourceEventStoreAvailable,
    qualityReason: dataBound ? (input.qualityReason ?? null) : null,
    freshness: dataBound ? (input.freshness ?? null) : null,
    coverage: dataBound ? (input.coverage ?? null) : null,
    collectionRevision: dataBound ? (input.collectionRevision ?? null) : null,
    rows,
    discardedMalformedCount,
    authoritativeEmpty,
    tenantId: input.tenantId ?? null,
    hasMore: dataBound && input.hasMore === true,
    unsupported: ALERT_CONSOLE_UNSUPPORTED,
    filters: {
      state: input.filters?.state ?? '',
      severity: input.filters?.severity ?? '',
      overlay: input.filters?.overlay ?? '',
    },
    evidenceLabel: input.evidenceLabel
      ?? (dataBound
        ? (storeAvailable
          ? 'Alerts read from the alert store for your tenant.'
          : 'The response did not confirm that the alert store is available.')
        : 'Alerts are not connected for this session.'),
  };
}
