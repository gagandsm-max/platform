import React, { useEffect, useState } from 'react';
import { tenantOptionLabel, type TenantChoice } from '../platform/entity-read';
import {
  NCM_EMPTY_DEVICES,
  NCM_EMPTY_VERSIONS,
  loadNcmDevices,
  loadNcmDiff,
  loadNcmTenants,
  loadNcmVersionContent,
  loadNcmVersions,
  ncmDeviceTabPlan,
  recalledNcmDevice,
  type NcmDeviceRow,
  type NcmFailureKind,
  type NcmVersionRow,
} from '../platform/ncm-read';

type ConfigState =
  | { readonly kind: 'loading' }
  | {
      readonly kind: 'failed';
      readonly failure: NcmFailureKind;
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly devices: readonly NcmDeviceRow[];
    }
  | { readonly kind: 'unavailable-tab'; readonly message: string }
  | {
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly devices: readonly NcmDeviceRow[];
      readonly entityId: string;
      readonly versions: readonly NcmVersionRow[];
      readonly redactedContent: string | null;
      readonly unifiedDiff: string | null;
      readonly tenantReadEmpty: boolean;
      readonly deviceReadEmpty: boolean;
    };

export const DeviceConfiguration: React.FC<{ readonly activeTab?: string }> = ({
  activeTab = 'Current Configuration',
}) => {
  const recalled = recalledNcmDevice();
  const [tenantId, setTenantId] = useState(recalled?.tenantId ?? '');
  const [entityId, setEntityId] = useState(recalled?.entityId ?? '');
  const [viewVersionId, setViewVersionId] = useState('');
  const [fromVersionId, setFromVersionId] = useState('');
  const [toVersionId, setToVersionId] = useState('');
  const [state, setState] = useState<ConfigState>({ kind: 'loading' });
  const tabPlan = ncmDeviceTabPlan(activeTab);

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
          message: tenants.message,
          tenants: [],
          tenantId: '',
          devices: [],
        });
        return;
      }
      const selectedTenant = tenants.value.items.some((tenant) => tenant.tenantId === tenantId)
        ? tenantId
        : tenants.value.items[0]?.tenantId ?? '';
      if (selectedTenant !== tenantId) setTenantId(selectedTenant);
      if (tenants.value.items.length === 0) {
        setState({
          kind: 'ready',
          tenants: [],
          tenantId: '',
          devices: [],
          entityId: '',
          versions: [],
          redactedContent: null,
          unifiedDiff: null,
          tenantReadEmpty: true,
          deviceReadEmpty: false,
        });
        return;
      }
      const devices = await loadNcmDevices(selectedTenant, 1, controller.signal);
      if (controller.signal.aborted) return;
      if (!devices.ok) {
        setState({
          kind: 'failed',
          failure: devices.kind,
          message: devices.message,
          tenants: tenants.value.items,
          tenantId: selectedTenant,
          devices: [],
        });
        return;
      }
      const selectedEntity = devices.value.items.some((device) => device.entityId === entityId)
        ? entityId
        : devices.value.items[0]?.entityId ?? '';
      if (selectedEntity !== entityId) setEntityId(selectedEntity);
      if (devices.value.items.length === 0) {
        setState({
          kind: 'ready',
          tenants: tenants.value.items,
          tenantId: selectedTenant,
          devices: [],
          entityId: '',
          versions: [],
          redactedContent: null,
          unifiedDiff: null,
          tenantReadEmpty: false,
          deviceReadEmpty: true,
        });
        return;
      }
      const versions = await loadNcmVersions(selectedTenant, selectedEntity, controller.signal);
      if (controller.signal.aborted) return;
      if (!versions.ok) {
        setState({
          kind: 'failed',
          failure: versions.kind,
          message: versions.message,
          tenants: tenants.value.items,
          tenantId: selectedTenant,
          devices: devices.value.items,
        });
        return;
      }
      const newest = versions.value[0]?.configVersionId ?? '';
      const previous = versions.value[1]?.configVersionId ?? '';
      const selectedView = versions.value.some((version) => version.configVersionId === viewVersionId)
        ? viewVersionId
        : newest;
      const selectedTo = versions.value.some((version) => version.configVersionId === toVersionId)
        ? toVersionId
        : newest;
      const selectedFrom = versions.value.some((version) => version.configVersionId === fromVersionId)
        ? fromVersionId
        : previous;
      if (selectedView !== viewVersionId) setViewVersionId(selectedView);
      if (selectedTo !== toVersionId) setToVersionId(selectedTo);
      if (selectedFrom !== fromVersionId) setFromVersionId(selectedFrom);

      let redactedContent: string | null = null;
      let unifiedDiff: string | null = null;
      if ((tabPlan.kind === 'current' || tabPlan.kind === 'versions') && selectedView) {
        const content = await loadNcmVersionContent(
          selectedTenant,
          selectedEntity,
          selectedView,
          controller.signal,
        );
        if (controller.signal.aborted) return;
        if (!content.ok) {
          setState({
            kind: 'failed',
            failure: content.kind,
            message: content.message,
            tenants: tenants.value.items,
            tenantId: selectedTenant,
            devices: devices.value.items,
          });
          return;
        }
        redactedContent = content.value.redactedContent;
      }
      if (tabPlan.kind === 'diff' && selectedFrom && selectedTo && selectedFrom !== selectedTo) {
        const diff = await loadNcmDiff(selectedTenant, selectedFrom, selectedTo, controller.signal);
        if (controller.signal.aborted) return;
        if (!diff.ok) {
          setState({
            kind: 'failed',
            failure: diff.kind,
            message: diff.message,
            tenants: tenants.value.items,
            tenantId: selectedTenant,
            devices: devices.value.items,
          });
          return;
        }
        unifiedDiff = diff.value.unifiedDiff;
      }
      setState({
        kind: 'ready',
        tenants: tenants.value.items,
        tenantId: selectedTenant,
        devices: devices.value.items,
        entityId: selectedEntity,
        versions: versions.value,
        redactedContent,
        unifiedDiff,
        tenantReadEmpty: false,
        deviceReadEmpty: false,
      });
    };
    void run().catch(() => {
      if (controller.signal.aborted) return;
      setState({
        kind: 'failed',
        failure: 'unavailable',
        message: 'The configuration read could not be completed. No configuration is shown.',
        tenants: [],
        tenantId: '',
        devices: [],
      });
    });
    return () => controller.abort();
  }, [
    tenantId,
    entityId,
    viewVersionId,
    fromVersionId,
    toVersionId,
    tabPlan.kind,
    tabPlan.kind === 'unavailable' ? tabPlan.message : '',
  ]);

  const tenants = state.kind === 'ready' || state.kind === 'failed' ? state.tenants : [];
  const selectedTenant = state.kind === 'ready' || state.kind === 'failed' ? state.tenantId : tenantId;
  const devices = state.kind === 'ready' || state.kind === 'failed' ? state.devices : [];

  return (
    <div className="device-list" data-ncm-device-state={state.kind === 'failed' ? state.failure : state.kind}>
      <p className="device-list__status" role="status">
        This screen reads redacted configuration versions and diffs only. Secret lines stay as Core returned them.
        It does not start a backup, push, or restore.
      </p>
      {tenants.length > 1 ? (
        <label className="device-list__tenant">
          Tenant
          <select
            value={selectedTenant}
            onChange={(event) => {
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
      {devices.length > 0 ? (
        <label className="device-list__tenant">
          Device
          <select
            value={state.kind === 'ready' ? state.entityId : entityId}
            onChange={(event) => {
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
      {state.kind === 'loading' ? (
        <p className="device-list__status" role="status">Reading redacted configuration from Core.</p>
      ) : null}
      {state.kind === 'failed' ? (
        <div role="alert">
          <p>{state.message}</p>
          <p>No configuration text is shown. This is not an empty version list.</p>
        </div>
      ) : null}
      {state.kind === 'unavailable-tab' ? (
        <p className="device-list__status" role="status">{state.message}</p>
      ) : null}
      {state.kind === 'ready' && state.tenantReadEmpty ? (
        <p className="device-list__status" role="status">Core returned no authorized tenants. No configuration was requested.</p>
      ) : null}
      {state.kind === 'ready' && state.deviceReadEmpty ? (
        <p className="device-list__status" role="status">{NCM_EMPTY_DEVICES}</p>
      ) : null}
      {state.kind === 'ready' && !state.tenantReadEmpty && !state.deviceReadEmpty ? (
        <>
          {state.versions.length === 0 ? (
            <p className="device-list__status" role="status">{NCM_EMPTY_VERSIONS}</p>
          ) : null}
          {tabPlan.kind === 'versions' && state.versions.length > 0 ? (
            <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Configuration versions">
              <table className="health-overview__table">
                <caption>Configuration versions returned by Core, newest first. Content is not included in this list.</caption>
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
              <p>Only the redacted text returned by Core is shown.</p>
              <pre className="ncm-config" tabIndex={0}>{state.redactedContent}</pre>
            </section>
          ) : null}
          {tabPlan.kind === 'diff' && state.versions.length > 0 ? (
            <>
              <label className="device-list__tenant">
                From version
                <select value={fromVersionId} onChange={(event) => setFromVersionId(event.target.value)}>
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
                <select value={toVersionId} onChange={(event) => setToVersionId(event.target.value)}>
                  <option value="">Select a version</option>
                  {state.versions.map((version) => (
                    <option key={version.configVersionId} value={version.configVersionId}>
                      {version.capturedAt}
                    </option>
                  ))}
                </select>
              </label>
              {fromVersionId && toVersionId && fromVersionId === toVersionId ? (
                <p role="status">Choose two different versions to read a diff. No diff was requested.</p>
              ) : null}
              {state.versions.length < 2 ? (
                <p role="status">A diff needs two stored versions. No diff was requested.</p>
              ) : null}
              {state.unifiedDiff !== null ? (
                <section aria-label="Redacted configuration diff">
                  <h2>Redacted diff</h2>
                  <p>The diff is the redacted unified diff returned by Core.</p>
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
