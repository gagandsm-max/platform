import React, { useEffect, useState } from 'react';
import { UpstreamPicker } from './UpstreamPicker';
import {
  createPollDevice,
  createSnmpCredential,
  defaultPollSensorId,
  deleteSnmpCredential,
  draftFromPollDevice,
  emptyPollDeviceDraft,
  emptySnmpCredentialDraft,
  loadPollDevices,
  loadDeviceDependencies,
  setDeviceUpstreams,
  type DeviceDependency,
  loadSnmpCredentials,
  loadTenantSensors,
  pollDeviceStatus,
  setPollDeviceEnabled,
  updatePollDevice,
  withSnmpProfileType,
  type PollDeviceDraft,
  type PollDeviceRecord,
  type PollProtocol,
  type SnmpAuthKind,
  type SnmpAuthProtocol,
  type SnmpCredentialDraft,
  type SnmpCredentialRecord,
  type SnmpPrivProtocol,
  type SnmpProfileType,
  type TenantSensorRecord,
} from '../platform/device-polling';

type PanelState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly message: string }
  | {
      readonly kind: 'ready';
      readonly credentials: readonly SnmpCredentialRecord[];
      readonly sensors: readonly TenantSensorRecord[];
      readonly devices: readonly PollDeviceRecord[];
      readonly dependencies: readonly DeviceDependency[] | null;
      readonly credentialsError: string | null;
      readonly sensorsError: string | null;
    };

export const DevicePollingPanel: React.FC<{
  readonly tenantId: string;
  readonly onUpdated?: () => void;
}> = ({ tenantId, onUpdated }) => {
  const [state, setState] = useState<PanelState>({ kind: 'loading' });
  const [reloadKey, setReloadKey] = useState(0);
  const [credOpen, setCredOpen] = useState(false);
  const [credDraft, setCredDraft] = useState<SnmpCredentialDraft>(emptySnmpCredentialDraft());
  const [deviceOpen, setDeviceOpen] = useState(false);
  const [editingEntityId, setEditingEntityId] = useState<string | null>(null);
  const [deviceDraft, setDeviceDraft] = useState<PollDeviceDraft>(emptyPollDeviceDraft());
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });
    const run = async () => {
      const [creds, sensors, devices, links] = await Promise.all([
        loadSnmpCredentials(tenantId, controller.signal),
        loadTenantSensors(tenantId, controller.signal),
        loadPollDevices(tenantId, controller.signal),
        loadDeviceDependencies(tenantId, controller.signal),
      ]);
      if (controller.signal.aborted) return;
      if (!devices.ok) {
        setState({ kind: 'failed', message: devices.message });
        return;
      }
      setState({
        kind: 'ready',
        credentials: creds.ok ? creds.value : [],
        sensors: sensors.ok ? sensors.value : [],
        devices: devices.value,
        dependencies: links.ok ? links.value : null,
        credentialsError: creds.ok ? null : creds.message,
        sensorsError: sensors.ok ? null : sensors.message,
      });
    };
    void run().catch(() => {
      if (!controller.signal.aborted) {
        setState({ kind: 'failed', message: 'Unable to load device polling settings.' });
      }
    });
    return () => controller.abort();
  }, [tenantId, reloadKey]);

  const refreshAll = () => {
    setReloadKey((k) => k + 1);
    onUpdated?.();
  };

  const openAddDevice = () => {
    if (state.kind !== 'ready') return;
    setEditingEntityId(null);
    const draft = emptyPollDeviceDraft(defaultPollSensorId(state.sensors));
    setDeviceDraft(state.credentialsError ? { ...draft, protocol: 'ICMP' } : draft);
    setDeviceOpen(true);
    setErrorMsg(null);
    setNotice(null);
  };

  const openEditDevice = (device: PollDeviceRecord) => {
    setEditingEntityId(device.entityId);
    setDeviceDraft(draftFromPollDevice(device));
    setDeviceOpen(true);
    setErrorMsg(null);
    setNotice(null);
  };

  const submitCredential = async (event: React.FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setErrorMsg(null);
    setNotice(null);
    const result = await createSnmpCredential(tenantId, credDraft);
    setBusy(false);
    if (!result.ok) {
      setErrorMsg(result.message);
      return;
    }
    setCredDraft(emptySnmpCredentialDraft());
    setCredOpen(false);
    setNotice(`Saved SNMP credential profile "${result.value.displayName}". Secret is sealed and write-only.`);
    refreshAll();
  };

  const handleDeleteCredential = async (cred: SnmpCredentialRecord) => {
    if (!window.confirm(`Delete SNMP credential profile "${cred.displayName}"? This cannot be undone.`)) return;
    setBusy(true);
    setErrorMsg(null);
    setNotice(null);
    const result = await deleteSnmpCredential(tenantId, cred.profileId);
    setBusy(false);
    if (!result.ok) {
      setErrorMsg(result.message);
      return;
    }
    setNotice(`Deleted SNMP credential profile "${cred.displayName}".`);
    refreshAll();
  };

  const submitDevice = async (event: React.FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setErrorMsg(null);
    setNotice(null);
    const result = editingEntityId
      ? await updatePollDevice(tenantId, editingEntityId, deviceDraft)
      : await createPollDevice(tenantId, deviceDraft);
    setBusy(false);
    if (!result.ok) {
      setErrorMsg(result.message);
      return;
    }
    setDeviceOpen(false);
    setEditingEntityId(null);
    setNotice(
      `Saved "${result.value.displayName}" (${result.value.address}) on Sensor "${result.value.sensorId}" every ${result.value.intervalSeconds}s.`,
    );
    refreshAll();
  };

  const handleUpstreams = async (device: PollDeviceRecord, upstreams: readonly string[]) => {
    setBusy(true);
    setErrorMsg(null);
    setNotice(null);
    const result = await setDeviceUpstreams(tenantId, device.entityId, upstreams);
    setBusy(false);
    if (!result.ok) {
      setErrorMsg(result.message);
      return false;
    }
    setNotice(`Saved what "${device.displayName}" depends on.`);
    // Changed in place: reloading would rebuild the whole table.
    setState((current) =>
      current.kind !== 'ready' || current.dependencies === null
        ? current
        : {
            ...current,
            dependencies: [
              ...current.dependencies.filter((link) => link.entityId !== device.entityId),
              ...upstreams.map((upstreamEntityId) => ({ entityId: device.entityId, upstreamEntityId })),
            ],
          },
    );
    onUpdated?.();
    return true;
  };

  const handleToggleDevice = async (device: PollDeviceRecord) => {
    setBusy(true);
    setErrorMsg(null);
    setNotice(null);
    const result = await setPollDeviceEnabled(tenantId, device.entityId, !device.enabled);
    setBusy(false);
    if (!result.ok) {
      setErrorMsg(result.message);
      return;
    }
    setNotice(
      result.value.enabled
        ? `Enabled polling for "${result.value.displayName}".`
        : `Disabled polling for "${result.value.displayName}".`,
    );
    refreshAll();
  };

  if (state.kind === 'loading') {
    return (
      <section className="threshold-rules" aria-label="Device polling configuration">
        <p role="status">Loading SNMP credentials and polling configuration...</p>
      </section>
    );
  }

  if (state.kind === 'failed') {
    return (
      <section className="threshold-rules" aria-label="Device polling configuration">
        <p role="alert">{state.message}</p>
        <button type="button" onClick={() => setReloadKey((k) => k + 1)}>
          Retry
        </button>
      </section>
    );
  }

  const deviceNames = new Map(state.devices.map((d) => [d.entityId, d.displayName]));
  const upstreamsByDevice = new Map<string, string[]>();
  for (const link of state.dependencies ?? []) {
    upstreamsByDevice.set(link.entityId, [...(upstreamsByDevice.get(link.entityId) ?? []), link.upstreamEntityId]);
  }

  return (
    <section className="threshold-rules" aria-label="Device polling configuration">
      <div className="threshold-rules__header">
        <div>
          <h2>SNMP Credentials &amp; Polled Devices</h2>
          <p>
            Configure write-only SNMP credentials, add or edit polled targets, assign a Sensor,
            and pause polling without exposing stored secrets.
          </p>
        </div>
        <div className="threshold-rules__actions">
          {state.credentialsError ? null : (
            <button
              type="button"
              onClick={() => {
                setCredOpen((prev) => !prev);
                setCredDraft(emptySnmpCredentialDraft());
                setErrorMsg(null);
              }}
            >
              {credOpen ? 'Close credential form' : 'Add SNMP credential'}
            </button>
          )}
          {state.sensorsError ? null : (
            <button type="button" onClick={openAddDevice}>
              Add device
            </button>
          )}
        </div>
      </div>

      {notice ? <p role="status">{notice}</p> : null}
      {errorMsg ? <p role="alert">{errorMsg}</p> : null}
      {state.credentialsError || state.sensorsError ? (
        <div>
          <p role="alert">
            {[state.credentialsError, state.sensorsError].filter(Boolean).join(' ')} Some actions are unavailable.
          </p>
          <button type="button" onClick={() => setReloadKey((k) => k + 1)}>
            Retry
          </button>
        </div>
      ) : null}

      {credOpen ? (
        <form className="threshold-rules__form" onSubmit={submitCredential}>
          <h3>New SNMP credential profile</h3>
          <div className="threshold-rules__row">
            <label>
              Profile name
              <input
                type="text"
                value={credDraft.displayName}
                onChange={(e) => setCredDraft({ ...credDraft, displayName: e.target.value })}
                placeholder="e.g. lab-snmp-v2c"
                required
              />
            </label>
            <label>
              SNMP version
              <select
                value={credDraft.profileType}
                onChange={(e) => setCredDraft(withSnmpProfileType(credDraft, e.target.value as SnmpProfileType))}
              >
                <option value="SNMP_V2C">SNMPv2c (Community)</option>
                <option value="SNMP_V1">SNMPv1 (Community)</option>
                <option value="SNMP_V3">SNMPv3 (USM)</option>
              </select>
            </label>
          </div>

          {credDraft.profileType === 'SNMP_V1' || credDraft.profileType === 'SNMP_V2C' ? (
            <label>
              Community string (write-only)
              <input
                type="password"
                autoComplete="new-password"
                value={credDraft.secret}
                onChange={(e) => setCredDraft({ ...credDraft, secret: e.target.value })}
                required
              />
            </label>
          ) : (
            <>
              <div className="threshold-rules__row">
                <label>
                  USM username
                  <input
                    type="text"
                    value={credDraft.username}
                    onChange={(e) => setCredDraft({ ...credDraft, username: e.target.value })}
                    required
                  />
                </label>
                <label>
                  Security level
                  <select
                    value={credDraft.authKind === 'COMMUNITY' ? 'V3_AUTH_PRIV' : credDraft.authKind}
                    onChange={(e) =>
                      setCredDraft({ ...credDraft, authKind: e.target.value as SnmpAuthKind })
                    }
                  >
                    <option value="V3_AUTH_PRIV">authPriv</option>
                    <option value="V3_AUTH_NO_PRIV">authNoPriv</option>
                    <option value="V3_NO_AUTH_NO_PRIV">noAuthNoPriv</option>
                  </select>
                </label>
              </div>
              {credDraft.authKind !== 'V3_NO_AUTH_NO_PRIV' ? (
                <div className="threshold-rules__row">
                  <label>
                    Auth protocol
                    <select
                      value={credDraft.authProtocol}
                      onChange={(e) =>
                        setCredDraft({ ...credDraft, authProtocol: e.target.value as SnmpAuthProtocol })
                      }
                    >
                      <option value="SHA256">SHA256</option>
                      <option value="SHA512">SHA512</option>
                      <option value="SHA1">SHA1</option>
                      <option value="MD5">MD5</option>
                    </select>
                  </label>
                  <label>
                    Auth passphrase (write-only)
                    <input
                      type="password"
                      autoComplete="new-password"
                      value={credDraft.secret}
                      onChange={(e) => setCredDraft({ ...credDraft, secret: e.target.value })}
                      required
                    />
                  </label>
                </div>
              ) : null}
              {credDraft.authKind === 'V3_AUTH_PRIV' ? (
                <div className="threshold-rules__row">
                  <label>
                    Privacy protocol
                    <select
                      value={credDraft.privProtocol}
                      onChange={(e) =>
                        setCredDraft({ ...credDraft, privProtocol: e.target.value as SnmpPrivProtocol })
                      }
                    >
                      <option value="AES128">AES128</option>
                      <option value="AES256">AES256</option>
                      <option value="DES">DES</option>
                    </select>
                  </label>
                  <label>
                    Privacy passphrase (write-only)
                    <input
                      type="password"
                      autoComplete="new-password"
                      value={credDraft.privSecret}
                      onChange={(e) => setCredDraft({ ...credDraft, privSecret: e.target.value })}
                      required
                    />
                  </label>
                </div>
              ) : null}
            </>
          )}

          <div className="threshold-rules__actions">
            <button type="submit" disabled={busy}>
              Save credential
            </button>
            <button type="button" onClick={() => {
                setCredDraft(emptySnmpCredentialDraft());
                setCredOpen(false);
              }} disabled={busy}>
              Cancel
            </button>
          </div>
        </form>
      ) : null}

      {deviceOpen ? (
        <form className="threshold-rules__form" onSubmit={submitDevice}>
          <h3>{editingEntityId ? 'Edit device polling' : 'Add device to poll'}</h3>
          <div className="threshold-rules__row">
            <label>
              Device name
              <input
                type="text"
                value={deviceDraft.displayName}
                onChange={(e) => setDeviceDraft({ ...deviceDraft, displayName: e.target.value })}
                placeholder="e.g. sim-core-router"
                required
              />
            </label>
            <label>
              Target IP or FQDN
              <input
                type="text"
                value={deviceDraft.address}
                onChange={(e) => setDeviceDraft({ ...deviceDraft, address: e.target.value })}
                placeholder="e.g. 172.20.0.50"
                required
              />
            </label>
            <label>
              Device type
              <select
                value={deviceDraft.entityType}
                onChange={(e) => setDeviceDraft({ ...deviceDraft, entityType: e.target.value })}
              >
                <option value="NETWORK_DEVICE">NETWORK_DEVICE</option>
                <option value="ROUTER">ROUTER</option>
                <option value="SWITCH">SWITCH</option>
                <option value="SERVER">SERVER</option>
              </select>
            </label>
          </div>

          <div className="threshold-rules__row">
            <label>
              Protocol
              <select
                value={deviceDraft.protocol}
                onChange={(e) =>
                  setDeviceDraft({ ...deviceDraft, protocol: e.target.value as PollProtocol })
                }
              >
                <option value="SNMP">SNMP</option>
                <option value="ICMP">ICMP</option>
              </select>
            </label>
            {deviceDraft.protocol === 'SNMP' ? (
              <label>
                SNMP port
                <input
                  type="number"
                  min={1}
                  max={65535}
                  value={deviceDraft.snmpPort}
                  onChange={(e) => setDeviceDraft({ ...deviceDraft, snmpPort: e.target.value })}
                  required
                />
              </label>
            ) : null}
            <label>
              Interval (seconds)
              <input
                type="number"
                min={10}
                max={86400}
                value={deviceDraft.intervalSeconds}
                onChange={(e) => setDeviceDraft({ ...deviceDraft, intervalSeconds: e.target.value })}
                required
              />
            </label>
          </div>

          <div className="threshold-rules__row">
            <label>
              Assigned Sensor
              <select
                value={deviceDraft.sensorId}
                onChange={(e) => setDeviceDraft({ ...deviceDraft, sensorId: e.target.value })}
                required
              >
                <option value="">Select Sensor...</option>
                {state.sensors.map((sensor) => (
                  <option key={sensor.sensorId} value={sensor.sensorId}>
                    {sensor.sensorId} ({sensor.role} - {sensor.status})
                  </option>
                ))}
              </select>
            </label>
            {deviceDraft.protocol === 'SNMP' ? (
              <label>
                SNMP credential profile
                <select
                  value={deviceDraft.credentialProfileId}
                  onChange={(e) =>
                    setDeviceDraft({ ...deviceDraft, credentialProfileId: e.target.value })
                  }
                  required
                >
                  <option value="">Select SNMP credential...</option>
                  {state.credentials.map((cred) => (
                    <option key={cred.profileId} value={cred.profileId}>
                      {cred.displayName} ({cred.profileType})
                    </option>
                  ))}
                </select>
              </label>
            ) : null}
          </div>

          {deviceDraft.protocol === 'SNMP' ? (
            <div className="threshold-rules__row">
              <label className="threshold-rules__checkbox">
                <input
                  type="checkbox"
                  checked={deviceDraft.icmpEnabled}
                  onChange={(e) =>
                    setDeviceDraft({ ...deviceDraft, icmpEnabled: e.target.checked })
                  }
                />
                Include ICMP ping reachability check (on by default)
              </label>
            </div>
          ) : null}

          <div className="threshold-rules__actions">
            <button type="submit" disabled={busy}>
              {editingEntityId ? 'Save changes' : 'Add & start polling'}
            </button>
            <button
              type="button"
              onClick={() => {
                setDeviceOpen(false);
                setEditingEntityId(null);
              }}
              disabled={busy}
            >
              Cancel
            </button>
          </div>
        </form>
      ) : null}

      {state.credentialsError ? null : (
      <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="SNMP credentials">
        <table className="health-overview__table">
          <caption>Configured SNMP credentials ({state.credentials.length})</caption>
          <thead>
            <tr>
              <th scope="col">Profile</th>
              <th scope="col">Version</th>
              <th scope="col">Auth / Security</th>
              <th scope="col">Secret</th>
              <th scope="col">Action</th>
            </tr>
          </thead>
          <tbody>
            {state.credentials.length === 0 ? (
              <tr>
                <td colSpan={5}>No SNMP credentials configured yet. Add one before adding an SNMP device.</td>
              </tr>
            ) : (
              state.credentials.map((cred) => (
                <tr key={cred.profileId}>
                  <td>{cred.displayName}</td>
                  <td>{cred.profileType}</td>
                  <td>
                    {cred.authKind}
                    {cred.username ? ` (${cred.username})` : ''}
                  </td>
                  <td>{cred.secretConfigured ? 'Sealed (write-only)' : 'Missing'}</td>
                  <td>
                    <button
                      type="button"
                      disabled={busy}
                      aria-label={`Delete credential ${cred.displayName}`}
                      onClick={() => void handleDeleteCredential(cred)}
                    >
                      Delete
                    </button>
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
      )}

      <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Polled devices">
        <table className="health-overview__table">
          <caption>Polling assignments ({state.devices.length})</caption>
          <thead>
            <tr>
              <th scope="col">Device</th>
              <th scope="col">Address</th>
              <th scope="col">Protocol</th>
              <th scope="col">Interval</th>
              <th scope="col">Sensor</th>
              <th scope="col">Credential</th>
              <th scope="col">Upstream</th>
              <th scope="col">Status</th>
              <th scope="col">Actions</th>
            </tr>
          </thead>
          <tbody>
            {state.devices.length === 0 ? (
              <tr>
                <td colSpan={9}>No devices configured for polling yet.</td>
              </tr>
            ) : (
              state.devices.map((device) => (
                <tr key={device.entityId}>
                  <td>{device.displayName}</td>
                  <td>
                    {device.address}
                    {device.protocol === 'SNMP' ? `:${device.snmpPort}` : ''}
                  </td>
                  <td>{device.protocol === 'SNMP' && device.icmpEnabled ? 'SNMP + ICMP' : device.protocol}</td>
                  <td>{device.intervalSeconds}s</td>
                  <td>{device.sensorId}</td>
                  <td>{device.credentialDisplayName ?? 'None'}</td>
                  <td>
                    {state.dependencies === null ? (
                      'Unavailable'
                    ) : (
                      <UpstreamPicker
                        device={device}
                        devices={state.devices}
                        names={deviceNames}
                        upstreams={upstreamsByDevice.get(device.entityId) ?? []}
                        disabled={busy}
                        onSave={(next) => handleUpstreams(device, next)}
                      />
                    )}
                  </td>
                  <td>{pollDeviceStatus(device)}</td>
                  <td>
                    <div className="threshold-rules__actions">
                      {state.sensorsError || (state.credentialsError && device.protocol === 'SNMP') ? null : (
                        <button
                          type="button"
                          disabled={busy}
                          aria-label={`Edit ${device.displayName}`}
                          onClick={() => openEditDevice(device)}
                        >
                          Edit
                        </button>
                      )}
                      <button
                        type="button"
                        disabled={busy}
                        aria-label={`${device.enabled ? 'Disable' : 'Enable'} ${device.displayName}`}
                        onClick={() => void handleToggleDevice(device)}
                      >
                        {device.enabled ? 'Disable' : 'Enable'}
                      </button>
                    </div>
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
    </section>
  );
};
