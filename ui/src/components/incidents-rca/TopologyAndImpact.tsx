import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { availabilityFromRead, type FeatureAvailability } from '../../platform/feature-availability';
import {
  getServiceImpact,
  getTopologyGraph,
  type ServiceImpactRecord,
  type TopologyGraphRecord,
} from '../../platform/incident-rca-client';
import { dependencyRows, entityLabel, formatWhen } from '../../platform/incident-rca-vm';
import { isUuid } from '../../platform/metric-observations';
import { readDataState } from '../../platform/provisioning-vm';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { ReadStatus } from '../provisioning/ProvisioningStatus';
import { ImpactedServicesTable } from './RcaPanels';
import { Field, useEntityNames } from './shared';

/** Freshness-filtered dependency edges as an accessible table (no graph rendering). */
export const TopologyPanel: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  entityId?: string | null;
  headingId: string;
  title: string;
  onAvailability?: (availability: FeatureAvailability) => void;
}> = ({ session, tenantId, entityId = null, headingId, title, onAvailability }) => {
  const [key, setKey] = useState(0);
  const [read, setRead] = useState<{ loading: boolean; failure: CoreFailure | null; graph: TopologyGraphRecord | null }>({ loading: true, failure: null, graph: null });

  useEffect(() => {
    const controller = new AbortController();
    setRead((current) => ({ ...current, loading: true, failure: null }));
    getTopologyGraph(session, tenantId, { entityId }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setRead(next.kind === 'ok' ? { loading: false, failure: null, graph: next.graph } : { loading: false, failure: next, graph: null });
      onAvailability?.(availabilityFromRead('Dependency topology', next.kind === 'ok' ? null : next).availability);
    });
    return () => controller.abort();
  }, [session, tenantId, entityId, key, onAvailability]);

  // Resolve endpoint names only after the graph arrives so the lookup set does not expand
  // mid-flight (that abort/retry race previously left edge endpoints as "name not available").
  const names = useEntityNames(
    session,
    tenantId,
    read.graph
      ? [...read.graph.edges.flatMap((edge) => [edge.srcEntityId, edge.dstEntityId]), entityId]
      : [],
  );

  if (read.failure && read.failure.kind === 'not-found') {
    return <FeatureAvailabilityNotice status={availabilityFromRead('Dependency topology', read.failure)} />;
  }
  const state = readDataState({ loading: read.loading, failure: read.failure, itemCount: read.graph ? read.graph.edges.length : null }, 'collection');
  const rows = read.graph ? dependencyRows(read.graph.edges, names) : [];

  return (
    <section className="incident-rca__panel" aria-labelledby={headingId} data-testid="topology-panel">
      <h3 id={headingId}>{title}</h3>
      <p className="incident-rca__hint">
        Only dependencies whose last observation is still within its freshness window are shown
        {read.graph ? ` (as of ${formatWhen(read.graph.asOf)})` : ''}
        {entityId ? `, for ${entityLabel(entityId, names)}` : ''}. Expired dependencies are left out rather than shown as current.
      </p>
      <div className="incident-rca__actions"><button type="button" onClick={() => setKey((k) => k + 1)}>Refresh dependencies</button></div>
      <ReadStatus
        state={state}
        failure={read.failure}
        scope="collection"
        loadingTitle="Loading dependencies"
        emptyTitle="No current dependencies"
        emptyMessage="No dependency is fresh enough to show. This does not mean the entities are independent; dependencies may not have been observed recently."
        onRetry={() => setKey((k) => k + 1)}
      />
      {state === 'normal' ? (
        <div className="incident-rca__table-scroll" role="region" aria-label="Dependencies table" tabIndex={0}>
          <table className="incident-rca__table" data-testid="topology-table">
            <caption className="sr-only">Current dependencies: each row reads as "From" relationship "To"</caption>
            <thead>
              <tr>
                <th scope="col">From</th>
                <th scope="col">Relationship</th>
                <th scope="col">To</th>
                <th scope="col">Confidence</th>
                <th scope="col">Source</th>
                <th scope="col">Fresh until</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.edgeId}>
                  <td>{row.from}</td>
                  <td>{row.relationship}</td>
                  <td>{row.to}</td>
                  <td>{row.confidence}</td>
                  <td>{row.provenance}</td>
                  <td>{formatWhen(row.freshUntil)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : null}
    </section>
  );
};

/** Current redundancy-aware impact for one business service. */
export const ServiceImpactCheck: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  serviceId: string;
  onAvailability?: (availability: FeatureAvailability) => void;
}> = ({ session, tenantId, serviceId, onAvailability }) => {
  const [key, setKey] = useState(0);
  const [read, setRead] = useState<{ loading: boolean; failure: CoreFailure | null; impacts: readonly ServiceImpactRecord[] | null }>({ loading: true, failure: null, impacts: null });

  useEffect(() => {
    const controller = new AbortController();
    setRead({ loading: true, failure: null, impacts: null });
    getServiceImpact(session, tenantId, serviceId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setRead(next.kind === 'ok' ? { loading: false, failure: null, impacts: next.impacts } : { loading: false, failure: next, impacts: null });
      onAvailability?.(availabilityFromRead('Service impact', next.kind === 'ok' ? null : next).availability);
    });
    return () => controller.abort();
  }, [session, tenantId, serviceId, key, onAvailability]);

  if (read.failure && read.failure.kind === 'not-found') {
    return <FeatureAvailabilityNotice status={availabilityFromRead('Service impact', read.failure)} />;
  }
  if (read.loading || read.failure || !read.impacts) {
    return (
      <ReadStatus
        state={readDataState({ loading: read.loading, failure: read.failure, itemCount: null }, 'item')}
        failure={read.failure}
        scope="item"
        loadingTitle="Checking service impact"
        emptyTitle="Service impact unavailable"
        emptyMessage="Service impact could not be shown."
        onRetry={() => setKey((k) => k + 1)}
      />
    );
  }
  const own = read.impacts.filter((impact) => impact.serviceId.toLowerCase() === serviceId.toLowerCase());
  const others = read.impacts.filter((impact) => impact.serviceId.toLowerCase() !== serviceId.toLowerCase());
  return (
    <div className="incident-rca__stack" data-testid="service-impact-check">
      <ImpactedServicesTable
        services={own}
        caption="Current impact on this service"
        emptyMessage="The Core returned no impact assessment for this service. It may have no members defined, or it may not exist for your tenant. This is not a healthy result."
      />
      {others.length > 0 ? (
        <>
          <p className="incident-rca__hint">Other services that share members with this service:</p>
          <ImpactedServicesTable services={others} caption="Other services sharing members" emptyMessage="" />
        </>
      ) : null}
      <div className="incident-rca__actions"><button type="button" onClick={() => setKey((k) => k + 1)}>Check again</button></div>
    </div>
  );
};

/** UI-005 Business Service Health over the topology and service-impact routes. */
export const ServiceHealthWorkspace: React.FC<{
  session: CoreApiSession;
  tenantId: string;
  activeTab: string;
  onAvailability: (availability: FeatureAvailability) => void;
}> = ({ session, tenantId, activeTab, onAvailability }) => {
  const initial = new URLSearchParams(window.location.search).get('service');
  const [serviceId, setServiceId] = useState<string | null>(initial && isUuid(initial) ? initial.toLowerCase() : null);
  const [draft, setDraft] = useState(serviceId ?? '');
  const [error, setError] = useState<string | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (activeTab !== 'Dependencies' && activeTab !== 'Topology' && activeTab !== 'Health') onAvailability('unavailable');
  }, [activeTab, onAvailability]);

  if (activeTab === 'Dependencies' || activeTab === 'Topology') {
    return (
      <div className="incident-rca">
        <TopologyPanel session={session} tenantId={tenantId} headingId="service-topology-heading" title="Current dependencies" onAvailability={onAvailability} />
      </div>
    );
  }
  if (activeTab !== 'Health') {
    return (
      <FeatureAvailabilityNotice
        headingLevel={2}
        status={{
          availability: 'unavailable',
          title: `${activeTab} is not available for business services yet`,
          detail: 'The Core does not expose this view for business services in this release. Nothing is shown in its place.',
          code: null,
        }}
      />
    );
  }

  return (
    <div className="incident-rca" data-testid="service-health">
      <section className="incident-rca__panel" aria-labelledby="service-health-heading">
        <h2 id="service-health-heading">Service impact</h2>
        <p className="incident-rca__hint">
          The Core does not list business services to the browser yet. Open a service from an incident's impact view,
          or enter the service reference you were given.
        </p>
        <form
          className="incident-rca__filters"
          noValidate
          onSubmit={(event) => {
            event.preventDefault();
            const value = draft.trim();
            if (!isUuid(value)) {
              setError('Enter a service reference in the form 8-4-4-4-12 hexadecimal characters.');
              inputRef.current?.focus();
              return;
            }
            setError(null);
            setServiceId(value.toLowerCase());
            window.history.replaceState(window.history.state, '', `${window.location.pathname}?service=${encodeURIComponent(value.toLowerCase())}`);
          }}
        >
          <Field id="service-health-reference" label="Service reference" error={error ?? undefined}>
            {(aria) => <input {...aria} ref={inputRef} type="text" value={draft} maxLength={36} spellCheck={false} onChange={(event) => setDraft(event.target.value)} />}
          </Field>
          <button type="submit">Check impact</button>
        </form>
      </section>
      {serviceId ? <ServiceImpactCheck key={serviceId} session={session} tenantId={tenantId} serviceId={serviceId} /> : null}
      <TopologyPanel session={session} tenantId={tenantId} headingId="service-health-topology-heading" title="Current dependencies" onAvailability={onAvailability} />
    </div>
  );
};
