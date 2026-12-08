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

/** Authoritative Home journey catalogue. Targets must exist in the live registries. */
export const HOME_JOURNEY_SPECS: readonly HomeJourneySpec[] = [
  {
    id: 'discovery-onboarding',
    title: 'Discover and onboard',
    description: 'Find devices and Agents, then review them before monitoring starts.',
    cta: 'Open provisioning',
    targetKind: 'primary',
    targetId: 'provisioning',
  },
  {
    id: 'monitoring-configuration',
    title: 'Configure recurring monitoring',
    description: 'Set Sensor monitoring assignments on the Recurring monitoring tab in provisioning.',
    cta: 'Open monitoring configuration',
    targetKind: 'primary',
    targetId: 'provisioning',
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
    id: 'false-alert-policies',
    title: 'False-alert policies',
    description: 'Govern alert qualification policies and false or noise prevention.',
    cta: 'Open false-alert policies',
    targetKind: 'workspace',
    targetId: 'ui-059',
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
    if (spec.id === 'reports' && !includeReports) {
      continue;
    }
    if (spec.targetKind === 'primary') {
      const destination = primaryById.get(spec.targetId);
      if (!destination) {
        continue;
      }
      resolved.push({
        ...spec,
        path: destination.path,
        label: destination.label,
        destination,
      });
      continue;
    }
    const workspace = workspaceById.get(spec.targetId);
    if (!workspace) {
      continue;
    }
    resolved.push({
      ...spec,
      path: workspace.path,
      label: workspace.label,
      workspace,
    });
  }

  return resolved;
}
