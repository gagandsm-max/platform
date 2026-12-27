import React, { useCallback, useEffect, useRef, useState } from 'react';
import { PageState } from '../PageState';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { ReadStatus } from '../provisioning/ProvisioningStatus';
import { evidenceLabel, type MonitoringSession } from '../../platform/entity-monitoring';
import type { CoreFailure, Page } from '../../platform/core-api-http';
import { availabilityFromRead } from '../../platform/feature-availability';
import { reportingTabFromSearch, type ReportingTabId } from '../../platform/home-journeys';
import { readTenantScopes } from '../../platform/home-overview-client';
import { readDataState } from '../../platform/provisioning-vm';
import {
  REPORT_PAGE_LIMIT,
  isCoreFailure,
  listReportDefinitions,
  type ReportDefinitionRecord,
} from '../../platform/reporting-client';
import { reportingFailure } from '../../platform/reporting-vm';
import { OperationalIntelligencePanel } from './OperationalIntelligencePanel';
import { ReportDefinitionsPanel } from './ReportDefinitionsPanel';
import { ReportRunsPanel } from './ReportRunsPanel';
import { ReportSchedulesPanel } from './ReportSchedulesPanel';

const TABS = [
  { id: 'reports', label: 'Reports' },
  { id: 'runs', label: 'Runs and downloads' },
  { id: 'schedules', label: 'Schedules' },
  { id: 'pipeline', label: 'Pipeline status' },
] as const satisfies readonly { readonly id: ReportingTabId; readonly label: string }[];
type TabId = ReportingTabId;

const initialTab = (): TabId => reportingTabFromSearch(window.location.search) ?? 'reports';

export interface DefinitionsState {
  readonly loading: boolean;
  readonly failure: CoreFailure | null;
  readonly page: Page<ReportDefinitionRecord> | null;
}

interface ReportingWorkflowProps {
  session: MonitoringSession;
  /** App-owned `location.search` so same-pathname query navigations re-sync the tab. */
  locationSearch?: string;
  onLocationSearchChange?: (search: string) => void;
}

/**
 * PDF and CSV operational reporting. The first read (report definitions) decides availability:
 * a concealed 404 means reporting is not exposed to this browser session or not permitted, and
 * nothing is shown in its place.
 */
export const ReportingWorkflow: React.FC<ReportingWorkflowProps> = ({
  session,
  locationSearch,
  onLocationSearchChange,
}) => {
  const [tenant, setTenant] = useState<{ loading: boolean; tenantId: string | null; count: number }>({ loading: true, tenantId: null, count: 0 });
  const [tenantKey, setTenantKey] = useState(0);
  const [defPage, setDefPage] = useState(1);
  const [defKey, setDefKey] = useState(0);
  const [defs, setDefs] = useState<DefinitionsState>({ loading: true, failure: null, page: null });
  const [everLoaded, setEverLoaded] = useState(false);
  const [active, setActive] = useState<TabId>(initialTab);
  const [visited, setVisited] = useState<ReadonlySet<TabId>>(() => new Set<TabId>([initialTab()]));
  const [runRequest, setRunRequest] = useState<{ definitionId: string; nonce: number } | null>(null);
  const tabRefs = useRef<Partial<Record<TabId, HTMLButtonElement | null>>>({});
  const searchSignal = locationSearch ?? window.location.search;

  useEffect(() => {
    let cancelled = false;
    setTenant({ loading: true, tenantId: null, count: 0 });
    readTenantScopes(session).then((scopes) => {
      if (!cancelled) setTenant({ loading: false, tenantId: scopes[0] ?? null, count: scopes.length });
    });
    return () => {
      cancelled = true;
    };
  }, [session, tenantKey]);

  const tenantId = tenant.tenantId;

  useEffect(() => {
    if (!tenantId) return undefined;
    const controller = new AbortController();
    setDefs((current) => ({ ...current, loading: true, failure: null }));
    listReportDefinitions(session, tenantId, { page: defPage, limit: REPORT_PAGE_LIMIT }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      if (isCoreFailure(next)) {
        setDefs({ loading: false, failure: next, page: null });
      } else {
        setDefs({ loading: false, failure: null, page: next.value });
        setEverLoaded(true);
      }
    });
    return () => controller.abort();
  }, [session, tenantId, defPage, defKey]);

  const reloadDefinitions = useCallback(() => setDefKey((key) => key + 1), []);

  useEffect(() => {
    const tab = reportingTabFromSearch(searchSignal) ?? 'reports';
    setActive(tab);
    setVisited((current) => (current.has(tab) ? current : new Set([...current, tab])));
  }, [searchSignal]);

  const selectTab = (id: TabId, focus: boolean) => {
    setActive(id);
    setVisited((current) => (current.has(id) ? current : new Set([...current, id])));
    const url = new URL(window.location.href);
    if (id === 'reports') url.searchParams.delete('tab');
    else url.searchParams.set('tab', id);
    const nextSearch = url.search || '';
    const href = `${url.pathname}${nextSearch}${url.hash}`;
    if (href !== `${window.location.pathname}${window.location.search}${window.location.hash}`) {
      window.history.replaceState(window.history.state, '', href);
    }
    onLocationSearchChange?.(nextSearch);
    if (focus) tabRefs.current[id]?.focus();
  };

  const onTabKey = (event: React.KeyboardEvent, index: number) => {
    const last = TABS.length - 1;
    const next = event.key === 'ArrowRight' ? (index === last ? 0 : index + 1)
      : event.key === 'ArrowLeft' ? (index === 0 ? last : index - 1)
        : event.key === 'Home' ? 0
          : event.key === 'End' ? last
            : null;
    if (next !== null) {
      event.preventDefault();
      selectTab(TABS[next].id, true);
    }
  };

  if (tenant.loading) {
    return <PageState kind="loading" title="Loading reports" message="Confirming which tenant your session is authorized for." />;
  }
  if (!tenantId) {
    return (
      <PageState
        kind="permission-restricted"
        title="No authorized tenant"
        message="No tenant could be confirmed for your session. Your sign-in may have ended, or your account has no tenant access. Sign in again or ask an administrator."
        actionLabel="Try again"
        onAction={() => setTenantKey((key) => key + 1)}
      />
    );
  }

  if (!everLoaded) {
    const failure = defs.failure;
    if (failure && (failure.kind === 'not-found' || failure.kind === 'forbidden' || failure.kind === 'unauthenticated')) {
      return (
        <div className="provisioning reporting" data-testid="reporting-unavailable" data-evidence={session.evidenceClass}>
          <FeatureAvailabilityNotice status={availabilityFromRead('Reporting', failure)} headingLevel={2} />
          <div className="provisioning__toolbar">
            <button type="button" className="button button--secondary" onClick={reloadDefinitions}>Try again</button>
          </div>
        </div>
      );
    }
    const state = readDataState({ loading: defs.loading, failure, itemCount: null }, 'collection');
    if (defs.loading || failure) {
      return (
        <div className="provisioning reporting" data-evidence={session.evidenceClass}>
          <ReadStatus
            state={state}
            failure={failure}
            scope="collection"
            loadingTitle="Loading reports"
            emptyTitle="No reports"
            emptyMessage=""
            onRetry={reloadDefinitions}
            copy={failure ? reportingFailure(failure, 'read') : undefined}
          />
        </div>
      );
    }
  }

  return (
    <div className="provisioning reporting" data-evidence={session.evidenceClass} data-tenant-bound="true" data-testid="reporting-workflow">
      <p className="provisioning__evidence" data-evidence-label="true">{evidenceLabel(session.evidenceClass)}</p>
      {tenant.count > 1 ? (
        <p className="provisioning__hint">Showing the first of {tenant.count} tenants you are authorized for.</p>
      ) : null}
      <p className="provisioning__hint">
        Reports are produced by your Core from its own monitoring records as PDF or CSV files. Values the Core could not evaluate are
        marked as not evaluated in the file; they are never estimated.
      </p>
      <div className="workspace-tabs" role="tablist" aria-label="Reporting views">
        {TABS.map((tab, index) => (
          <button
            key={tab.id}
            ref={(element) => { tabRefs.current[tab.id] = element; }}
            type="button"
            role="tab"
            id={`reporting-tab-${tab.id}`}
            aria-controls={`reporting-panel-${tab.id}`}
            aria-selected={active === tab.id}
            tabIndex={active === tab.id ? 0 : -1}
            className={active === tab.id ? 'workspace-tab workspace-tab--active' : 'workspace-tab'}
            onClick={() => selectTab(tab.id, false)}
            onKeyDown={(event) => onTabKey(event, index)}
          >
            {tab.label}
          </button>
        ))}
      </div>
      {TABS.map((tab) => (
        <div
          key={tab.id}
          role="tabpanel"
          id={`reporting-panel-${tab.id}`}
          aria-labelledby={`reporting-tab-${tab.id}`}
          hidden={active !== tab.id}
          tabIndex={0}
          className="provisioning__tabpanel"
        >
          {!visited.has(tab.id) ? null
            : tab.id === 'reports' ? (
              <ReportDefinitionsPanel
                session={session}
                tenantId={tenantId}
                defs={defs}
                page={defPage}
                onPage={setDefPage}
                onReload={reloadDefinitions}
                onRunNow={(definitionId) => {
                  setRunRequest({ definitionId, nonce: Date.now() });
                  selectTab('runs', false);
                }}
              />
            )
              : tab.id === 'runs' ? (
                <ReportRunsPanel
                  session={session}
                  tenantId={tenantId}
                  definitions={defs.page?.items ?? []}
                  runRequest={runRequest}
                />
              )
                : tab.id === 'schedules' ? (
                  <ReportSchedulesPanel session={session} tenantId={tenantId} definitions={defs.page?.items ?? []} />
                )
                  : <OperationalIntelligencePanel session={session} tenantId={tenantId} />}
        </div>
      ))}
    </div>
  );
};
