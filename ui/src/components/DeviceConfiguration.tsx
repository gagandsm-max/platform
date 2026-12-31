import React, { useEffect, useState } from 'react';
import {
  demoFailureText,
  demoModeEnabled,
  demoNcmDeviceNotice,
} from '../platform/demo-mode';
import { tenantOptionLabel } from '../platform/entity-read';
import {
  NCM_EMPTY_DEVICES,
  NCM_EMPTY_VERSIONS,
  clearRememberedNcmDevice,
  ncmDeviceTabPlan,
  ncmFailureMessage,
  recalledNcmDevice,
  resolveNcmDeviceConfiguration,
  type NcmDeviceScreenState,
} from '../platform/ncm-read';

type ConfigState = { readonly kind: 'loading' } | NcmDeviceScreenState;

export const DeviceConfiguration: React.FC<{ readonly activeTab?: string }> = ({
  activeTab = 'Current Configuration',
}) => {
  const demoMode = demoModeEnabled();
  const recalled = recalledNcmDevice();
  const [tenantId, setTenantId] = useState(recalled?.tenantId ?? '');
  const [entityId, setEntityId] = useState(recalled?.entityId ?? '');
  const [devicePage, setDevicePage] = useState(1);
  const [viewVersionId, setViewVersionId] = useState('');
  const [fromVersionId, setFromVersionId] = useState('');
  const [toVersionId, setToVersionId] = useState('');
  const [state, setState] = useState<ConfigState>({ kind: 'loading' });
  const tabPlan = ncmDeviceTabPlan(activeTab);

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });
    const run = async () => {
      const nextState = await resolveNcmDeviceConfiguration(
        {
          tenantId,
          entityId,
          devicePage,
          viewVersionId,
          fromVersionId,
          toVersionId,
          tabPlan,
        },
        controller.signal,
      );
      if (controller.signal.aborted) return;
      setState(nextState);
    };
    void run().catch(() => {
      if (controller.signal.aborted) return;
      setState({
        kind: 'failed',
        failure: 'unavailable',
        message: demoMode ? 'Unable to load configuration.' : ncmFailureMessage('unavailable'),
        tenants: [],
        tenantId: '',
        devices: [],
        devicePage: 1,
        devicesHasMore: false,
        entityId: '',
      });
    });
    return () => controller.abort();
  }, [
    tenantId,
    entityId,
    devicePage,
    viewVersionId,
    fromVersionId,
    toVersionId,
    tabPlan.kind,
    tabPlan.kind === 'unavailable' ? tabPlan.message : '',
  ]);

  const tenants = state.kind === 'ready' || state.kind === 'failed' ? state.tenants : [];
  const selectedTenant = state.kind === 'ready' || state.kind === 'failed' ? state.tenantId : tenantId;
  const devices = state.kind === 'ready' || state.kind === 'failed' ? state.devices : [];
  const activeDevicePage = state.kind === 'ready' || state.kind === 'failed' ? state.devicePage : devicePage;
  const devicesHasMore = (state.kind === 'ready' || state.kind === 'failed') && state.devicesHasMore;
  const selectedEntity = state.kind === 'ready' || state.kind === 'failed' ? state.entityId : entityId;
  const activeFrom = fromVersionId || (state.kind === 'ready' ? state.fromVersionId : '');
  const activeTo = toVersionId || (state.kind === 'ready' ? state.toVersionId : '');

  return (
    <div className="device-list" data-ncm-device-state={state.kind === 'failed' ? state.failure : state.kind}>
      <p className="device-list__status" role="status">
        {demoNcmDeviceNotice(demoMode)}
      </p>
      {tenants.length > 1 ? (
        <label className="device-list__tenant">
          Tenant
          <select
            value={selectedTenant}
            onChange={(event) => {
              clearRememberedNcmDevice();
              setDevicePage(1);
              setEntityId('');
              setViewVersionId('');
              setFromVersionId('');
              setToVersionId('');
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
      {devices.length > 0 || activeDevicePage > 1 ? (
        <>
          {devices.length > 0 ? (
            <label className="device-list__tenant">
              Device
              <select
                value={selectedEntity}
                onChange={(event) => {
                  clearRememberedNcmDevice();
                  setViewVersionId('');
                  setFromVersionId('');
                  setToVersionId('');
                  setEntityId(event.target.value);
                }}
              >
                {devices.map((device) => (
                  <option key={device.entityId} value={device.entityId}>
                    {device.displayName}
                  </option>
                ))}
              </select>
            </label>
          ) : null}
          {activeDevicePage > 1 || devicesHasMore ? (
            <div className="device-list__pager">
              <button
                type="button"
                disabled={activeDevicePage <= 1}
                onClick={() => {
                  clearRememberedNcmDevice();
                  setEntityId('');
                  setViewVersionId('');
                  setFromVersionId('');
                  setToVersionId('');
                  setDevicePage(activeDevicePage - 1);
                }}
              >
                Previous devices
              </button>
              <span>Page {activeDevicePage}</span>
              <button
                type="button"
                disabled={!devicesHasMore}
                onClick={() => {
                  clearRememberedNcmDevice();
                  setEntityId('');
                  setViewVersionId('');
                  setFromVersionId('');
                  setToVersionId('');
                  setDevicePage(activeDevicePage + 1);
                }}
              >
                Next devices
              </button>
            </div>
          ) : null}
        </>
      ) : null}
      {state.kind === 'loading' ? (
        <p className="device-list__status" role="status">
          {demoMode ? 'Loading configuration...' : 'Reading redacted configuration from Core.'}
        </p>
      ) : null}
      {state.kind === 'failed' ? (
        <div role="alert">
          <p>{demoFailureText(state.message, state.failure, 'configuration', demoMode)}</p>
          <p>{demoMode ? 'No configuration text is shown.' : 'No configuration text is shown. This is not an empty version list.'}</p>
        </div>
      ) : null}
      {state.kind === 'unavailable-tab' ? (
        <p className="device-list__status" role="status">{state.message}</p>
      ) : null}
      {state.kind === 'ready' && state.tenantReadEmpty ? (
        <p className="device-list__status" role="status">
          {demoMode
            ? 'No tenants available for this account.'
            : 'Core returned no authorized tenants. No configuration was requested.'}
        </p>
      ) : null}
      {state.kind === 'ready' && state.deviceReadEmpty ? (
        <p className="device-list__status" role="status">
          {demoMode ? 'No configured backup devices.' : NCM_EMPTY_DEVICES}
        </p>
      ) : null}
      {state.kind === 'ready' && !state.tenantReadEmpty && !state.deviceReadEmpty ? (
        <>
          {state.versions.length === 0 ? (
            <p className="device-list__status" role="status">
              {demoMode ? 'No configuration versions found for this device.' : NCM_EMPTY_VERSIONS}
            </p>
          ) : null}
          {tabPlan.kind === 'versions' && state.versions.length > 0 ? (
            <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Configuration versions">
              <table className="health-overview__table">
                <caption>
                  {demoMode
                    ? 'Configuration versions, newest first.'
                    : 'Configuration versions returned by Core, newest first. Content is not included in this list.'}
                </caption>
                <thead>
                  <tr>
                    <th scope="col">Captured</th>
                    <th scope="col">Scope</th>
                    <th scope="col">Size</th>
                    <th scope="col">Version</th>
                  </tr>
                </thead>
                <tbody>
                  {state.versions.map((version) => (
                    <tr key={version.configVersionId}>
                      <td>{version.capturedAt}</td>
                      <td>{version.scope}</td>
                      <td>{version.sizeBytes}</td>
                      <td>
                        <button type="button" onClick={() => setViewVersionId(version.configVersionId)}>
                          View redacted version
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : null}
          {(tabPlan.kind === 'current' || tabPlan.kind === 'versions') && state.redactedContent !== null ? (
            <section aria-label="Redacted configuration">
              <h2>Redacted configuration</h2>
              {state.displayedVersion ? (
                <p className="device-list__status">
                  Captured at {state.displayedVersion.capturedAt} · Scope {state.displayedVersion.scope} · Version{' '}
                  {state.displayedVersion.configVersionId}
                </p>
              ) : null}
              <p>{demoMode ? 'Redacted configuration text.' : 'Only the redacted text returned by Core is shown.'}</p>
              <pre className="ncm-config" tabIndex={0}>{state.redactedContent}</pre>
            </section>
          ) : null}
          {tabPlan.kind === 'diff' && state.versions.length > 0 ? (
            <>
              <label className="device-list__tenant">
                From version
                <select value={activeFrom} onChange={(event) => setFromVersionId(event.target.value)}>
                  <option value="">Select a version</option>
                  {state.versions.map((version) => (
                    <option key={version.configVersionId} value={version.configVersionId}>
                      {version.capturedAt}
                    </option>
                  ))}
                </select>
              </label>
              <label className="device-list__tenant">
                To version
                <select value={activeTo} onChange={(event) => setToVersionId(event.target.value)}>
                  <option value="">Select a version</option>
                  {state.versions.map((version) => (
                    <option key={version.configVersionId} value={version.configVersionId}>
                      {version.capturedAt}
                    </option>
                  ))}
                </select>
              </label>
              {activeFrom && activeTo && activeFrom === activeTo ? (
                <p role="status">Choose two different versions to read a diff. No diff was requested.</p>
              ) : null}
              {state.versions.length < 2 ? (
                <p role="status">A diff needs two stored versions. No diff was requested.</p>
              ) : null}
              {state.unifiedDiff !== null ? (
                <section aria-label="Redacted configuration diff">
                  <h2>Redacted diff</h2>
                  <p>{demoMode ? 'Redacted unified diff.' : 'The diff is the redacted unified diff returned by Core.'}</p>
                  <pre className="ncm-config" tabIndex={0}>{state.unifiedDiff}</pre>
                </section>
              ) : null}
            </>
          ) : null}
        </>
      ) : null}
    </div>
  );
};
