import React, { useEffect, useRef, useState } from 'react';
import { PageState } from '../PageState';
import { evidenceLabel, type MonitoringSession } from '../../platform/entity-monitoring';
import { provisioningTabFromSearch, type ProvisioningTabId } from '../../platform/home-journeys';
import { readTenantScopes } from '../../platform/home-overview-client';
import { CredentialProfilesPanel } from './CredentialProfilesPanel';
import { DiscoveryPanel } from './DiscoveryPanel';
import { RecurringAssignmentsPanel } from './RecurringAssignmentsPanel';
import { ReviewQueuePanel } from './ReviewQueuePanel';

const TABS = [
  { id: 'review', label: 'Review queue' },
  { id: 'discovery', label: 'Discovery' },
  { id: 'credentials', label: 'Credential profiles' },
  { id: 'recurring', label: 'Recurring monitoring' },
] as const satisfies readonly { readonly id: ProvisioningTabId; readonly label: string }[];
type TabId = ProvisioningTabId;

const initialTab = (): TabId => provisioningTabFromSearch(window.location.search) ?? 'review';

interface ProvisioningWorkflowProps {
  session: MonitoringSession;
  /** App-owned `location.search` so same-pathname query navigations re-sync the tab. */
  locationSearch?: string;
  onLocationSearchChange?: (search: string) => void;
}

export const ProvisioningWorkflow: React.FC<ProvisioningWorkflowProps> = ({
  session,
  locationSearch,
  onLocationSearchChange,
}) => {
  const [tenant, setTenant] = useState<{ loading: boolean; tenantId: string | null; count: number }>({ loading: true, tenantId: null, count: 0 });
  const [tenantKey, setTenantKey] = useState(0);
  const [active, setActive] = useState<TabId>(initialTab);
  const [visited, setVisited] = useState<ReadonlySet<TabId>>(() => new Set<TabId>([initialTab()]));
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

  useEffect(() => {
    const tab = provisioningTabFromSearch(searchSignal) ?? 'review';
    setActive(tab);
    setVisited((current) => (current.has(tab) ? current : new Set([...current, tab])));
  }, [searchSignal]);

  const selectTab = (id: TabId, focus: boolean) => {
    setActive(id);
    setVisited((current) => (current.has(id) ? current : new Set([...current, id])));
    const url = new URL(window.location.href);
    if (id === 'review') url.searchParams.delete('tab');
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
    return <PageState kind="loading" title="Loading provisioning" message="Confirming which tenant your session is authorized for." />;
  }
  if (!tenant.tenantId) {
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
  const tenantId = tenant.tenantId;

  return (
    <div className="provisioning" data-evidence={session.evidenceClass} data-tenant-bound="true">
      <p className="provisioning__evidence" data-evidence-label="true">{evidenceLabel(session.evidenceClass)}</p>
      {tenant.count > 1 ? (
        <p className="provisioning__hint">Showing the first of {tenant.count} tenants you are authorized for.</p>
      ) : null}
      <div className="workspace-tabs" role="tablist" aria-label="Provisioning and discovery views">
        {TABS.map((tab, index) => (
          <button
            key={tab.id}
            ref={(element) => { tabRefs.current[tab.id] = element; }}
            type="button"
            role="tab"
            id={`provisioning-tab-${tab.id}`}
            aria-controls={`provisioning-panel-${tab.id}`}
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
          id={`provisioning-panel-${tab.id}`}
          aria-labelledby={`provisioning-tab-${tab.id}`}
          hidden={active !== tab.id}
          tabIndex={0}
          className="provisioning__tabpanel"
        >
          {!visited.has(tab.id) ? null
            : tab.id === 'review' ? <ReviewQueuePanel session={session} tenantId={tenantId} />
              : tab.id === 'discovery' ? <DiscoveryPanel session={session} tenantId={tenantId} />
                : tab.id === 'credentials' ? <CredentialProfilesPanel session={session} tenantId={tenantId} />
                  : <RecurringAssignmentsPanel session={session} tenantId={tenantId} />}
        </div>
      ))}
    </div>
  );
};
