/**
 * Build-time demo presentation for the 11 January operator demo.
 * Off unless VITE_DEMO_MODE is an explicit on value. Routes stay registered.
 */

import { alertTabPlan } from './alert-read.js';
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

export const DEMO_WORKSPACE_IDS = ['ui-009', 'ui-010', 'ui-055'] as const;

export type DemoWorkspaceId = (typeof DEMO_WORKSPACE_IDS)[number];

const DEMO_ID_SET: ReadonlySet<string> = new Set(DEMO_WORKSPACE_IDS);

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
