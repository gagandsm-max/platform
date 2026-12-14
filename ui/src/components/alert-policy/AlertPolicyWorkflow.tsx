import React, { useCallback, useEffect, useRef, useState } from 'react';
import type { CoreFailure, Page } from '../../platform/core-api-http';
import { evidenceLabel, type MonitoringSession } from '../../platform/entity-monitoring';
import { availabilityFromRead } from '../../platform/feature-availability';
import { readTenantScopes } from '../../platform/home-overview-client';
import { POLICY_LIFECYCLE_STATES, listAlertPolicies, type AlertPolicySummary, type PolicyLifecycleState } from '../../platform/alert-policy-client';
import { lifecycleLabel, policyFailure } from '../../platform/alert-policy-vm';
import { technicalSummary } from '../../platform/provisioning-vm';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { PageState } from '../PageState';
import { OutcomeNotice, TechnicalDetails } from '../provisioning/ProvisioningStatus';
import { AlertPolicyDetail } from './AlertPolicyDetail';
import { AlertPolicyForm } from './AlertPolicyForm';
import './alert-policy.css';

export const POLICY_PAGE_SIZE = 25;
export type PolicySurfaceAvailability = 'loading' | 'live' | 'unavailable';

interface AlertPolicyWorkflowProps {
  session: MonitoringSession | null;
  /** Reports whether the policy source answered, for the workspace header badge. */
  onAvailability?: (availability: PolicySurfaceAvailability) => void;
}

type ListState = { loading: boolean; failure: CoreFailure | null; page: Page<AlertPolicySummary> | null };
const when = (iso: string) => iso.replace('T', ' ').replace(/\.\d+Z$|Z$/, ' UTC');

export const AlertPolicyWorkflow: React.FC<AlertPolicyWorkflowProps> = ({ session, onAvailability }) => {
  const [tenant, setTenant] = useState<{ loading: boolean; tenantId: string | null; count: number }>({ loading: true, tenantId: null, count: 0 });
  const [tenantKey, setTenantKey] = useState(0);
  const [page, setPage] = useState(1);
  const [lifecycle, setLifecycle] = useState<PolicyLifecycleState | ''>('');
  const [listKey, setListKey] = useState(0);
  const [list, setList] = useState<ListState>({ loading: true, failure: null, page: null });
  const [everLoaded, setEverLoaded] = useState(false);
  const [pagedByUser, setPagedByUser] = useState(false);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const [created, setCreated] = useState<AlertPolicySummary | null>(null);
  const createdRef = useRef<HTMLDivElement>(null);
  const listHeadingRef = useRef<HTMLHeadingElement>(null);
  const returnFocus = useRef<HTMLElement | null>(null);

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

  const tenantId = tenant.tenantId;
  useEffect(() => {
    if (!session || !tenantId) return undefined;
    const controller = new AbortController();
    setList((c) => ({ ...c, loading: true, failure: null }));
    listAlertPolicies(session, tenantId, { page, limit: POLICY_PAGE_SIZE, lifecycle: lifecycle || null }, controller.signal).then((r) => {
      if (controller.signal.aborted) return;
      if (r.kind === 'ok') {
        setList({ loading: false, failure: null, page: r.page });
        setEverLoaded(true);
      } else {
        setList({ loading: false, failure: r, page: null });
      }
    });
    return () => controller.abort();
  }, [session, tenantId, page, lifecycle, listKey]);

  const firstReadFailure = !everLoaded && !list.loading ? list.failure : null;
  useEffect(() => {
    if (!onAvailability) return;
    if (!session || tenant.loading || (!everLoaded && list.loading)) onAvailability('loading');
    else if (!tenantId || firstReadFailure) onAvailability('unavailable');
    else if (everLoaded) onAvailability('live');
  }, [onAvailability, session, tenant.loading, tenantId, everLoaded, list.loading, firstReadFailure]);

  useEffect(() => {
    if (created) createdRef.current?.focus();
  }, [created]);

  const onPolicyChanged = useCallback((next: AlertPolicySummary) => {
    setList((c) => (c.page
      ? { ...c, page: { ...c.page, items: c.page.items.map((p) => (p.policyId === next.policyId ? next : p)) } }
      : c));
  }, []);

  if (!session) {
    return <PageState kind="permission-restricted" title="Sign in to manage alert policies" message="Alert policies are read from your Core after you sign in. Nothing is shown in their place." />;
  }
  if (tenant.loading) {
    return <PageState kind="loading" title="Loading alert policies" message="Confirming which tenant your session is authorized for." />;
  }
  if (!tenantId) {
    return (
      <PageState kind="permission-restricted" title="No authorized tenant"
        message="No tenant could be confirmed for your session. Sign in again or ask an administrator."
        actionLabel="Try again" onAction={() => setTenantKey((k) => k + 1)} />
    );
  }

  if (firstReadFailure) {
    return (
      <div className="alert-policy" data-testid="alert-policy-unavailable">
        <FeatureAvailabilityNotice status={availabilityFromRead('Alert policies', firstReadFailure)} headingLevel={2} />
        <div className="provisioning__actions">
          <button type="button" className="button button--secondary" onClick={() => setListKey((k) => k + 1)}>Try again</button>
        </div>
      </div>
    );
  }

  const items = list.page?.items ?? null;
  const select = (policyId: string, trigger: HTMLElement) => {
    returnFocus.current = trigger;
    setCreated(null);
    setCreating(false);
    setSelectedId(policyId);
  };

  return (
    <div className="alert-policy provisioning" data-evidence={session.evidenceClass} data-tenant-bound="true">
      <p className="provisioning__evidence" data-evidence-label="true">{evidenceLabel(session.evidenceClass)}</p>
      {tenant.count > 1 ? <p className="provisioning__hint">Showing the first of {tenant.count} tenants you are authorized for.</p> : null}
      <p className="provisioning__hint">
        Policies move through Draft, Backtest and Shadow before they can be activated. Only an active policy raises customer alerts.
      </p>
      <div className="provisioning__toolbar">
        <button type="button" className="button button--primary" onClick={(event) => {
          returnFocus.current = event.currentTarget;
          setCreated(null);
          setSelectedId(null);
          setCreating(true);
        }}>New alert policy</button>
        <div className="provisioning__field alert-policy__filter">
          <label htmlFor="alert-policy-stage-filter">Stage</label>
          <select id="alert-policy-stage-filter" value={lifecycle} onChange={(e) => {
            setLifecycle(e.target.value as PolicyLifecycleState | '');
            setPage(1);
            setPagedByUser(false);
          }}>
            <option value="">All stages</option>
            {POLICY_LIFECYCLE_STATES.map((s) => <option key={s} value={s}>{lifecycleLabel(s)}</option>)}
          </select>
        </div>
        <button type="button" onClick={() => setListKey((k) => k + 1)}>Refresh</button>
      </div>

      {created && created.lifecycleState === 'DRAFT' ? (
        <OutcomeNotice ref={createdRef} tone="success" title="Draft policy created"
          message={`“${created.name}” was created as a draft (version ${created.currentVersionNo ?? 1}). It does not raise customer alerts until it passes backtest and shadow and is activated.`}
          technical={`policy ${created.policyId} · revision ${created.version} · stage ${created.lifecycleState}`} testId="alert-policy-created" />
      ) : null}

      {creating ? (
        <AlertPolicyForm
          session={session}
          tenantId={tenantId}
          mode={{ kind: 'create' }}
          onCreated={(policy) => {
            setCreating(false);
            setCreated(policy);
            setLifecycle('');
            setPage(1);
            setListKey((k) => k + 1);
            setSelectedId(policy.policyId);
          }}
          onVersionCreated={() => undefined}
          onStale={() => setListKey((k) => k + 1)}
          onCancel={() => { setCreating(false); returnFocus.current?.focus(); }}
        />
      ) : null}

      <div className="provisioning__split alert-policy__split">
        <section className="provisioning__column" aria-labelledby="alert-policy-list-heading" aria-busy={list.loading ? 'true' : undefined}>
          <h2 id="alert-policy-list-heading" ref={listHeadingRef} tabIndex={-1}>Alert policies</h2>
          {list.loading && !items ? <PageState kind="loading" title="Loading alert policies" message="Reading policies for your tenant." /> : null}
          {list.failure ? (
            <div className="provisioning__read-failure">
              <PageState kind={policyFailure(list.failure, 'read').state} title="Policies could not be loaded"
                message={policyFailure(list.failure, 'read').message} actionLabel="Try again" onAction={() => setListKey((k) => k + 1)} />
              <TechnicalDetails summary={technicalSummary(list.failure)} />
            </div>
          ) : null}
          {items && items.length === 0 ? (
            <PageState kind="empty"
              title={lifecycle ? `No policies in ${lifecycleLabel(lifecycle)}` : page > 1 ? 'No more policies' : 'No alert policies yet'}
              message={lifecycle
                ? 'The Core returned no policies in this stage on this page. Choose another stage to see more.'
                : page > 1 ? 'There are no policies on this page. Go back to the previous page.' : 'The Core returned no alert policies for your tenant. Create one to start a governed policy lifecycle.'} />
          ) : null}
          {items && items.length > 0 ? (
            <div className="provisioning__table-scroll" role="region" aria-label="Alert policies table" tabIndex={0}>
              <table className="provisioning__table">
                <caption className="sr-only">Alert policies, page {page}</caption>
                <thead><tr><th scope="col">Name</th><th scope="col">Stage</th><th scope="col">Version</th><th scope="col">Evidence class</th><th scope="col">Updated</th></tr></thead>
                <tbody>
                  {items.map((p) => (
                    <tr key={p.policyId} data-policy-id={p.policyId} data-lifecycle={p.lifecycleState}>
                      <td>
                        <button type="button" className="provisioning__row-link alert-policy__row-link" aria-current={selectedId === p.policyId ? 'true' : undefined}
                          onClick={(event) => select(p.policyId, event.currentTarget)}>{p.name}</button>
                      </td>
                      <td>{lifecycleLabel(p.lifecycleState)}</td>
                      <td>{p.currentVersionNo ?? 'Not reported'}</td>
                      <td>{p.evidenceClass ?? 'Not reported'}</td>
                      <td>{when(p.updatedAt)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : null}
          {items ? (
            <div className="provisioning__pager" role="group" aria-label="Policy pages">
              <button type="button" disabled={page === 1 || list.loading} onClick={() => { setPagedByUser(true); setPage((p) => Math.max(1, p - 1)); }}>Previous</button>
              <span>Page {page} · {items.length} shown</span>
              <button type="button" disabled={!list.page?.hasMore || list.loading} onClick={() => { setPagedByUser(true); setPage((p) => p + 1); }}>Next</button>
            </div>
          ) : null}
          <p className="sr-only" role="status">{pagedByUser && list.page?.page === page ? `Page ${page} shown` : ''}</p>
        </section>

        {selectedId ? (
          <AlertPolicyDetail
            key={selectedId}
            session={session}
            tenantId={tenantId}
            policyId={selectedId}
            focusOnLoad={created?.policyId !== selectedId}
            onPolicyChanged={onPolicyChanged}
            onClose={() => {
              setSelectedId(null);
              (returnFocus.current && document.contains(returnFocus.current) ? returnFocus.current : listHeadingRef.current)?.focus();
            }}
          />
        ) : null}
      </div>
    </div>
  );
};
