import { DATA_STATE_COPY, CUSTOMER_DATA_STATES, type CustomerDataState } from '../platform/data-state-semantics';
import React, { useEffect, useMemo, useState } from 'react';
import { PageState } from './PageState';
import { FeatureAvailabilityNotice } from './FeatureAvailabilityNotice';
import { AlertConsole } from './alert-console/AlertConsole';
import { AlertPolicyWorkflow, type PolicySurfaceAvailability } from './alert-policy/AlertPolicyWorkflow';
import { MaintenanceSuppression, type MaintenanceAvailability } from './maintenance/MaintenanceSuppression';
import { INCIDENTS_RCA_WORKSPACE_IDS, IncidentsRcaWorkspace } from './incidents-rca/IncidentsRcaWorkspace';
import type { FeatureAvailability } from '../platform/feature-availability';
import { InfrastructureHealthOverview } from './health-overview/InfrastructureHealthOverview';
import { NetworkHealthOverview } from './health-overview/NetworkHealthOverview';
import { deviceDetailUnavailableCopy } from '../platform/device-detail-unavailable';
import {
  AccessContext,
  WorkspaceDefinition,
  foundationDataStateForCapability,
  nextWorkspaceTabIndex,
  secondaryWorkspacesInDomain,
  workspaceTabDomId,
  workspaceTabPanelDomId,
} from '../platform/navigation';
import type { MonitoringSession } from '../platform/entity-monitoring';
import {
  readHealthOverviewBinding,
  type HealthOverviewBinding,
} from '../platform/health-overview-binding';
import { loadHealthOverviewBinding } from '../platform/health-overview-live-client';
import { HealthOverviewScopeControl } from './health-overview/HealthOverviewScopeControl';
import { parseHealthQueryScope } from '../platform/health-overview-query-contract';
import {
  healthSpecializedTabUnavailableCopy,
  isHealthOverviewEstateTab,
  resolveHealthOverviewHostDataState,
} from '../platform/health-overview';
import { loadAlertConsoleBinding } from '../platform/alert-console-live-client';
import {
  alertConsoleFiltersForTab,
  alertConsoleTabPinsLifecycle,
  type AlertConsoleVm,
} from '../platform/alert-console-vm';
import { SCREEN_STATE_LABELS, type PageStateKind, type ScreenDataState } from '../platform/screen-state';
import { workspaceAvailability } from '../platform/workspace-host-state';
import { pendingBackendWorkspaceContract } from '../platform/pending-backend-workspace-contracts';
import { buildPendingBackendWorkspaceVm } from '../platform/pending-backend-workspace-vm';
import { PendingBackendWorkspacePanel } from './workspace/PendingBackendWorkspacePanel';
import { UsageLicensingWorkspace } from './licensing/UsageLicensingWorkspace';
import { SensorEstateWorkspace } from './sensors/SensorEstateWorkspace';
import { AgentEstateWorkspace } from './agents/AgentEstateWorkspace';

interface WorkspaceHostProps {
  workspace: WorkspaceDefinition;
  access: AccessContext;
  onNavigate: (workspace: WorkspaceDefinition) => void;
  /**
   * Optional live data-state from a future query layer.
   * When omitted, foundation uses a non-Normal placeholder independent of capability status.
   */
  dataState?: ScreenDataState;
  /**
   * Injected authenticated transport. Never derived from FOUNDATION_ACCESS.
   * When absent, UI-010 keeps the sign-in placeholder and issues no inventory calls.
   */
  monitoringSession?: MonitoringSession | null;
  /** Synced from App navigation so query scope changes reload without popstate. */
  locationSearch?: string;
  onNavigatePath?: (path: string) => void;
}

/**
 * Generic host for Platform_09 §5 workspaces.
 * Capability availability is displayed separately from authoritative screen/data state.
 */
const isCustomerDataState = (kind: string): kind is CustomerDataState =>
  (CUSTOMER_DATA_STATES as readonly string[]).includes(kind);
const dataStateTitle = (kind: string): string =>
  (isCustomerDataState(kind) ? DATA_STATE_COPY[kind].title : SCREEN_STATE_LABELS[kind as PageStateKind] ?? 'Status');
const dataStateMessage = (kind: string): string =>
  (isCustomerDataState(kind) ? DATA_STATE_COPY[kind].message : 'This view is shown with its current status.');

export const WorkspaceHost: React.FC<WorkspaceHostProps> = ({
  workspace,
  access,
  onNavigate,
  dataState,
  monitoringSession = null,
  locationSearch = '',
  onNavigatePath,
}) => {
  // Tab selection is indexed (not label-keyed) and remounted via key={workspace.id} from the parent.
  const [activeTabIndex, setActiveTabIndex] = useState(0);
  const safeTabIndex = workspace.tabs.length === 0
    ? 0
    : Math.min(activeTabIndex, workspace.tabs.length - 1);
  const activeTabLabel = workspace.tabs[safeTabIndex];

  const siblings = useMemo(
    () => secondaryWorkspacesInDomain(workspace.domain, access),
    [workspace.domain, access],
  );

  const moveTabFocus = (currentIndex: number, key: string) => {
    const nextIndex = nextWorkspaceTabIndex(currentIndex, workspace.tabs.length, key);
    if (nextIndex === currentIndex && !['Home', 'End', 'ArrowLeft', 'ArrowRight'].includes(key)) {
      return;
    }
    setActiveTabIndex(nextIndex);
    window.requestAnimationFrame(() => {
      document.getElementById(workspaceTabDomId(workspace.id, nextIndex))?.focus();
    });
  };

  const capabilityPending = workspace.backendCapability === 'PENDING_BACKEND';
  const pendingBackendContract = pendingBackendWorkspaceContract(workspace.id);
  const pendingBackendVm = pendingBackendContract
    ? buildPendingBackendWorkspaceVm(pendingBackendContract.workspaceId, activeTabLabel)
    : null;
  const isHealthOverview = workspace.id === 'ui-009' || workspace.id === 'ui-029';
  // OP-DAF-HLT binds estate summary+grid on Overview only; specialty tabs stay truthful unavailable.
  const isHealthEstateOverviewTab = isHealthOverview && isHealthOverviewEstateTab(activeTabLabel);
  const isHealthSpecializedTab = isHealthOverview && !isHealthEstateOverviewTab;
  const isAlertConsole = workspace.id === 'ui-055';
  // Platform_09 UI-059: Alert Policy authoring lives on the Policies tab of False Alert Qualification.
  // Overview / Validation / Outcomes need false-alert metric DAFs not yet browser-bound — truthful unavailable only.
  const isFalseAlertQualification = workspace.id === 'ui-059';
  const isPolicyTab = isFalseAlertQualification && activeTabLabel === 'Policies';
  const isFalseAlertMetricsTab = isFalseAlertQualification && !isPolicyTab;
  const [policyAvailability, setPolicyAvailability] = useState<PolicySurfaceAvailability>('loading');
  const isIncidentsRca = INCIDENTS_RCA_WORKSPACE_IDS.has(workspace.id);
  const [incidentsRcaAvailability, setIncidentsRcaAvailability] = useState<FeatureAvailability | null>(null);
  const [liveHealthBinding, setLiveHealthBinding] = useState<HealthOverviewBinding | null>(null);
  const [healthLoadState, setHealthLoadState] = useState<'idle' | 'loading' | 'ready' | 'failed'>('idle');
  const [alertModel, setAlertModel] = useState<AlertConsoleVm | null>(null);
  const [alertLoading, setAlertLoading] = useState(false);
  const [alertFilters, setAlertFilters] = useState<{ state: string; severity: string; overlay: string }>({
    state: '',
    severity: '',
    overlay: '',
  });
  const [alertReloadKey, setAlertReloadKey] = useState(0);
  const isMaintenance = workspace.id === 'ui-060' && monitoringSession !== null;
  const [maintenanceAvailability, setMaintenanceAvailability] = useState<MaintenanceAvailability>('loading');
  const isDeviceDetail = workspace.id === 'ui-010';
  const isSensorEstateOverview = workspace.id === 'ui-073' && activeTabLabel === 'Overview';
  const isAgentEstateOverview = workspace.id === 'ui-077' && activeTabLabel === 'Overview';
  const isLicenceLiveTab = workspace.id === 'ui-094'
    && !/growth|forecast/i.test(activeTabLabel);

  useEffect(() => {
    let cancelled = false;
    if (!isHealthOverview || !monitoringSession) {
      setLiveHealthBinding(null);
      setHealthLoadState('idle');
      return () => {
        cancelled = true;
      };
    }
    const domain = workspace.id === 'ui-009' ? 'network' as const : 'infra' as const;
    setHealthLoadState('loading');
    setLiveHealthBinding(null);
    const search = locationSearch || (typeof window !== 'undefined' ? window.location.search : '');
    let scope;
    try {
      scope = parseHealthQueryScope(new URLSearchParams(search.startsWith('?') ? search.slice(1) : search));
    } catch {
      // Invalid exclusive scope or region_id — fail closed without inventing tenant-wide aggregates.
      setLiveHealthBinding(null);
      setHealthLoadState('failed');
      return () => {
        cancelled = true;
      };
    }
    loadHealthOverviewBinding(monitoringSession, domain, scope).then((binding) => {
      if (cancelled) {
        return;
      }
      setLiveHealthBinding(binding);
      setHealthLoadState(binding ? 'ready' : 'failed');
    }).catch(() => {
      if (!cancelled) {
        setLiveHealthBinding(null);
        setHealthLoadState('failed');
      }
    });
    return () => {
      cancelled = true;
    };
  }, [isHealthOverview, monitoringSession, workspace.id, locationSearch]);

  useEffect(() => {
    if (!isAlertConsole) return;
    const tabFilters = alertConsoleFiltersForTab(activeTabLabel);
    setAlertFilters((prev) => (
      prev.state === tabFilters.state && prev.overlay === tabFilters.overlay
        ? prev
        : { ...prev, state: tabFilters.state, overlay: tabFilters.overlay }
    ));
  }, [isAlertConsole, activeTabLabel]);

  useEffect(() => {
    let cancelled = false;
    if (!isAlertConsole || !monitoringSession) {
      setAlertModel(null);
      setAlertLoading(false);
      return () => {
        cancelled = true;
      };
    }
    // FEA4-R1: clear prior-scope model before the new list returns so stale rows are not actionable.
    setAlertLoading(true);
    setAlertModel(null);
    loadAlertConsoleBinding(monitoringSession, {
      state: alertFilters.state || undefined,
      severity: alertFilters.severity || undefined,
      overlay: alertFilters.overlay || undefined,
      limit: 50,
    }).then((result) => {
      if (!cancelled) {
        setAlertModel(result.model);
      }
    }).catch(() => {
      if (!cancelled) {
        setAlertModel(null);
      }
    }).finally(() => {
      if (!cancelled) {
        setAlertLoading(false);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [isAlertConsole, monitoringSession, alertFilters.state, alertFilters.severity, alertFilters.overlay, alertReloadKey]);

  const injectedBinding = isHealthOverview ? readHealthOverviewBinding() : null;
  const healthBinding = liveHealthBinding ?? injectedBinding;
  // In-flight live bind must present loading — not a false "source unavailable / not bound".
  const overviewDataState =
    healthLoadState === 'loading' && !healthBinding
      ? 'loading'
      : (healthBinding?.dataState ?? dataState);
  const healthDataBound =
    Boolean(healthBinding)
    || healthLoadState === 'loading'
    || dataState !== undefined;
  // UI-009/UI-029 unbound preview is Source Unavailable; other workspaces keep foundation empty.
  const resolvedDataState: PageStateKind = isHealthOverview
    ? resolveHealthOverviewHostDataState(overviewDataState)
    : isAlertConsole
      ? (alertLoading
        ? 'loading'
        : (alertModel?.presentationState ?? (dataState ?? foundationDataStateForCapability(workspace.backendCapability))))
      : isMaintenance
        ? (maintenanceAvailability === 'loading' ? 'loading' : maintenanceAvailability === 'live' ? 'normal' : 'source-unavailable')
        : (dataState ?? foundationDataStateForCapability(workspace.backendCapability));
  const availability = workspaceAvailability({
    // Tab-scoped: specialty/unavailable tabs must not claim Live/Fixture from a sibling tab.
    liveSurface: isHealthEstateOverviewTab
      || isAlertConsole
      || isMaintenance
      || isIncidentsRca
      || isPolicyTab
      || (isLicenceLiveTab && monitoringSession !== null)
      || (isSensorEstateOverview && monitoringSession !== null)
      || (isAgentEstateOverview && monitoringSession !== null)
      || Boolean(pendingBackendVm),
    capabilityPending,
    evidenceClass: monitoringSession?.evidenceClass ?? null,
    displayedEvidenceClass: isHealthOverview ? (healthBinding?.evidenceClass ?? null) : undefined,
    sourceUnavailable: isHealthOverview
      ? healthLoadState === 'failed' && !healthBinding
      : isPolicyTab
        ? policyAvailability === 'unavailable'
        : isMaintenance
          ? maintenanceAvailability === 'unavailable'
          : isIncidentsRca
            ? incidentsRcaAvailability === 'unavailable'
            : isAlertConsole && alertModel !== null && !(alertModel.dataBound && alertModel.storeAvailable),
    displayLoading: isHealthOverview
      ? (healthLoadState === 'idle' || healthLoadState === 'loading') && !healthBinding
      : isPolicyTab
        ? policyAvailability === 'loading'
        : isMaintenance
          ? maintenanceAvailability === 'loading'
          : isIncidentsRca
            ? incidentsRcaAvailability === null
            : isAlertConsole && alertLoading,
  });

  return (
    <div className="workspace-host" data-workspace-id={workspace.id} data-ui-code={workspace.uiCode}>
      <header className="workspace-header">
        <div>
          <p className="eyebrow">
            <span>{workspace.domain}</span>
          </p>
          <h1 id="workspace-title">{workspace.label}</h1>
          <p className="workspace-description">{workspace.description}</p>
          <p className="workspace-roles">
            Intended for: {workspace.primaryRoles}.
          </p>
        </div>
        <div className="workspace-header__badges">
          <span
            className={availability === 'live' ? 'status-pill status-pill--ready' : 'status-pill status-pill--pending'}
            data-capability={workspace.backendCapability}
            data-data-state={resolvedDataState}
            data-availability={availability}
          >
            {availability === 'live'
              ? 'Live'
              : availability === 'fixture'
                ? 'Fixture — not live'
                : availability === 'sign-in'
                  ? 'Sign-in required'
                  : availability === 'unavailable'
                    ? 'Source unavailable'
                    : availability === 'loading'
                      ? 'Loading'
                      : isFalseAlertMetricsTab && monitoringSession != null
                        ? 'Partially available'
                    : 'Not available in this release'}
          </span>
        </div>
      </header>

      {siblings.length > 1 ? (
        <nav className="workspace-secondary-nav" aria-label={`${workspace.domain} workspaces`}>
          <ul>
            {siblings.map((entry) => (
              <li key={entry.id}>
                <button
                  type="button"
                  className={
                    entry.id === workspace.id
                      ? 'workspace-secondary-nav__link workspace-secondary-nav__link--active'
                      : 'workspace-secondary-nav__link'
                  }
                  aria-current={entry.id === workspace.id ? 'page' : undefined}
                  onClick={() => onNavigate(entry)}
                >
                  {entry.label}
                </button>
              </li>
            ))}
          </ul>
        </nav>
      ) : null}

      {workspace.tabs.length > 0 ? (
        <div className="workspace-tabs" role="tablist" aria-label={`${workspace.label} views`}>
          {workspace.tabs.map((tab, index) => {
            const tabId = workspaceTabDomId(workspace.id, index);
            const panelId = workspaceTabPanelDomId(workspace.id, index);
            const selected = index === safeTabIndex;
            return (
              <button
                key={tabId}
                type="button"
                role="tab"
                id={tabId}
                aria-controls={panelId}
                aria-selected={selected}
                tabIndex={selected ? 0 : -1}
                className={selected ? 'workspace-tab workspace-tab--active' : 'workspace-tab'}
                onClick={() => setActiveTabIndex(index)}
                onKeyDown={(event) => {
                  if (['Home', 'End', 'ArrowLeft', 'ArrowRight'].includes(event.key)) {
                    event.preventDefault();
                    moveTabFocus(index, event.key);
                  }
                }}
              >
                {tab}
              </button>
            );
          })}
        </div>
      ) : null}

      {workspace.supportsTimeContext || workspace.filters.length > 0 ? (
        <section className="workspace-filters" aria-label="Workspace filters and time context">
          <p className="workspace-filters__note">
            Planned filters for this workspace. They are not interactive in this release.
          </p>
          <ul className="workspace-filter-chips" data-filter-kind="declaration-only">
            {(workspace.supportsTimeContext ? ['Time range', 'Timezone', 'Auto-refresh'] : [])
              .concat(workspace.filters.filter((filter) => !['Time range', 'Timezone', 'Auto-refresh'].includes(filter)).slice(0, 8))
              .map((filter) => (
                <li key={filter}>
                  <span className="filter-chip" data-filter-kind="declaration-only" aria-disabled="true">
                    {filter}
                  </span>
                </li>
              ))}
          </ul>
        </section>
      ) : null}

      <section
        className="workspace-state-region"
        role="tabpanel"
        id={workspace.tabs.length > 0 ? workspaceTabPanelDomId(workspace.id, safeTabIndex) : undefined}
        aria-labelledby={workspace.tabs.length > 0 ? workspaceTabDomId(workspace.id, safeTabIndex) : 'workspace-title'}
        data-data-state={resolvedDataState}
        data-capability={workspace.backendCapability}
      >
        {isHealthEstateOverviewTab && monitoringSession && onNavigatePath ? (
          <HealthOverviewScopeControl
            session={monitoringSession}
            pathname={workspace.path}
            locationSearch={locationSearch}
            onNavigatePath={onNavigatePath}
          />
        ) : null}
        {isHealthSpecializedTab ? (
          <div data-testid="health-specialized-tab-unavailable">
            <FeatureAvailabilityNotice
              headingLevel={2}
              status={{
                availability: 'unavailable',
                ...healthSpecializedTabUnavailableCopy(
                  activeTabLabel,
                  workspace.id === 'ui-009' ? 'Network' : 'Infrastructure',
                ),
                code: null,
              }}
            />
          </div>
        ) : workspace.id === 'ui-009' && isHealthEstateOverviewTab ? (
          <NetworkHealthOverview
            workspace={workspace}
            activeTab={activeTabLabel}
            dataState={overviewDataState}
            dataBound={healthDataBound}
            panels={healthBinding?.panels}
            rows={healthBinding?.rows}
            evidenceLabel={healthBinding?.evidenceLabel}
            qualityReason={healthBinding?.qualityReason}
            coverage={healthBinding?.coverage}
            freshness={healthBinding?.freshness}
            semanticState={healthBinding?.semanticState}
            evidenceClass={healthBinding?.evidenceClass ?? monitoringSession?.evidenceClass}
          />
        ) : workspace.id === 'ui-029' && isHealthEstateOverviewTab ? (
          <InfrastructureHealthOverview
            workspace={workspace}
            activeTab={activeTabLabel}
            dataState={overviewDataState}
            dataBound={healthDataBound}
            panels={healthBinding?.panels}
            rows={healthBinding?.rows}
            evidenceLabel={healthBinding?.evidenceLabel}
            qualityReason={healthBinding?.qualityReason}
            coverage={healthBinding?.coverage}
            freshness={healthBinding?.freshness}
            semanticState={healthBinding?.semanticState}
            evidenceClass={healthBinding?.evidenceClass ?? monitoringSession?.evidenceClass}
          />
        ) : isDeviceDetail ? (
          <div data-testid="device-detail-unavailable">
            <FeatureAvailabilityNotice
              headingLevel={2}
              status={{
                availability: 'unavailable',
                ...deviceDetailUnavailableCopy(activeTabLabel),
                code: null,
              }}
            />
          </div>
        ) : isIncidentsRca ? (
          <IncidentsRcaWorkspace
            workspaceId={workspace.id}
            activeTab={activeTabLabel}
            session={monitoringSession}
            onAvailability={setIncidentsRcaAvailability}
          />
        ) : workspace.id === 'ui-055' ? (
          <AlertConsole
            workspace={workspace}
            model={alertModel}
            listPending={alertLoading}
            activeTab={activeTabLabel}
            onApplyFilters={(next) => {
              const tab = alertConsoleFiltersForTab(activeTabLabel);
              const pinned = alertConsoleTabPinsLifecycle(activeTabLabel);
              setAlertFilters({
                state: pinned ? tab.state : next.state,
                severity: next.severity,
                overlay: pinned ? tab.overlay : (next.overlay ?? ''),
              });
            }}
            onReload={() => setAlertReloadKey((key) => key + 1)}
            session={monitoringSession}
          />
        ) : isPolicyTab ? (
          <AlertPolicyWorkflow session={monitoringSession} onAvailability={setPolicyAvailability} />
        ) : isFalseAlertMetricsTab ? (
          <div data-testid="false-alert-metrics-unavailable">
            <FeatureAvailabilityNotice
              headingLevel={2}
              status={{
                availability: 'unavailable',
                title: `${activeTabLabel} metrics are not available yet`,
                detail: activeTabLabel === 'Overview'
                  ? 'Primary-failure and noise-prevention overview metrics need Core false-alert qualification reads that are not browser-bound on this release. Use the Policies tab for alert-policy authoring. Nothing is invented in their place.'
                  : `${activeTabLabel} for false-alert qualification needs Core evidence that is not exposed to the browser yet. Alert policy authoring remains on the Policies tab. No synthetic rates or charts are shown.`,
                code: null,
              }}
            />
          </div>
        ) : isMaintenance && monitoringSession ? (
          <MaintenanceSuppression
            session={monitoringSession}
            activeTab={activeTabLabel}
            onAvailability={setMaintenanceAvailability}
          />
        ) : workspace.id === 'ui-094' && monitoringSession ? (
          <UsageLicensingWorkspace session={monitoringSession} activeTab={activeTabLabel} />
        ) : workspace.id === 'ui-073' && monitoringSession ? (
          <SensorEstateWorkspace session={monitoringSession} activeTab={activeTabLabel} />
        ) : workspace.id === 'ui-077' && monitoringSession ? (
          <AgentEstateWorkspace session={monitoringSession} activeTab={activeTabLabel} />
        ) : pendingBackendVm ? (
          <PendingBackendWorkspacePanel model={pendingBackendVm} />
        ) : (
          <PageState
            kind={dataState ? resolvedDataState : 'source-unavailable'}
            title={
              dataState
                ? `${workspace.label}: ${dataStateTitle(resolvedDataState)}`
                : `${workspace.label} is not available in this release`
            }
            message={
              dataState
                ? dataStateMessage(resolvedDataState)
                : 'This workspace is planned but not yet connected. No operational data, health or metrics are shown in its place.'
            }
            evidence={
              workspace.valueClaimSensitive
                ? ['Value and MTTR figures are shown only once their methodology, cohort and data quality can be disclosed.']
                : undefined
            }
          />
        )}
      </section>

      {workspace.oivRelevant ? (
        <section className="notice notice--info" aria-label="Operational intelligence disclosure">
          <strong>Evidence first:</strong> conclusions in this workspace are shown with their supporting
          evidence and confidence. When evidence is insufficient the result is shown as inconclusive rather
          than guessed.
        </section>
      ) : null}

      {workspace.valueClaimSensitive ? (
        <section className="notice notice--warning" aria-label="Platform value disclosure">
          <strong>Value and MTTR:</strong> improvement figures are shown only with their methodology, cohort,
          sample size and assumptions. No fixed savings or MTTR percentage is displayed.
        </section>
      ) : null}
    </div>
  );
};
