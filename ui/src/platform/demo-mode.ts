/**
 * Build-time demo presentation for the 11 January operator demo.
 * Off unless VITE_DEMO_MODE is an explicit on value. Routes stay registered.
 */

import { ALERT_EMPTY_STATE, alertTabPlan } from './alert-read.js';
import { incidentTabPlan } from './incident-read.js';
import { flowTabPlan } from './flow-read.js';
import { ncmDeviceTabPlan } from './ncm-read.js';
import {
  PRIMARY_NAV_DESTINATIONS,
  type PrimaryNavDestination,
  type PrimaryNavPresentationPermission,
} from './primary-navigation.js';
import {
  WORKSPACES,
  type WorkspaceDefinition,
  type WorkspacePresentationPermission,
} from './workspace-registry.js';

declare global {
  interface ImportMeta {
    readonly env?: {
      readonly VITE_DEMO_MODE?: string;
    };
  }
}

export const DEMO_WORKSPACE_IDS = ['ui-009', 'ui-010', 'ui-055', 'ui-056', 'ui-017', 'ui-062', 'ui-063'] as const;

export const DEMO_PRIMARY_NAV_IDS = ['administration'] as const;

export type DemoWorkspaceId = (typeof DEMO_WORKSPACE_IDS)[number];

const DEMO_ID_SET: ReadonlySet<string> = new Set(DEMO_WORKSPACE_IDS);

export const demoPrimaryLabel = (destination: PrimaryNavDestination): string =>
  destination.id === 'administration' ? 'Alert notifications' : destination.label;

export const demoMenuPrimaryDestinations = (
  permissions: ReadonlySet<PrimaryNavPresentationPermission>,
): readonly PrimaryNavDestination[] =>
  DEMO_PRIMARY_NAV_IDS
    .map((id) => PRIMARY_NAV_DESTINATIONS.find((destination) => destination.id === id))
    .filter((destination): destination is PrimaryNavDestination =>
      Boolean(destination && permissions.has(destination.presentationPermission)),
    );

export const demoSearchablePrimaryDestinations = (
  permissions: ReadonlySet<PrimaryNavPresentationPermission>,
  query: string,
): readonly PrimaryNavDestination[] => {
  const pool = demoMenuPrimaryDestinations(permissions);
  const needle = query.trim().toLowerCase();
  if (!needle) return pool;
  return pool.filter((destination) => {
    const haystack = [
      demoPrimaryLabel(destination),
      destination.label,
      destination.path,
      'email webhook smtp alert',
    ]
      .join(' ')
      .toLowerCase();
    return haystack.includes(needle);
  });
};

const ON_VALUES: ReadonlySet<string> = new Set(['1', 'true', 'yes', 'on']);

export const readDemoModeFlag = (): string | undefined => {
  const env = import.meta.env;
  return env ? env.VITE_DEMO_MODE : undefined;
};

/** Unset, empty, and any value other than an explicit on token leave the UI unchanged. */
export const demoModeEnabled = (flag: string | undefined = readDemoModeFlag()): boolean => {
  if (flag === undefined) return false;
  return ON_VALUES.has(flag.trim().toLowerCase());
};

export const isDemoWorkspaceId = (workspaceId: string): workspaceId is DemoWorkspaceId =>
  DEMO_ID_SET.has(workspaceId);

export const demoLandingPath = (): string => {
  const overview = WORKSPACES.find((workspace) => workspace.id === 'ui-009');
  if (!overview) {
    throw new Error('Network Health Overview is missing from the workspace registry');
  }
  return overview.path;
};

export const demoLandingTab = (): string => 'Devices';

export const demoMenuWorkspaces = (
  permissions: ReadonlySet<WorkspacePresentationPermission>,
): readonly WorkspaceDefinition[] =>
  DEMO_WORKSPACE_IDS
    .map((id) => WORKSPACES.find((workspace) => workspace.id === id))
    .filter((workspace): workspace is WorkspaceDefinition =>
      Boolean(workspace && permissions.has(workspace.presentationPermission)),
    );

export const demoSearchableWorkspaces = (
  permissions: ReadonlySet<WorkspacePresentationPermission>,
  query: string,
): readonly WorkspaceDefinition[] => {
  const pool = demoMenuWorkspaces(permissions);
  const needle = query.trim().toLowerCase();
  if (!needle) return pool;
  return pool.filter((workspace) => {
    const haystack = [workspace.label, workspace.domain, workspace.description]
      .join(' ')
      .toLowerCase();
    return haystack.includes(needle);
  });
};

/**
 * Tabs that render a live Core read on this main.
 * ui-009 Devices mounts the device list. Other health tabs are presentation only.
 * ui-010 Overview, Hardware and Interfaces mount device or interface charts.
 * ui-055 tabs follow the alert list filters the read API accepts.
 * ui-056 tabs follow the incident states Core records.
 * ui-062 Overview mounts the backup device status table.
 * ui-063 tabs follow the read-only redacted configuration views.
 */
export const demoVisibleTabs = (
  workspaceId: string,
  tabs: readonly string[],
): readonly string[] => {
  if (workspaceId === 'ui-009') {
    return tabs.filter((tab) => tab === 'Devices');
  }
  if (workspaceId === 'ui-010') {
    return tabs.filter((tab) => tab === 'Overview' || tab === 'Hardware' || tab === 'Interfaces');
  }
  if (workspaceId === 'ui-055') {
    return tabs.filter((tab) => alertTabPlan(tab).kind === 'query');
  }
  if (workspaceId === 'ui-056') {
    return tabs.filter((tab) => incidentTabPlan(tab).kind === 'query');
  }
  if (workspaceId === 'ui-017') {
    return tabs.filter((tab) => tab !== 'Overview' && flowTabPlan(tab).kind === 'query');
  }
  if (workspaceId === 'ui-062') {
    return tabs.filter((tab) => tab === 'Overview');
  }
  if (workspaceId === 'ui-063') {
    return tabs.filter((tab) => ncmDeviceTabPlan(tab).kind !== 'unavailable');
  }
  return tabs;
};

export const demoInitialTab = (workspaceId: string, tabs: readonly string[]): string | undefined => {
  const visible = demoVisibleTabs(workspaceId, tabs);
  if (workspaceId === 'ui-009' && visible.includes(demoLandingTab())) {
    return demoLandingTab();
  }
  return visible[0];
};

export const demoSignedInPath = (path: string, enabled: boolean = demoModeEnabled()): string => {
  if (!enabled) return path;
  const pathOnly = path.split(/[?#]/)[0] || '/';
  if (pathOnly === '/' || pathOnly === '') return demoLandingPath();
  return path;
};

export const demoShellHidesPlaceholderActions = (enabled: boolean = demoModeEnabled()): boolean =>
  enabled;

export const demoHidesUnboundOverviewChrome = (
  enabled: boolean = demoModeEnabled(),
  dataBound: boolean = false,
): boolean => enabled && !dataBound;

export const demoShouldHideEmptyMetricChart = (
  enabled: boolean = demoModeEnabled(),
  pointCount: number = 0,
  error: string | null = null,
): boolean => enabled && !error && pointCount <= 0;

export const demoShouldShowNoHourlyData = (
  enabled: boolean = demoModeEnabled(),
  hasDevices: boolean = false,
  cpuPointCount: number = 0,
  cpuError: string | null = null,
  memoryPointCount: number = 0,
  memoryError: string | null = null,
): boolean =>
  enabled &&
  hasDevices &&
  demoShouldHideEmptyMetricChart(enabled, cpuPointCount, cpuError) &&
  demoShouldHideEmptyMetricChart(enabled, memoryPointCount, memoryError);

export const demoDeviceDetailPath = (
  entityId: string,
  tenantId?: string,
  page?: number,
): string => {
  const base = WORKSPACES.find((workspace) => workspace.id === 'ui-010')?.path ?? '/network-device-detail';
  const trimmedEntity = entityId.trim();
  if (!trimmedEntity) return base;
  const params = new URLSearchParams();
  params.set('entityId', trimmedEntity);
  if (tenantId && tenantId.trim()) {
    params.set('tenantId', tenantId.trim());
  }
  if (page && Number.isInteger(page) && page > 1) {
    params.set('page', String(page));
  }
  return `${base}?${params.toString()}`;
};

export interface DemoDeviceSelection {
  readonly tenantId: string;
  readonly entityId: string;
  readonly page: number;
}

export const readDemoDeviceSelection = (search: string): DemoDeviceSelection => {
  const params = new URLSearchParams(search.startsWith('?') ? search.slice(1) : search);
  const rawPage = Number(params.get('page') ?? '1');
  const page = Number.isInteger(rawPage) && rawPage > 0 ? rawPage : 1;
  return {
    tenantId: (params.get('tenantId') ?? '').trim(),
    entityId: (params.get('entityId') ?? '').trim(),
    page,
  };
};

export const demoSignedInStatusNotice = (enabled: boolean = demoModeEnabled()): string | null =>
  enabled ? null : 'Signed in. The tenant list comes from Core for this account.';

export const demoSignedOutStatusNotice = (enabled: boolean = demoModeEnabled()): string =>
  enabled
    ? 'Signed out. Sign in to view monitoring data.'
    : 'Signed out. Sign in to read tenant data. Core decides access.';

/**
 * Plain-language observation status for demo mode based on state, freshness and truncation.
 * Replaces internal qualityNote strings without hiding degraded quality or truncation.
 */
export const demoObservationStatusText = (
  observationState: string,
  freshness: string,
  truncated: boolean,
): string => {
  let summary: string;
  switch (observationState) {
    case 'NO_DATA':
      summary = 'No data in the last hour.';
      break;
    case 'MONITORING_DEGRADED':
      if (freshness === 'STALE') {
        summary = 'Data quality is degraded and outdated.';
      } else if (freshness === 'HISTORICAL') {
        summary = 'Historical data with degraded quality.';
      } else {
        summary = 'Data quality is degraded.';
      }
      break;
    case 'UNKNOWN':
      if (freshness === 'STALE') {
        summary = 'Data quality is unknown and outdated.';
      } else if (freshness === 'HISTORICAL') {
        summary = 'Historical data with unknown quality.';
      } else {
        summary = 'Data quality is unknown.';
      }
      break;
    case 'STALE':
      summary = 'Data is outdated.';
      break;
    case 'OK':
      if (freshness === 'FRESH') {
        summary = 'Data is up to date.';
      } else if (freshness === 'HISTORICAL') {
        summary = 'Historical data.';
      } else if (freshness === 'STALE') {
        summary = 'Data is outdated.';
      } else {
        summary = 'Data available.';
      }
      break;
    default:
      summary = 'Telemetry status is partial.';
      break;
  }
  return truncated ? `${summary} Showing the latest samples only (truncated).` : summary;
};

export type DemoFailureKind =
  | 'unauthorized'
  | 'not-found'
  | 'signed-out'
  | 'refused'
  | 'unavailable'
  | 'invalid';

export const demoFailureText = (
  message: string,
  kind: DemoFailureKind,
  subject: string,
  enabled: boolean = demoModeEnabled(),
): string => {
  if (!enabled) return message;
  switch (kind) {
    case 'unauthorized':
    case 'signed-out':
      return `Sign in to view ${subject}.`;
    case 'not-found':
    case 'refused':
      return `You do not have access to this ${subject}, or it was not found.`;
    case 'invalid':
      return `Received unexpected ${subject} data.`;
    default:
      return `Unable to load ${subject}.`;
  }
};

export const demoTenantTruncationNotice = (enabled: boolean = demoModeEnabled()): string =>
  enabled
    ? 'Only the first page of tenants is shown.'
    : 'Only the first page of authorized tenants is listed.';

export const demoInterfaceTruncationNotice = (enabled: boolean = demoModeEnabled()): string =>
  enabled
    ? ' Only part of the interface list is shown (truncated).'
    : ' Core truncated the interface list.';

export const demoAlertGenerationNotice = (enabled: boolean = demoModeEnabled()): string =>
  enabled
    ? 'Threshold alerts are evaluated automatically from incoming metrics. An empty list does not mean everything is healthy.'
    : 'Core raises and clears threshold alerts from qualified measurements. This console reads those stored alerts. An empty list is not an all-clear.';

export const demoAlertEmptyState = (enabled: boolean = demoModeEnabled()): string =>
  enabled ? 'No alerts found for this filter.' : ALERT_EMPTY_STATE;

export const demoNcmOverviewNotice = (enabled: boolean = demoModeEnabled()): string =>
  enabled
    ? 'Read-only backup status. Configuration text is shown redacted.'
    : 'This screen reads stored backup status only. It does not start a backup, push, restore, or compliance check. Configuration text is shown only after Core returns it redacted.';

export const demoNcmDeviceNotice = (enabled: boolean = demoModeEnabled()): string =>
  enabled
    ? 'Read-only redacted configuration versions and diffs. Secret lines remain redacted.'
    : 'This screen reads redacted configuration versions and diffs only. Secret lines stay as Core returned them. It does not start a backup, push, or restore.';
