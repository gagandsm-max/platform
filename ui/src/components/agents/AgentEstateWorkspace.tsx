import React, { useEffect, useState } from 'react';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import { isAbortFailure, readCurrentTenantId, type CoreFailure } from '../../platform/core-api-http';
import {
  AGENT_PAGE_DEFAULT_LIMIT,
  agentLabel,
  getAgent,
  listAgents,
  type AgentInventoryRecord,
} from '../../platform/agent-inventory-client';
import { codeLabel } from '../../platform/customer-labels';
import { readDataState } from '../../platform/provisioning-vm';
import { ReadStatus, TechnicalDetails } from '../provisioning/ProvisioningStatus';
import { PageState } from '../PageState';

interface AgentEstateWorkspaceProps {
  session: MonitoringSession;
  activeTab: string;
}

/**
 * Agent Estate Overview bound to GET …/agents inventory (c732 / composition heads).
 * Versions / Health / Updates / Edge Tests stay unavailable — no reviewed browser contracts.
 * controlStatus and heartbeat are control-plane inventory only, never host health proof.
 * Opaque identities (e.g. branch/@ node) load detail via exact ?agentId= filter.
 */
export const AgentEstateWorkspace: React.FC<AgentEstateWorkspaceProps> = ({ session, activeTab }) => {
  const [loading, setLoading] = useState(true);
  const [failure, setFailure] = useState<CoreFailure | null>(null);
  const [tenantId, setTenantId] = useState<string | null>(null);
  const [items, setItems] = useState<readonly AgentInventoryRecord[] | null>(null);
  const [total, setTotal] = useState<number | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [page, setPage] = useState(1);
  const [reloadKey, setReloadKey] = useState(0);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [detail, setDetail] = useState<{
    loading: boolean;
    failure: CoreFailure | null;
    agent: AgentInventoryRecord | null;
  }>({ loading: false, failure: null, agent: null });
  const [detailKey, setDetailKey] = useState(0);

  useEffect(() => {
    if (activeTab !== 'Overview') return undefined;
    const controller = new AbortController();
    setLoading(true);
    setFailure(null);
    void (async () => {
      const tenant = await readCurrentTenantId(session, controller.signal);
      if (controller.signal.aborted) return;
      if (tenant.kind !== 'ok') {
        if (isAbortFailure(tenant)) return;
        setTenantId(null);
        setItems(null);
        setTotal(null);
        setHasMore(false);
        setFailure(tenant);
        setLoading(false);
        return;
      }
      setTenantId(tenant.tenantId);
      const next = await listAgents(
        session,
        tenant.tenantId,
        { page, limit: AGENT_PAGE_DEFAULT_LIMIT },
        controller.signal,
      );
      if (controller.signal.aborted) return;
      if (next.kind === 'ok') {
        setItems(next.page.items);
        setTotal(next.page.total);
        setHasMore(next.page.hasMore);
        setFailure(null);
      } else {
        setItems(null);
        setTotal(null);
        setHasMore(false);
        setFailure(next);
      }
      setLoading(false);
    })();
    return () => controller.abort();
  }, [session, activeTab, reloadKey, page]);

  useEffect(() => {
    if (activeTab !== 'Overview' || !tenantId || !selectedId) {
      setDetail({ loading: false, failure: null, agent: null });
      return undefined;
    }
    const controller = new AbortController();
    setDetail({ loading: true, failure: null, agent: null });
    void getAgent(session, tenantId, selectedId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setDetail(next.kind === 'ok'
        ? { loading: false, failure: null, agent: next.agent }
        : { loading: false, failure: next, agent: null });
    });
    return () => controller.abort();
  }, [session, activeTab, tenantId, selectedId, detailKey]);

  if (activeTab !== 'Overview') {
    return (
      <PageState
        kind="source-unavailable"
        title={`${activeTab} is not available yet`}
        message="Agent versions, host health, updates and edge-test surfaces need Core contracts beyond control inventory. Nothing is shown in their place."
      />
    );
  }

  // Successful empty later pages are not an empty tenant — keep Previous/Refresh available (FE402-R1).
  const emptyLaterPage = !loading && !failure && items !== null && items.length === 0 && page > 1;
  const state = emptyLaterPage
    ? 'normal'
    : readDataState(
      { loading, failure, itemCount: items ? items.length : null },
      'collection',
    );

  const changePage = (nextPage: number) => {
    setSelectedId(null);
    setDetail({ loading: false, failure: null, agent: null });
    setPage(nextPage);
  };

  const refresh = () => {
    setSelectedId(null);
    setDetail({ loading: false, failure: null, agent: null });
    setReloadKey((n) => n + 1);
  };

  const showPagination = items !== null && !failure && (page > 1 || hasMore);

  return (
    <section className="provisioning__panel" aria-labelledby="agent-estate-heading" data-testid="agent-estate-overview">
      <h2 id="agent-estate-heading">Authorized Agents</h2>
      <p className="provisioning__hint">
        Control-plane inventory from Core Agent registration. Control status is not host online
        health; heartbeat timestamps are enrollment observations only and do not declare an Agent down.
      </p>
      <div className="provisioning__actions">
        <button type="button" onClick={refresh}>Refresh</button>
      </div>
      <ReadStatus
        state={emptyLaterPage ? 'empty' : state}
        failure={failure}
        scope="collection"
        loadingTitle="Loading Agents"
        emptyTitle={emptyLaterPage ? 'No Agents on this page' : 'No Agents in this tenant'}
        emptyMessage={emptyLaterPage
          ? 'This page no longer has Agents (inventory may have shrunk). Use Previous or Refresh — rows are not invented.'
          : 'Core returned an empty Agent inventory for this tenant.'}
        onRetry={refresh}
      />
      {emptyLaterPage ? (
        <>
          <p className="provisioning__hint" data-testid="agent-estate-total">
            Showing 0
            {total != null ? ` of ${total}` : ''}
            {` · page ${page}`}
            {tenantId ? ` · tenant ${tenantId}` : ''}
          </p>
          <div className="provisioning__actions" role="group" aria-label="Agent inventory pagination" data-testid="agent-estate-pagination">
            <button type="button" disabled={loading} onClick={() => changePage(Math.max(1, page - 1))}>
              Previous
            </button>
            <button type="button" disabled={!hasMore || loading} onClick={() => changePage(page + 1)}>
              Next
            </button>
          </div>
          <TechnicalDetails summary={`GET /agents page ${page} · limit ${AGENT_PAGE_DEFAULT_LIMIT} · rows 0 (empty later page)`} />
        </>
      ) : null}
      {state === 'normal' && items && items.length > 0 ? (
        <>
          <div className="provisioning__table-scroll" role="region" aria-label="Agent inventory table" tabIndex={0}>
            <table className="provisioning__table" data-testid="agent-estate-table">
              <caption className="sr-only">Agent control inventory</caption>
              <thead>
                <tr>
                  <th scope="col">Agent</th>
                  <th scope="col">System name</th>
                  <th scope="col">Control status</th>
                  <th scope="col">Binding</th>
                  <th scope="col">Assigned Sensor</th>
                </tr>
              </thead>
              <tbody>
                {items.map((agent) => (
                  <tr key={agent.agentId} data-agent-id={agent.agentId}>
                    <td>
                      <button
                        type="button"
                        className="provisioning__row-link"
                        aria-current={selectedId === agent.agentId ? true : undefined}
                        data-testid={`agent-estate-pick-${encodeURIComponent(agent.agentId)}`}
                        data-agent-pick={agent.agentId}
                        onClick={() => {
                          setSelectedId(agent.agentId);
                          setDetailKey((n) => n + 1);
                        }}
                      >
                        {agent.agentId}
                      </button>
                    </td>
                    <td>{agent.systemName ?? 'Not reported'}</td>
                    <td>{codeLabel(agent.controlStatus)}</td>
                    <td>{agent.bindingState ? codeLabel(agent.bindingState) : 'Not bound'}</td>
                    <td>{agent.sensorId ?? 'None'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <p className="provisioning__hint" data-testid="agent-estate-total">
            Showing {items.length}
            {total != null ? ` of ${total}` : ''}
            {` · page ${page}`}
            {tenantId ? ` · tenant ${tenantId}` : ''}
          </p>
          {showPagination ? (
            <div className="provisioning__actions" role="group" aria-label="Agent inventory pagination" data-testid="agent-estate-pagination">
              <button type="button" disabled={page <= 1 || loading} onClick={() => changePage(Math.max(1, page - 1))}>
                Previous
              </button>
              <button type="button" disabled={!hasMore || loading} onClick={() => changePage(page + 1)}>
                Next
              </button>
            </div>
          ) : null}
          <TechnicalDetails summary={`GET /agents page ${page} · limit ${AGENT_PAGE_DEFAULT_LIMIT} · rows ${items.length}`} />
          {selectedId ? (
            <section className="provisioning__panel" aria-labelledby="agent-estate-detail-heading" data-testid="agent-estate-detail">
              <h3 id="agent-estate-detail-heading">Agent detail</h3>
              <ReadStatus
                state={readDataState({
                  loading: detail.loading,
                  failure: detail.failure,
                  itemCount: detail.agent ? 1 : null,
                }, 'item')}
                failure={detail.failure}
                scope="item"
                loadingTitle="Loading Agent"
                emptyTitle="Agent not available"
                emptyMessage="The Agent detail could not be shown."
                onRetry={() => setDetailKey((n) => n + 1)}
              />
              {detail.agent ? (
                <>
                  <dl className="provisioning__facts">
                    <div><dt>Agent</dt><dd>{detail.agent.agentId}</dd></div>
                    <div><dt>System name</dt><dd>{detail.agent.systemName ?? 'Not reported'}</dd></div>
                    <div><dt>Control status</dt><dd>{codeLabel(detail.agent.controlStatus)}</dd></div>
                    <div><dt>Site</dt><dd>{detail.agent.siteId ?? 'Not set'}</dd></div>
                    <div><dt>Entity</dt><dd>{detail.agent.entityId ?? 'Not bound'}</dd></div>
                    <div><dt>Binding state</dt><dd>{detail.agent.bindingState ? codeLabel(detail.agent.bindingState) : 'Not bound'}</dd></div>
                    <div><dt>First enrolled</dt><dd>{detail.agent.firstEnrolledAt ?? 'Not reported'}</dd></div>
                    <div><dt>Last heartbeat observed</dt><dd>{detail.agent.lastHeartbeatAt ?? 'Not reported'}</dd></div>
                    <div><dt>Assigned Sensor</dt><dd>{detail.agent.sensorId ?? 'None'}</dd></div>
                    <div>
                      <dt>Assignment</dt>
                      <dd>
                        {detail.agent.assignmentStatus
                          ? `${codeLabel(detail.agent.assignmentStatus)}${detail.agent.assignmentGeneration != null ? ` · generation ${detail.agent.assignmentGeneration}` : ''}`
                          : 'Not reported'}
                      </dd>
                    </div>
                  </dl>
                  <p className="provisioning__hint">
                    {agentLabel(detail.agent)}. This inventory view does not claim OS, version, buffer, CPU or live host health.
                  </p>
                </>
              ) : null}
            </section>
          ) : (
            <p className="provisioning__hint">Choose an Agent to load its control inventory detail.</p>
          )}
        </>
      ) : null}
    </section>
  );
};
