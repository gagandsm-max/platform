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
