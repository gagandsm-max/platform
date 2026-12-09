import React, { useEffect, useMemo, useState } from 'react';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import { readTenantScopes } from '../../platform/home-overview-client';
import {
  parseHealthQueryScope,
  pathnameWithHealthQueryScope,
  type HealthQueryScope,
} from '../../platform/health-overview-query-contract';
import { listSites, type SiteRecord } from '../../platform/sites-client';

interface HealthOverviewScopeControlProps {
  readonly session: MonitoringSession;
  readonly pathname: string;
  readonly locationSearch: string;
  readonly onNavigatePath: (href: string) => void;
}

type ScopeParse =
  | { readonly ok: true; readonly scope: HealthQueryScope }
  | { readonly ok: false; readonly message: string };

function parseScopeFromSearch(search: string): ScopeParse {
  try {
    const params = new URLSearchParams(search.startsWith('?') ? search.slice(1) : search);
    return { ok: true, scope: parseHealthQueryScope(params) };
  } catch (error) {
    const message = error instanceof Error ? error.message : 'Invalid health query scope';
    return { ok: false, message };
  }
}

export const HealthOverviewScopeControl: React.FC<HealthOverviewScopeControlProps> = ({
  session,
  pathname,
  locationSearch,
  onNavigatePath,
}) => {
  const parsed = useMemo(() => parseScopeFromSearch(locationSearch), [locationSearch]);
  const [tenantId, setTenantId] = useState<string | null>(null);
  const [sites, setSites] = useState<{
    readonly loading: boolean;
    readonly items: readonly SiteRecord[] | null;
    readonly failed: boolean;
  }>({ loading: true, items: null, failed: false });
  const [serviceDraft, setServiceDraft] = useState('');
  const [serviceIssue, setServiceIssue] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    void readTenantScopes(session).then((scopes) => {
      if (!cancelled) setTenantId(scopes[0] ?? null);
    });
    return () => {
      cancelled = true;
    };
  }, [session]);

  useEffect(() => {
    if (!tenantId) {
      setSites({ loading: false, items: null, failed: false });
      return undefined;
    }
    const controller = new AbortController();
    setSites({ loading: true, items: null, failed: false });
    void listSites(session, tenantId, { page: 1, limit: 50 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setSites(next.kind === 'ok'
        ? { loading: false, items: next.page.items, failed: false }
        : { loading: false, items: null, failed: true });
    });
    return () => controller.abort();
  }, [session, tenantId]);

  useEffect(() => {
    if (parsed.ok && parsed.scope.kind === 'service') {
      setServiceDraft(parsed.scope.serviceId);
      return;
    }
    // Clear stale paste when leaving service scope (tenant/site/group).
    setServiceDraft('');
    setServiceIssue(null);
  }, [parsed]);

  const navigateScope = (scope: HealthQueryScope) => {
    onNavigatePath(pathnameWithHealthQueryScope(pathname, scope, locationSearch));
  };

  const selectedSiteId = parsed.ok && parsed.scope.kind === 'site' ? parsed.scope.siteId : '';
  const scopeLocksSite = parsed.ok && parsed.scope.kind !== 'tenant' && parsed.scope.kind !== 'site';

  const applyServiceScope = (event: React.FormEvent) => {
    event.preventDefault();
    setServiceIssue(null);
    const value = serviceDraft.trim();
    try {
      parseHealthQueryScope({ service_id: value });
      navigateScope({ kind: 'service', serviceId: value });
    } catch (error) {
      setServiceIssue(error instanceof Error ? error.message : 'service_id must be a canonical UUID');
    }
  };

  return (
    <section
      className="health-overview__scope-control"
      aria-label="Health overview query scope"
      data-scope-valid={parsed.ok ? 'true' : 'false'}
    >
      {!parsed.ok ? (
        <p className="health-overview__scope-error" role="alert">
          {parsed.message}. Health aggregates cannot load until the URL scope is corrected.
          <button type="button" onClick={() => navigateScope({ kind: 'tenant' })}>
            Reset to tenant-wide scope
          </button>
        </p>
      ) : null}

      <label className="health-overview__scope-site">
        Site scope
        <select
          value={selectedSiteId}
          disabled={!tenantId || sites.loading || scopeLocksSite}
          aria-description="Loads health summary and grid for one site from the Sites inventory API. Cleared selection uses tenant-wide scope."
          onChange={(event) => {
            const siteId = event.target.value;
            navigateScope(siteId ? { kind: 'site', siteId } : { kind: 'tenant' });
          }}
          data-testid="health-overview-site-scope"
        >
          <option value="">All sites (tenant scope)</option>
          {sites.items?.map((site) => (
            <option key={site.siteId} value={site.siteId}>
              {site.name}
            </option>
          ))}
        </select>
      </label>

      {sites.failed ? (
        <p className="health-overview__scope-hint">
          Sites list could not be loaded. Site scope selection is unavailable until the inventory read succeeds.
        </p>
      ) : null}

      {parsed.ok && parsed.scope.kind === 'group' ? (
        <p className="health-overview__scope-hint">
          URL is scoped by <code>group_id</code>. Clear that query parameter or use tenant/site scope controls to change scope.
        </p>
      ) : null}

      {parsed.ok && parsed.scope.kind === 'service' ? (
        <p className="health-overview__scope-hint">
          Service scope: <code>{parsed.scope.serviceId}</code>
          {' '}
          <button type="button" onClick={() => navigateScope({ kind: 'tenant' })}>
            Clear service scope
          </button>
        </p>
      ) : null}

      <details className="health-overview__scope-service">
        <summary>Service scope (UUID only)</summary>
        <p className="health-overview__scope-hint">
          Platform does not expose a service inventory picker here. Paste a canonical service UUID from your CMDB or deep link.
        </p>
        <form onSubmit={applyServiceScope}>
          <label>
            service_id
            <input
              type="text"
              name="service_id"
              value={serviceDraft}
              onChange={(event) => setServiceDraft(event.target.value)}
              autoComplete="off"
              spellCheck={false}
              disabled={parsed.ok && parsed.scope.kind === 'group'}
              aria-invalid={serviceIssue ? true : undefined}
            />
          </label>
          {serviceIssue ? <p role="alert">{serviceIssue}</p> : null}
          <button type="submit" disabled={!serviceDraft.trim()}>Apply service scope</button>
        </form>
      </details>
    </section>
  );
};