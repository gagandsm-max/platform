import React, { useEffect, useState } from 'react';
import {
  demoFailureText,
  demoModeEnabled,
  demoTenantTruncationNotice,
} from '../platform/demo-mode';
import {
  failureMessage,
  loadDevices,
  loadTenants,
  tenantOptionLabel,
  type DeviceRow,
  type ReadFailureKind,
  type TenantChoice,
} from '../platform/entity-read';
import { SshMonitorPanel } from './SshMonitorPanel';

type ListState =
  | { readonly kind: 'loading' }
  | {
      readonly kind: 'failed';
      readonly failure: ReadFailureKind;
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly tenantsTruncated: boolean;
    }
  | {
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly devices: readonly DeviceRow[];
      readonly total: number;
      readonly hasMore: boolean;
      readonly page: number;
      readonly tenantsTruncated: boolean;
    };

const TenantSelector: React.FC<{
  readonly tenants: readonly TenantChoice[];
  readonly tenantId: string;
  readonly onTenant: (tenantId: string) => void;
}> = ({ tenants, tenantId, onTenant }) => {
  if (tenants.length <= 1) return null;
  return (
    <label className="device-list__tenant">
      Tenant
      <select value={tenantId} onChange={(event) => onTenant(event.target.value)}>
        {tenants.map((tenant) => (
          <option key={tenant.tenantId} value={tenant.tenantId}>
            {tenantOptionLabel(tenants, tenant)}
          </option>
        ))}
      </select>
    </label>
  );
};

export const DeviceList: React.FC<{
  readonly onSelectDevice?: (device: DeviceRow, tenantId: string, page: number) => void;
}> = ({ onSelectDevice }) => {
  const demoMode = demoModeEnabled();
  const [tenantId, setTenantId] = useState<string>('');
  const [page, setPage] = useState(1);
  const [revision, setRevision] = useState(0);
  const [state, setState] = useState<ListState>({ kind: 'loading' });

  const chooseTenant = (nextTenantId: string) => {
    setTenantId(nextTenantId);
    setPage(1);
  };

  useEffect(() => {
    const controller = new AbortController();
    setState((current) => (
      current.kind === 'ready' && current.tenantId === tenantId ? current : { kind: 'loading' }
    ));

    const run = async () => {
      const tenants = await loadTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!tenants.ok) {
        setState({
          kind: 'failed',
          failure: tenants.kind,
          message: demoFailureText(tenants.message, tenants.kind, 'devices', demoMode),
          tenants: [],
          tenantId: '',
          tenantsTruncated: false,
        });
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
          page: 1,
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
      const devices = await loadDevices(selected, controller.signal, fetch, page);
      if (controller.signal.aborted) return;
      if (!devices.ok) {
        setState({
          kind: 'failed',
          failure: devices.kind,
          message: demoFailureText(devices.message, devices.kind, 'devices', demoMode),
          tenants: tenants.value.items,
          tenantId: selected,
          tenantsTruncated: tenants.value.hasMore,
        });
        return;
      }
      setState({
        kind: 'ready',
        tenants: tenants.value.items,
        tenantId: selected,
        devices: devices.value.items,
        total: devices.value.total,
        hasMore: devices.value.hasMore,
        page: devices.value.page,
        tenantsTruncated: tenants.value.hasMore,
      });
    };

    void run().catch(() => {
      if (controller.signal.aborted) return;
      setState({
        kind: 'failed',
        failure: 'unavailable',
        message: demoMode ? 'Unable to load devices.' : failureMessage('unavailable'),
        tenants: [],
        tenantId: '',
        tenantsTruncated: false,
      });
    });
    return () => controller.abort();
  }, [tenantId, page, revision]);

  if (state.kind === 'loading') {
    return (
      <p className="device-list__status" role="status">
        {demoMode ? 'Loading devices...' : 'Reading the authorized device inventory from Core.'}
      </p>
    );
  }

  if (state.kind === 'failed') {
    return (
      <div className="device-list__status" role="alert" data-device-list-state={state.failure}>
        <TenantSelector tenants={state.tenants} tenantId={state.tenantId} onTenant={chooseTenant} />
        {state.tenantsTruncated ? (
          <p role="status">{demoTenantTruncationNotice(demoMode)}</p>
        ) : null}
        <p>{state.message}</p>
        <p>{demoMode ? 'No device rows are shown.' : 'No device rows are shown. This is not a healthy empty estate.'}</p>
      </div>
    );
  }

  return (
    <div className="device-list" data-device-list-state="ready">
      {demoMode ? null : (
        <p className="device-list__status" role="status">
          Rows below are the authorized Core entity list. Health panels on this page stay unbound.
        </p>
      )}
      <TenantSelector tenants={state.tenants} tenantId={state.tenantId} onTenant={chooseTenant} />
      {state.tenantsTruncated ? (
        <p role="status">{demoTenantTruncationNotice(demoMode)}</p>
      ) : null}
      {demoMode ? null : (
        <p className="device-list__status" role="status">
          Device page {state.page}. Core orders this list by creation time and entity id.
        </p>
      )}
      <div className="device-list__pages">
        <button type="button" disabled={state.page <= 1} onClick={() => setPage(state.page - 1)}>
          Previous page
        </button>
        <button type="button" disabled={!state.hasMore} onClick={() => setPage(state.page + 1)}>
          Next page
        </button>
      </div>
      <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Device list">
        <table className="health-overview__table">
          <caption>
            {demoMode
              ? `Devices (${state.total} total).${onSelectDevice ? ' Select a device to inspect.' : ''}`
              : `Devices returned by Core for the selected tenant. ${state.total} total.`}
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
                    {demoMode
                      ? 'No devices found.'
                      : 'Core returned no devices for this tenant. This is an authorized empty page, not a fabricated inventory.'}
                  </div>
                </td>
              </tr>
            ) : (
              state.devices.map((device) => (
                <tr
                  key={device.entityId}
                  className={onSelectDevice ? 'device-list__row--clickable' : undefined}
                  onClick={onSelectDevice ? () => onSelectDevice(device, state.tenantId, state.page) : undefined}
                >
                  <td>
                    {onSelectDevice ? (
                      <button
                        type="button"
                        className="device-list__link"
                        onClick={(event) => {
                          event.stopPropagation();
                          onSelectDevice(device, state.tenantId, state.page);
                        }}
                      >
                        {device.displayName}
                      </button>
                    ) : (
                      device.displayName
                    )}
                  </td>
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
      {state.tenantId ? (
        <SshMonitorPanel
          key={state.tenantId}
          tenantId={state.tenantId}
          onInventoryChanged={() => setRevision((value) => value + 1)}
        />
      ) : null}
    </div>
  );
};
