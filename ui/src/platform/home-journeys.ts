/**
 * Home next-step journeys resolved only from existing PRIMARY_NAV_DESTINATIONS and WORKSPACES.
 * No workspace or nav IDs are invented here.
 */

import { PRIMARY_NAV_DESTINATIONS, type PrimaryNavDestination } from './primary-navigation.js';
import { WORKSPACES, type WorkspaceDefinition } from './workspace-registry.js';

export type HomeJourneyTargetKind = 'primary' | 'workspace';

export interface HomeJourneySpec {
  readonly id: string;
  readonly title: string;
  readonly description: string;
  readonly cta: string;
  readonly targetKind: HomeJourneyTargetKind;
  readonly targetId: string;
  /** Optional query retained on the resolved path (e.g. `?tab=recurring`). Must start with `?`. */
  readonly search?: string;
}

export interface ResolvedHomeJourney extends HomeJourneySpec {
  readonly path: string;
  readonly label: string;
  readonly destination?: PrimaryNavDestination;
  readonly workspace?: WorkspaceDefinition;
}

/**
 * CategoryLanding mounts every §2.1 primary destination, including `/reports`.
 * A dedicated reports workflow may be absent on a given head; the category route still exists
 * and must remain truthful (sign-in / not-available), never a fabricated estate.
 */
export function categoryLandingSupportsReports(
  destinations: readonly PrimaryNavDestination[] = PRIMARY_NAV_DESTINATIONS,
): boolean {
  const reports = destinations.find((destination) => destination.id === 'reports');
  return reports != null && reports.path === '/reports';
}

/** Reject invented fragments; only a single `?…` query is retained. */
export function normalizeJourneySearch(search: string | undefined): string {
  if (search == null || search === '') return '';
  if (!search.startsWith('?') || search.includes('#') || search.length > 128) {
    throw new Error('journey search must be a short ?query');
  }
  return search;
}

/** Allowed provisioning tab ids for `?tab=` deep links from Home journeys. */
export const PROVISIONING_TAB_IDS = ['review', 'discovery', 'credentials', 'recurring'] as const;
export type ProvisioningTabId = (typeof PROVISIONING_TAB_IDS)[number];

export function provisioningTabFromSearch(search: string): ProvisioningTabId | null {
  const params = new URLSearchParams(search.startsWith('?') ? search.slice(1) : search);
  const tab = params.get('tab');
  if (tab != null && (PROVISIONING_TAB_IDS as readonly string[]).includes(tab)) {
    return tab as ProvisioningTabId;
  }
  return null;
}

/** Allowed reporting tab ids for `?tab=` deep links from Home journeys. */
export const REPORTING_TAB_IDS = ['reports', 'runs', 'schedules', 'pipeline'] as const;
export type ReportingTabId = (typeof REPORTING_TAB_IDS)[number];

export function reportingTabFromSearch(search: string): ReportingTabId | null {
  const params = new URLSearchParams(search.startsWith('?') ? search.slice(1) : search);
  const tab = params.get('tab');
  if (tab != null && (REPORTING_TAB_IDS as readonly string[]).includes(tab)) {
    return tab as ReportingTabId;
  }
  return null;
}

/** Authoritative Home journey catalogue. Targets must exist in the live registries. */
export const HOME_JOURNEY_SPECS: readonly HomeJourneySpec[] = [
  {
    id: 'discovery-onboarding',
    title: 'Discover and onboard',
    description: 'Find devices and Agents, then review them before monitoring starts.',
    cta: 'Open provisioning',
    targetKind: 'primary',
    targetId: 'provisioning',
    search: '?tab=discovery',
  },
  {
    id: 'monitoring-configuration',
    title: 'Configure recurring monitoring',
    description: 'Set Sensor monitoring assignments on the Recurring monitoring tab in provisioning.',
    cta: 'Open monitoring configuration',
    targetKind: 'primary',
    targetId: 'provisioning',
    search: '?tab=recurring',
  },
  {
    id: 'credential-profiles',
    title: 'Credential profiles',
    description: 'Create and rotate SNMP credential profiles used by discovery and monitoring.',
    cta: 'Open credential profiles',
    targetKind: 'primary',
    targetId: 'provisioning',
    search: '?tab=credentials',
  },
  {
    id: 'device-inventory',
    title: 'Device inventory',
    description: 'Browse actively monitored devices, hosts and services.',
    cta: 'Open inventory',
    targetKind: 'primary',
    targetId: 'inventory',
  },
  {
    id: 'alert-console',
    title: 'Alert console',
    description: 'Work open alerts with severity, state and evidence.',
    cta: 'Open alert console',
    targetKind: 'workspace',
    targetId: 'ui-055',
  },
  {
    id: 'incident-console',
    title: 'Incident console',
    description: 'Investigate open incidents with impact, RCA and evidence.',
    cta: 'Open incidents',
    targetKind: 'workspace',
    targetId: 'ui-056',
  },
  {
    id: 'business-service-health',
    title: 'Business service health',
    description: 'Service dependencies, topology and impact for critical services.',
    cta: 'Open service health',
    targetKind: 'workspace',
    targetId: 'ui-005',
  },
  {
    id: 'false-alert-policies',
    title: 'False-alert policies',
    description: 'Govern alert qualification policies and false or noise prevention.',
    cta: 'Open false-alert policies',
    targetKind: 'workspace',
    targetId: 'ui-059',
  },
  {
    id: 'maintenance-suppression',
    title: 'Maintenance and suppression',
    description: 'Schedule maintenance windows and manage alert suppression rules.',
    cta: 'Open maintenance',
    targetKind: 'workspace',
    targetId: 'ui-060',
  },
  {
    id: 'network-health',
    title: 'Network health',
    description: 'Network estate health evidence and coverage.',
    cta: 'Open network health',
    targetKind: 'workspace',
    targetId: 'ui-009',
  },
  {
    id: 'infrastructure-health',
    title: 'Infrastructure health',
    description: 'Server and infrastructure health evidence and coverage.',
    cta: 'Open infrastructure health',
    targetKind: 'workspace',
    targetId: 'ui-029',
  },
  {
    id: 'reports',
    title: 'Reports',
    description: 'Operational, availability and SLA reports (PDF and CSV).',
    cta: 'Open reports',
    targetKind: 'primary',
    targetId: 'reports',
  },
  {
    id: 'operational-intelligence',
    title: 'Operational intelligence pipeline',
    description: 'Inspect pipeline status and start a governed evaluation cycle when authorized.',
    cta: 'Open pipeline status',
    targetKind: 'primary',
    targetId: 'reports',
    search: '?tab=pipeline',
  },
  {
    id: 'ncm-overview',
    title: 'Network configuration (NCM)',
    description: 'Backup coverage, compliance and change jobs for network devices.',
    cta: 'Open NCM overview',
    targetKind: 'workspace',
    targetId: 'ui-062',
  },
  {
    id: 'usage-licensing',
    title: 'Usage and licensing',
    description: 'Entitlement, consumption and expiry state for your tenant.',
    cta: 'Open usage & licensing',
    targetKind: 'workspace',
    targetId: 'ui-094',
  },
] as const;

export function resolveHomeJourneys(options?: {
  readonly includeReports?: boolean;
  readonly destinations?: readonly PrimaryNavDestination[];
  readonly workspaces?: readonly WorkspaceDefinition[];
}): readonly ResolvedHomeJourney[] {
  const destinations = options?.destinations ?? PRIMARY_NAV_DESTINATIONS;
  const workspaces = options?.workspaces ?? WORKSPACES;
  const includeReports = options?.includeReports ?? categoryLandingSupportsReports(destinations);
  const primaryById = new Map(destinations.map((destination) => [destination.id, destination]));
  const workspaceById = new Map(workspaces.map((workspace) => [workspace.id, workspace]));
  const resolved: ResolvedHomeJourney[] = [];

  for (const spec of HOME_JOURNEY_SPECS) {
    if ((spec.id === 'reports' || spec.id === 'operational-intelligence') && !includeReports) {
      continue;
    }
    if (spec.targetKind === 'primary') {
      const destination = primaryById.get(spec.targetId);
      if (!destination) {
        continue;
      }
      const search = normalizeJourneySearch(spec.search);
      resolved.push({
        ...spec,
        path: `${destination.path}${search}`,
        label: destination.label,
        destination,
      });
      continue;
    }
    const workspace = workspaceById.get(spec.targetId);
    if (!workspace) {
      continue;
    }
    const search = normalizeJourneySearch(spec.search);
    resolved.push({
      ...spec,
      path: `${workspace.path}${search}`,
      label: workspace.label,
      workspace,
    });
  }

  return resolved;
}
