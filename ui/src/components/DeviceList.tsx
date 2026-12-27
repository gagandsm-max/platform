import React, { useEffect, useState } from 'react';
import {
  loadDevices,
  loadTenants,
  type DeviceRow,
  type ReadFailureKind,
  type TenantChoice,
} from '../platform/entity-read';

type ListState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly failure: ReadFailureKind; readonly message: string }
  | {
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly devices: readonly DeviceRow[];
      readonly total: number;
      readonly hasMore: boolean;
      readonly tenantsTruncated: boolean;
    };

export const DeviceList: React.FC = () => {
  const [tenantId, setTenantId] = useState<string>('');
  const [state, setState] = useState<ListState>({ kind: 'loading' });

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });

    const run = async () => {
      const tenants = await loadTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!tenants.ok) {
        setState({ kind: 'failed', failure: tenants.kind, message: tenants.message });
        return;
      }
      if (tenants.value.items.length === 0) {
        setState({
          kind: 'ready',
          tenants: [],
          tenantId: '',
          devices: [],
          total: 0,
          hasMore: false,
          tenantsTruncated: tenants.value.hasMore,
        });
        return;
      }
      const selected = tenants.value.items.some((tenant) => tenant.tenantId === tenantId)
        ? tenantId
        : tenants.value.items[0].tenantId;
      if (selected !== tenantId) {
        setTenantId(selected);
      }
      const devices = await loadDevices(selected, controller.signal);
      if (controller.signal.aborted) return;
      if (!devices.ok) {
        setState({ kind: 'failed', failure: devices.kind, message: devices.message });
        return;
      }
      setState({
        kind: 'ready',
        tenants: tenants.value.items,
        tenantId: selected,
        devices: devices.value.items,
        total: devices.value.total,
        hasMore: devices.value.hasMore,
        tenantsTruncated: tenants.value.hasMore,
      });
    };

    void run();
    return () => controller.abort();
  }, [tenantId]);

  if (state.kind === 'loading') {
    return (
      <p className="device-list__status" role="status">
        Reading the authorized device inventory from Core.
      </p>
    );
  }

  if (state.kind === 'failed') {
    return (
      <div className="device-list__status" role="alert" data-device-list-state={state.failure}>
        <p>{state.message}</p>
        <p>No device rows are shown. This is not a healthy empty estate.</p>
      </div>
    );
  }

  return (
    <div className="device-list" data-device-list-state="ready">
      <p className="device-list__status" role="status">
        Rows below are the authorized Core entity list. Health panels on this page stay unbound.
      </p>
      {state.tenants.length > 1 ? (
        <label className="device-list__tenant">
          Tenant
          <select
            value={state.tenantId}
            onChange={(event) => setTenantId(event.target.value)}
          >
            {state.tenants.map((tenant) => (
              <option key={tenant.tenantId} value={tenant.tenantId}>
                {tenant.name}
              </option>
            ))}
          </select>
        </label>
      ) : null}
      {state.tenantsTruncated ? (
        <p role="status">Only the first page of authorized tenants is listed.</p>
      ) : null}
      <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Device list">
        <table className="health-overview__table">
          <caption>
            Devices returned by Core for the selected tenant. {state.total} total.
            {state.hasMore ? ' More devices exist beyond this page.' : ''}
          </caption>
          <thead>
            <tr>
              <th scope="col">Name</th>
              <th scope="col">Type</th>
              <th scope="col">Lifecycle</th>
              <th scope="col">Criticality</th>
              <th scope="col">Last seen</th>
            </tr>
          </thead>
          <tbody>
            {state.devices.length === 0 ? (
              <tr>
                <td colSpan={5}>
                  <div className="health-overview__empty-rows" role="status">
                    Core returned no devices for this tenant. This is an authorized empty page, not a fabricated inventory.
                  </div>
                </td>
              </tr>
            ) : (
              state.devices.map((device) => (
                <tr key={device.entityId}>
                  <td>{device.displayName}</td>
                  <td>{device.entityType}</td>
                  <td>{device.lifecycleState}</td>
                  <td>{device.criticality ?? 'Not reported'}</td>
                  <td>{device.lastSeenAt ?? 'Not reported'}</td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
    </div>
  );
};
