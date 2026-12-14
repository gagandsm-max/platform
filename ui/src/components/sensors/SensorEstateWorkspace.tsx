import React, { useEffect, useState } from 'react';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import { isAbortFailure, readCurrentTenantId, type CoreFailure } from '../../platform/core-api-http';
import {
  getSensor,
  listSensors,
  sensorLabel,
  type SensorSummaryRecord,
} from '../../platform/sensor-inventory-client';
import { codeLabel } from '../../platform/customer-labels';
import { readDataState } from '../../platform/provisioning-vm';
import { ReadStatus, TechnicalDetails } from '../provisioning/ProvisioningStatus';
import { PageState } from '../PageState';

interface SensorEstateWorkspaceProps {
  session: MonitoringSession;
  activeTab: string;
}

/**
 * Sensor Estate Overview bound to GET …/sensors inventory.
 * Pools / Capacity / Versions stay unavailable — Core has no browser contracts for those yet.
 * capabilityState NOT_REPORTED is shown as enrolled inventory only, never as live health proof.
 */
export const SensorEstateWorkspace: React.FC<SensorEstateWorkspaceProps> = ({ session, activeTab }) => {
  const [loading, setLoading] = useState(true);
  const [failure, setFailure] = useState<CoreFailure | null>(null);
  const [tenantId, setTenantId] = useState<string | null>(null);
  const [items, setItems] = useState<readonly SensorSummaryRecord[] | null>(null);
  const [total, setTotal] = useState<number | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [detail, setDetail] = useState<{
    loading: boolean;
    failure: CoreFailure | null;
    sensor: SensorSummaryRecord | null;
  }>({ loading: false, failure: null, sensor: null });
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
        setFailure(tenant);
        setLoading(false);
        return;
      }
      setTenantId(tenant.tenantId);
      const next = await listSensors(session, tenant.tenantId, { page: 1, limit: 50 }, controller.signal);
      if (controller.signal.aborted) return;
      if (next.kind === 'ok') {
        setItems(next.page.items);
        setTotal(next.page.total);
        setFailure(null);
      } else {
        setItems(null);
        setTotal(null);
        setFailure(next);
      }
      setLoading(false);
    })();
    return () => controller.abort();
  }, [session, activeTab, reloadKey]);

  useEffect(() => {
    if (activeTab !== 'Overview' || !tenantId || !selectedId) {
      setDetail({ loading: false, failure: null, sensor: null });
      return undefined;
    }
    const controller = new AbortController();
    setDetail({ loading: true, failure: null, sensor: null });
    void getSensor(session, tenantId, selectedId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setDetail(next.kind === 'ok'
        ? { loading: false, failure: null, sensor: next.sensor }
        : { loading: false, failure: next, sensor: null });
    });
    return () => controller.abort();
  }, [session, activeTab, tenantId, selectedId, detailKey]);

  if (activeTab !== 'Overview') {
    return (
      <PageState
        kind="source-unavailable"
        title={`${activeTab} is not available yet`}
        message="Sensor pools, capacity and version surfaces need Core contracts beyond the inventory list. Nothing is shown in their place."
      />
    );
  }

  const state = readDataState(
    { loading, failure, itemCount: items ? items.length : null },
    'collection',
  );

  return (
    <section className="provisioning__panel" aria-labelledby="sensor-estate-heading" data-testid="sensor-estate-overview">
      <h2 id="sensor-estate-heading">Authorized Sensors</h2>
      <p className="provisioning__hint">
        Inventory from Core Sensor registration. Role capabilities are enrolled compatibility only;
        capability state is not treated as live execution health, and collection is not claimed from this list.
      </p>
      <div className="provisioning__actions">
        <button type="button" onClick={() => setReloadKey((n) => n + 1)}>Refresh</button>
      </div>
      <ReadStatus
        state={state}
        failure={failure}
        scope="collection"
        loadingTitle="Loading Sensors"
        emptyTitle="No Sensors in this tenant"
        emptyMessage="Core returned an empty Sensor inventory for this tenant."
        onRetry={() => setReloadKey((n) => n + 1)}
      />
      {state === 'normal' && items ? (
        <>
          <div className="provisioning__table-scroll" role="region" aria-label="Sensor inventory table" tabIndex={0}>
            <table className="provisioning__table" data-testid="sensor-estate-table">
              <caption className="sr-only">Sensor inventory</caption>
              <thead>
                <tr>
                  <th scope="col">Sensor</th>
                  <th scope="col">Role</th>
                  <th scope="col">Status</th>
                  <th scope="col">Capability report</th>
                  <th scope="col">Enrolled capabilities</th>
                </tr>
              </thead>
              <tbody>
                {items.map((sensor) => (
                  <tr key={sensor.sensorId} data-sensor-id={sensor.sensorId}>
                    <td>
                      <button
                        type="button"
                        className="provisioning__row-link"
                        aria-current={selectedId === sensor.sensorId ? true : undefined}
                        data-testid={`sensor-estate-pick-${sensor.sensorId}`}
                        onClick={() => {
                          setSelectedId(sensor.sensorId);
                          setDetailKey((n) => n + 1);
                        }}
                      >
                        {sensor.sensorId}
                      </button>
                    </td>
                    <td>{codeLabel(sensor.role)}</td>
                    <td>{codeLabel(sensor.status)}</td>
                    <td>
                      {sensor.capabilityState === 'NOT_REPORTED'
                        ? 'Not reported (inventory only)'
                        : codeLabel(sensor.capabilityState)}
                    </td>
                    <td>
                      {sensor.roleCapabilities.length === 0
                        ? 'Not reported'
                        : sensor.roleCapabilities.join(', ')}
                      {sensor.executionCapabilityVerified ? '' : ' · execution not verified'}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <p className="provisioning__hint" data-testid="sensor-estate-total">
            Showing {items.length}
            {total != null ? ` of ${total}` : ''}
            {tenantId ? ` · tenant ${tenantId}` : ''}
          </p>
          <TechnicalDetails summary={`GET /sensors page 1 · limit 50 · rows ${items.length}`} />
          {selectedId ? (
            <section className="provisioning__panel" aria-labelledby="sensor-estate-detail-heading" data-testid="sensor-estate-detail">
              <h3 id="sensor-estate-detail-heading">Sensor detail</h3>
              <ReadStatus
                state={readDataState({
                  loading: detail.loading,
                  failure: detail.failure,
                  itemCount: detail.sensor ? 1 : null,
                }, 'item')}
                failure={detail.failure}
                scope="item"
                loadingTitle="Loading Sensor"
                emptyTitle="Sensor not available"
                emptyMessage="The Sensor detail could not be shown."
                onRetry={() => setDetailKey((n) => n + 1)}
              />
              {detail.sensor ? (
                <>
                  <dl className="provisioning__facts">
                    <div><dt>Sensor</dt><dd>{detail.sensor.sensorId}</dd></div>
                    <div><dt>Role</dt><dd>{codeLabel(detail.sensor.role)}</dd></div>
                    <div><dt>Status</dt><dd>{codeLabel(detail.sensor.status)}</dd></div>
                    <div><dt>Site</dt><dd>{detail.sensor.siteId ?? 'Not set'}</dd></div>
                    <div>
                      <dt>Capability report</dt>
                      <dd>
                        {detail.sensor.capabilityState === 'NOT_REPORTED'
                          ? 'Not reported (inventory only)'
                          : codeLabel(detail.sensor.capabilityState)}
                      </dd>
                    </div>
                    <div>
                      <dt>Execution proof</dt>
                      <dd>{detail.sensor.executionCapabilityVerified ? 'Verified' : 'Not verified'}</dd>
                    </div>
                    <div>
                      <dt>Enrolled capabilities</dt>
                      <dd>
                        {detail.sensor.roleCapabilities.length === 0
                          ? 'Not reported'
                          : detail.sensor.roleCapabilities.join(', ')}
                      </dd>
                    </div>
                  </dl>
                  <p className="provisioning__hint">
                    {sensorLabel(detail.sensor)}. This inventory view does not claim polls, queues or live health.
                  </p>
                </>
              ) : null}
            </section>
          ) : (
            <p className="provisioning__hint">Choose a Sensor to load its inventory detail.</p>
          )}
        </>
      ) : null}
    </section>
  );
};
