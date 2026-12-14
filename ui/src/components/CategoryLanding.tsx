import React from 'react';
import { PageState } from './PageState';
import { FeatureAvailabilityNotice } from './FeatureAvailabilityNotice';
import { EntityMonitoringWorkflow } from './entity-monitoring/EntityMonitoringWorkflow';
import { HomeOverview } from './home/HomeOverview';
import { ProvisioningWorkflow } from './provisioning/ProvisioningWorkflow';
import { ReportingWorkflow } from './reporting/ReportingWorkflow';
import {
  AccessContext,
  PrimaryNavDestination,
  WorkspaceDefinition,
  relatedWorkspacesForCategory,
} from '../platform/navigation';
import type { MonitoringSession } from '../platform/entity-monitoring';
import { foundationDataStateForCapability } from '../platform/workspace-host-state';

interface CategoryLandingProps {
  destination: PrimaryNavDestination;
  access: AccessContext;
  onNavigateWorkspace: (workspace: WorkspaceDefinition) => void;
  onNavigatePrimary: (destination: PrimaryNavDestination) => void;
  onNavigatePath?: (path: string) => void;
  /** Current `location.search` from App so same-pathname query changes remount/sync tabs. */
  locationSearch?: string;
  onLocationSearchChange?: (search: string) => void;
  studioChildren?: readonly PrimaryNavDestination[];
  /**
   * Authenticated transport for Inventory entity binding.
   * Absence keeps the foundation placeholder; FOUNDATION_ACCESS is never used as auth.
   */
  monitoringSession?: MonitoringSession | null;
}

/**
 * Generic landing for Platform_09 §2.1 primary/application navigation destinations.
 * Not one of the §5 workspaces unless Mother Reference explicitly equates them.
 * Inventory mounts the existing EntityMonitoringWorkflow and Home mounts the live
 * HomeOverview when an authenticated session is present; Provisioning mounts ProvisioningWorkflow.
 */
export const CategoryLanding: React.FC<CategoryLandingProps> = ({
  destination,
  access,
  onNavigateWorkspace,
  onNavigatePrimary,
  onNavigatePath,
  locationSearch = '',
  onLocationSearchChange,
  studioChildren = [],
  monitoringSession = null,
}) => {
  const related = relatedWorkspacesForCategory(destination, access);
  const inventorySession = destination.id === 'inventory' ? monitoringSession : null;
  const bindInventory = inventorySession != null;
  const homeSession = destination.id === 'home' ? monitoringSession : null;
  const provisioningSession = destination.id === 'provisioning' ? monitoringSession : null;
  const reportsSession = destination.id === 'reports' ? monitoringSession : null;
  const workflowSession = provisioningSession ?? reportsSession;
  const sessionBound = destination.id === 'home' || destination.id === 'inventory' || destination.id === 'provisioning'
    || destination.id === 'reports';
  const needsSignIn = sessionBound && monitoringSession == null;
  const integratedRelated = related.filter((workspace) => workspace.backendCapability === 'INTEGRATED');
  const pendingRelated = related.filter((workspace) => workspace.backendCapability === 'PENDING_BACKEND');
  // PENDING category + at least one INTEGRATED related workspace = binding-only partial, not product-complete.
  const categoryPartial = destination.backendCapability === 'PENDING_BACKEND'
    && integratedRelated.length > 0
    && homeSession == null && workflowSession == null && !needsSignIn;
  const capabilityPending = destination.backendCapability === 'PENDING_BACKEND'
    && homeSession == null && workflowSession == null && !needsSignIn && !categoryPartial;
  const boundSession = homeSession ?? inventorySession ?? workflowSession;
  const fixtureBound = boundSession?.evidenceClass === 'CONTROLLED_FIXTURE';
  // FE3F-R1: never infer data-data-state=normal from session presence. Child panels own outcomes.
  // Session connection is separate chrome metadata (data-session-bound), not aggregate Normal.
  const dataState = foundationDataStateForCapability(destination.backendCapability);
  const showRelatedWorkspaces = related.length > 0 && !bindInventory;
  const partialAvailableList = integratedRelated.map((workspace) => workspace.label).join(', ');
  const partialPendingList = pendingRelated.length > 0
    ? pendingRelated.map((workspace) => workspace.label).join(', ')
    : null;
  const partialDetail = (() => {
    const available = `${partialAvailableList} ${integratedRelated.length === 1 ? 'is' : 'are'} available from the workspaces listed above.`;
    const remainder = partialPendingList
      ? ` ${partialPendingList} ${pendingRelated.length === 1 ? 'is' : 'are'} not browser-bound yet.`
      : ' Remaining category surfaces are not browser-bound yet.';
    const noSynthetic = destination.id === 'operations'
      ? ' No synthetic platform-health metrics are shown on this landing.'
      : destination.id === 'dashboards'
        ? ' No synthetic estate-wide availability or MTTR charts are shown on this landing.'
        : destination.id === 'alerts' || destination.id === 'rca'
          ? ' No synthetic alert volumes, MTTR or RCA conclusions are shown on this landing.'
          : ' No synthetic metrics are shown on this landing.';
    return available + remainder + noSynthetic;
  })();

  return (
    <div
      className="category-landing"
      data-primary-nav-id={destination.id}
      data-primary-nav-kind={destination.kind}
      data-inventory-bound={bindInventory ? 'true' : 'false'}
      data-session-bound={boundSession != null ? 'true' : 'false'}
    >
      <header className="workspace-header">
        <div>
          <p className="eyebrow">
            {destination.kind === 'studio' ? 'Studio' : `${destination.group.charAt(0).toUpperCase()}${destination.group.slice(1)}`}
          </p>
          <h1>{destination.label}</h1>
          <p className="workspace-description">{destination.description}</p>
        </div>
        <div className="workspace-header__badges">
          <span
            className={capabilityPending || needsSignIn || categoryPartial || workflowSession || fixtureBound ? 'status-pill status-pill--pending' : 'status-pill status-pill--ready'}
            data-capability={destination.backendCapability}
          >
            {needsSignIn
              ? 'Sign-in required'
              : capabilityPending
                ? 'Not available in this release'
                : categoryPartial
                  ? 'Partially available'
                : fixtureBound
                  ? 'Fixture — not live'
                  : workflowSession
                  ? 'Partially available'
                  : 'Available'}
          </span>
        </div>
      </header>

      {studioChildren.length > 0 ? (
        <nav className="workspace-secondary-nav" aria-label="Studio destinations">
          <ul>
            {studioChildren.map((child) => (
              <li key={child.id}>
                <button
                  type="button"
                  className="workspace-secondary-nav__link"
                  onClick={() => onNavigatePrimary(child)}
                >
                  {child.label}
                </button>
              </li>
            ))}
          </ul>
        </nav>
      ) : null}

      {showRelatedWorkspaces ? (
        <section aria-label="Related registered workspaces">
          <h2 className="category-landing__section-title">Workspaces</h2>
          <ul className="category-landing__workspace-list">
            {related.map((workspace) => (
              <li key={workspace.id}>
                <button
                  type="button"
                  className="workspace-secondary-nav__link"
                  onClick={() => onNavigateWorkspace(workspace)}
                >
                  <strong>{workspace.label}</strong>
                  {workspace.backendCapability === 'PENDING_BACKEND' ? (
                    <span className="workspace-availability"> · not available in this release</span>
                  ) : null}
                </button>
              </li>
            ))}
          </ul>
        </section>
      ) : null}

      <section
        className="workspace-state-region"
        data-data-state={dataState}
        data-testid={destination.id === 'inventory' ? 'inventory-category-panel' : undefined}
      >
        {bindInventory && inventorySession ? (
          <EntityMonitoringWorkflow session={inventorySession} />
        ) : homeSession ? (
          <HomeOverview
            session={homeSession}
            onNavigateWorkspace={onNavigateWorkspace}
            onNavigatePrimary={onNavigatePrimary}
            onNavigatePath={onNavigatePath}
          />
        ) : provisioningSession ? (
          <ProvisioningWorkflow
            session={provisioningSession}
            locationSearch={locationSearch}
            onLocationSearchChange={onLocationSearchChange}
          />
        ) : reportsSession ? (
          <ReportingWorkflow
            session={reportsSession}
            locationSearch={locationSearch}
            onLocationSearchChange={onLocationSearchChange}
          />
        ) : categoryPartial ? (
          <div data-testid={`${destination.id}-category-partial`}>
            <FeatureAvailabilityNotice
              headingLevel={2}
              status={{
                availability: 'pending',
                title: `${destination.label} is only partly available`,
                detail: partialDetail,
                code: null,
              }}
            />
          </div>
        ) : (
          <PageState
            kind="source-unavailable"
            title={
              destination.id === 'reports'
                ? 'Sign in to create and download reports'
                : destination.id === 'provisioning'
                ? 'Sign in to review and discover devices'
                : destination.id === 'inventory' || destination.id === 'home'
                  ? 'Sign in to see your estate'
                  : `${destination.label} is not available in this release`
            }
            message={
              destination.id === 'reports'
                ? 'Report definitions, runs and PDF/CSV files are read live for your tenant after you sign in. Nothing is shown in their place.'
                : destination.id === 'provisioning'
                ? 'Onboarding candidates, discovery requests and credential profiles are read live for your tenant after you sign in. Nothing is shown in their place.'
                : destination.id === 'inventory' || destination.id === 'home'
                  ? 'Monitored entities, alerts and health are read live for your tenant after you sign in. Nothing is shown in their place.'
                  : `${destination.label} is planned but not yet connected. No data is shown in its place.`
            }
            evidence={related.length > 0 ? ['Workspaces listed above open where they are available.'] : undefined}
          />
        )}
      </section>
    </div>
  );
};
