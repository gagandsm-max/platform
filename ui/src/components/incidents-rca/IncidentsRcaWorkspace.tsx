import React, { useEffect, useState } from 'react';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import { evidenceLabel } from '../../platform/entity-monitoring';
import type { FeatureAvailability } from '../../platform/feature-availability';
import { readTenantScopes } from '../../platform/home-overview-client';
import { PageState } from '../PageState';
import { IncidentConsole } from './IncidentConsole';
import { IncidentWorkspace } from './IncidentWorkspace';
import { ServiceHealthWorkspace } from './TopologyAndImpact';

/** Workspaces served by the incident, RCA, topology and service-impact routes. */
export const INCIDENTS_RCA_WORKSPACE_IDS: ReadonlySet<string> = new Set(['ui-005', 'ui-056', 'ui-057', 'ui-058']);

interface IncidentsRcaWorkspaceProps {
  readonly workspaceId: string;
  readonly activeTab: string;
  readonly session: MonitoringSession | null;
  readonly onAvailability: (availability: FeatureAvailability) => void;
}

export const IncidentsRcaWorkspace: React.FC<IncidentsRcaWorkspaceProps> = ({ workspaceId, activeTab, session, onAvailability }) => {
  const [tenant, setTenant] = useState<{ loading: boolean; tenantId: string | null; count: number }>({ loading: true, tenantId: null, count: 0 });
  const [tenantKey, setTenantKey] = useState(0);

  useEffect(() => {
    if (!session) return undefined;
    let cancelled = false;
    setTenant({ loading: true, tenantId: null, count: 0 });
    readTenantScopes(session).then((scopes) => {
      if (!cancelled) setTenant({ loading: false, tenantId: scopes[0] ?? null, count: scopes.length });
    });
    return () => {
      cancelled = true;
    };
  }, [session, tenantKey]);

  if (!session) {
    return (
      <PageState
        kind="session-expired"
        title="Sign in to see incidents"
        message="Incidents, analysis and service impact are read live for your tenant after you sign in. Nothing is shown in their place."
      />
    );
  }
  if (tenant.loading) {
    return <PageState kind="loading" title="Loading" message="Confirming which tenant your session is authorized for." />;
  }
  if (!tenant.tenantId) {
    return (
      <PageState
        kind="permission-restricted"
        title="No authorized tenant"
        message="No tenant could be confirmed for your session. Your sign-in may have ended, or your account has no tenant access."
        actionLabel="Try again"
        onAction={() => setTenantKey((key) => key + 1)}
      />
    );
  }
  const tenantId = tenant.tenantId;

  return (
    <div className="incident-rca__root" data-evidence={session.evidenceClass}>
      <p className="incident-rca__hint" data-evidence-label="true">{evidenceLabel(session.evidenceClass)}</p>
      {tenant.count > 1 ? <p className="incident-rca__hint">Showing the first of {tenant.count} tenants you are authorized for.</p> : null}
      {workspaceId === 'ui-056' ? (
        <IncidentConsole key={activeTab} session={session} tenantId={tenantId} activeTab={activeTab} onAvailability={onAvailability} />
      ) : workspaceId === 'ui-057' || workspaceId === 'ui-058' ? (
        <IncidentWorkspace session={session} tenantId={tenantId} mode={workspaceId === 'ui-058' ? 'rca' : 'detail'} activeTab={activeTab} onAvailability={onAvailability} />
      ) : (
        <ServiceHealthWorkspace session={session} tenantId={tenantId} activeTab={activeTab} onAvailability={onAvailability} />
      )}
    </div>
  );
};
