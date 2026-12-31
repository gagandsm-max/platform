import React, { useEffect, useState } from 'react';
import {
  demoFailureText,
  demoModeEnabled,
  demoNcmOverviewNotice,
  demoTenantTruncationNotice,
} from '../platform/demo-mode';
import { tenantOptionLabel, type TenantChoice } from '../platform/entity-read';
import {
  NCM_EMPTY_DEVICES,
  lastBackupLabel,
  loadNcmDevices,
  loadNcmTenants,
  ncmOverviewTabPlan,
  rememberNcmDevice,
  type NcmDeviceRow,
  type NcmFailureKind,
} from '../platform/ncm-read';

type OverviewState =
  | { readonly kind: 'loading' }
  | {
      readonly kind: 'failed';
      readonly failure: NcmFailureKind;
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly tenantsTruncated: boolean;
    }
  | {
      readonly kind: 'unavailable-tab';
      readonly message: string;
    }
  | {
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly devices: readonly NcmDeviceRow[];
      readonly page: number;
      readonly total: number;
      readonly hasMore: boolean;
      readonly tenantsTruncated: boolean;
      readonly tenantReadEmpty: boolean;
    };

export const NcmOverview: React.FC<{
  readonly activeTab?: string;
  readonly onOpenDevice: (tenantId: string, entityId: string) => void;
}> = ({ activeTab = 'Overview', onOpenDevice }) => {
  const demoMode = demoModeEnabled();
  const [tenantId, setTenantId] = useState('');
  const [page, setPage] = useState(1);
  const [state, setState] = useState<OverviewState>({ kind: 'loading' });
  const tabPlan = ncmOverviewTabPlan(activeTab);

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });
    const run = async () => {
      if (tabPlan.kind === 'unavailable') {
        setState({ kind: 'unavailable-tab', message: tabPlan.message });
        return;
      }
      const tenants = await loadNcmTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!tenants.ok) {
        setState({
          kind: 'failed',
          failure: tenants.kind,
          message: demoFailureText(tenants.message, tenants.kind, 'backup devices', demoMode),
          tenants: [],
          tenantId: '',
          tenantsTruncated: false,
        });
        return;
      }
      const selected = tenants.value.items.some((tenant) => tenant.tenantId === tenantId)
        ? tenantId
        : tenants.value.items[0]?.tenantId ?? '';
      if (selected !== tenantId) setTenantId(selected);
      if (tenants.value.items.length === 0) {
        setState({
          kind: 'ready',
          tenants: [],
          tenantId: '',
          devices: [],
          page: 1,
          total: 0,
          hasMore: false,
          tenantsTruncated: tenants.value.hasMore,
          tenantReadEmpty: true,
        });
        return;
      }
      const devices = await loadNcmDevices(selected, page, controller.signal);
      if (controller.signal.aborted) return;
      if (!devices.ok) {
        setState({
          kind: 'failed',
          failure: devices.kind,
          message: demoFailureText(devices.message, devices.kind, 'backup devices', demoMode),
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
        page: devices.value.page,
        total: devices.value.total,
        hasMore: devices.value.hasMore,
        tenantsTruncated: tenants.value.hasMore,
        tenantReadEmpty: false,
      });
    };
    void run().catch(() => {
      if (controller.signal.aborted) return;
      setState({
        kind: 'failed',
        failure: 'unavailable',
        message: demoMode
          ? 'Unable to load backup devices.'
          : 'The configuration read could not be completed. No configuration is shown.',
        tenants: [],
        tenantId: '',
        tenantsTruncated: false,
      });
    });
    return () => controller.abort();
  }, [tenantId, page, tabPlan.kind, tabPlan.kind === 'unavailable' ? tabPlan.message : '']);

  const tenants = state.kind === 'ready' || state.kind === 'failed' ? state.tenants : [];
  const selectedTenant = state.kind === 'ready' || state.kind === 'failed' ? state.tenantId : tenantId;
  const tenantsTruncated = (state.kind === 'ready' || state.kind === 'failed') && state.tenantsTruncated;

  return (
    <div className="device-list" data-ncm-overview-state={state.kind === 'failed' ? state.failure : state.kind}>
      <p className="device-list__status" role="status">
        {demoNcmOverviewNotice(demoMode)}
      </p>
      {tenants.length > 1 ? (
        <label className="device-list__tenant">
          Tenant
          <select
            value={selectedTenant}
            onChange={(event) => {
              setPage(1);
              setTenantId(event.target.value);
            }}
          >
            {tenants.map((tenant) => (
              <option key={tenant.tenantId} value={tenant.tenantId}>
                {tenantOptionLabel(tenants, tenant)}
              </option>
            ))}
          </select>
        </label>
      ) : null}
      {tenantsTruncated ? <p role="status">{demoTenantTruncationNotice(demoMode)}</p> : null}
      {state.kind === 'loading' ? (
        <p className="device-list__status" role="status">
          {demoMode ? 'Loading backup devices...' : 'Reading configured backup devices from Core.'}
        </p>
      ) : null}
      {state.kind === 'failed' ? (
        <div role="alert">
          <p>{state.message}</p>
          <p>{demoMode ? 'No device rows are shown.' : 'No device rows are shown. This is not an empty backup estate.'}</p>
        </div>
      ) : null}
      {state.kind === 'unavailable-tab' ? (
        <p className="device-list__status" role="status">{state.message}</p>
      ) : null}
      {state.kind === 'ready' && state.tenantReadEmpty ? (
        <p className="device-list__status" role="status">
          {demoMode
            ? 'No tenants available for this account.'
            : 'Core returned no authorized tenants. No device list was requested.'}
        </p>
      ) : null}
      {state.kind === 'ready' && !state.tenantReadEmpty ? (
        <>
          <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Backup device list">
            <table className="health-overview__table">
              <caption>
                {demoMode
                  ? `Backup devices (${state.total} total).${state.hasMore ? ' More devices exist beyond this page.' : ''}`
                  : `Configured devices returned by Core. ${state.total} total.${state.hasMore ? ' More devices exist beyond this page.' : ''}`}
              </caption>
              <thead>
                <tr>
                  <th scope="col">Device</th>
                  <th scope="col">Status</th>
                  <th scope="col">Last successful backup</th>
                  <th scope="col">Versions</th>
                  <th scope="col">Configuration</th>
                </tr>
              </thead>
              <tbody>
                {state.devices.length === 0 ? (
                  <tr>
                    <td colSpan={5}>
                      <div className="health-overview__empty-rows" role="status">
                        {demoMode ? 'No configured backup devices.' : NCM_EMPTY_DEVICES}
                      </div>
                    </td>
                  </tr>
                ) : (
                  state.devices.map((device) => (
                    <tr key={device.entityId}>
                      <td>{device.displayName}</td>
                      <td>{device.status}</td>
                      <td>{lastBackupLabel(device.lastSuccessAt)}</td>
                      <td>{device.versionCount}</td>
                      <td>
                        <button
                          type="button"
                          onClick={() => {
                            rememberNcmDevice(state.tenantId, device.entityId);
                            onOpenDevice(state.tenantId, device.entityId);
                          }}
                        >
                          Open redacted configuration
                        </button>
                      </td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </div>
          <div className="device-list__pager">
            <button type="button" disabled={state.page <= 1} onClick={() => setPage(state.page - 1)}>
              Previous devices
            </button>
            <span>Page {state.page}</span>
            <button type="button" disabled={!state.hasMore} onClick={() => setPage(state.page + 1)}>
              Next devices
            </button>
          </div>
        </>
      ) : null}
    </div>
  );
};
