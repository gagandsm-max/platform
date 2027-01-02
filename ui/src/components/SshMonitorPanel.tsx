import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  ADDRESS_MOVED,
  MAX_SERVICES,
  createCredential,
  credentialProblem,
  disabledSettings,
  draftFrom,
  emptyDraft,
  endpointLabel,
  hostKeyState,
  loadCredentials,
  loadInventory,
  loadMonitors,
  loadPrimaryAddress,
  loadSshSensors,
  monitorStatus,
  parseAddress,
  saveMonitor,
  saveTarget,
  settingsFrom,
  type SshAuthKind,
  type SshCredential,
  type SshDraft,
  type SshInventory,
  type SshMonitor,
  type SshSensor,
  type SshSettings,
  type SshTarget,
} from '../platform/ssh-monitor';

interface Data {
  readonly monitors: readonly SshMonitor[];
  readonly credentials: readonly SshCredential[];
  readonly sensors: readonly SshSensor[];
  readonly inventory: SshInventory;
}

type PanelState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'hidden' }
  | { readonly kind: 'failed'; readonly message: string }
  | { readonly kind: 'ready'; readonly data: Data };

type AddressLookup =
  | { readonly kind: 'none' }
  | { readonly kind: 'loading' }
  | { readonly kind: 'known'; readonly address: string | null }
  | { readonly kind: 'failed'; readonly message: string };

interface Editor {
  readonly mode: 'new' | 'existing' | 'edit';
  readonly original: SshMonitor | null;
  readonly entityId: string;
  readonly name: string;
  readonly address: string;
  readonly lookup: AddressLookup;
  readonly draft: SshDraft;
  readonly enabled: boolean;
}

interface Review {
  readonly target: SshTarget;
  readonly settings: SshSettings;
}

const credentialLabel = (c: SshCredential) => `${c.displayName} (${c.username})`;

const CredentialForm: React.FC<{
  readonly tenantId: string;
  readonly onCreated: (credential: SshCredential) => void;
  readonly onCancel: () => void;
}> = ({ tenantId, onCreated, onCancel }) => {
  const [displayName, setDisplayName] = useState('');
  const [username, setUsername] = useState('');
  const [authKind, setAuthKind] = useState<SshAuthKind>('PASSWORD');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  // The secret stays in the input element only and is cleared as soon as it is sent.
  const secretRef = useRef<HTMLInputElement & HTMLTextAreaElement>(null);

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    const field = secretRef.current;
    const input = { displayName, username, authKind, secret: field?.value ?? '' };
    const problem = credentialProblem(input);
    if (problem) { setError(problem); return; }
    if (field) field.value = '';
    setBusy(true);
    setError('');
    const result = await createCredential(tenantId, input);
    setBusy(false);
    if (result.ok) onCreated(result.value);
    else setError(`${result.message} Enter the secret again to retry.`);
  };

  return (
    <form className="threshold-rules__form" onSubmit={(e) => void submit(e)} autoComplete="off" aria-label="New SSH credential">
      <h3>New SSH credential</h3>
      <div className="threshold-rules__row">
        <label className="notify-settings__field">
          Credential name
          <input value={displayName} maxLength={128} onChange={(e) => setDisplayName(e.target.value)} autoFocus />
        </label>
        <label className="notify-settings__field">
          Username
          <input value={username} maxLength={128} onChange={(e) => setUsername(e.target.value)} autoComplete="off" spellCheck={false} />
        </label>
        <label className="notify-settings__field">
          Login method
          <select value={authKind} onChange={(e) => setAuthKind(e.target.value as SshAuthKind)}>
            <option value="PASSWORD">Password</option>
            <option value="PRIVATE_KEY">Private key</option>
          </select>
        </label>
      </div>
      {authKind === 'PASSWORD' ? (
        <label className="notify-settings__field">
          Password
          <input key="password" ref={secretRef} type="password" autoComplete="new-password" />
        </label>
      ) : (
        <label className="notify-settings__field">
          Private key (without a passphrase)
          <textarea key="key" ref={secretRef} className="ssh-monitor__secret" rows={6} autoComplete="off" spellCheck={false} />
        </label>
      )}
      <p className="notify-settings__hint">The secret is stored encrypted and is never shown again. Use an account with read-only access.</p>
      {error ? <p role="alert">{error}</p> : null}
      <div className="notify-settings__actions">
        <button type="submit" disabled={busy}>Save credential</button>
        <button type="button" disabled={busy} onClick={onCancel}>Cancel</button>
      </div>
    </form>
  );
};

export const SshMonitorPanel: React.FC<{
  readonly tenantId: string;
  readonly onInventoryChanged?: () => void;
}> = ({ tenantId, onInventoryChanged }) => {
  const [state, setState] = useState<PanelState>({ kind: 'loading' });
  const [editor, setEditor] = useState<Editor | null>(null);
  const [review, setReview] = useState<Review | null>(null);
  const [confirmed, setConfirmed] = useState(false);
  const [addingCredential, setAddingCredential] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [round, setRound] = useState(0);
  const lookupRef = useRef<AbortController | null>(null);
  const reviewHeading = useRef<HTMLHeadingElement>(null);

  const reload = useCallback(() => setRound((r) => r + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    const run = async () => {
      const monitors = await loadMonitors(tenantId, signal);
      if (signal.aborted) return;
      if (!monitors.ok) {
        setState(monitors.kind === 'refused' ? { kind: 'hidden' } : { kind: 'failed', message: monitors.message });
        return;
      }
      const [credentials, sensors, inventory] = await Promise.all([
        loadCredentials(tenantId, signal), loadSshSensors(tenantId, signal), loadInventory(tenantId, signal),
      ]);
      if (signal.aborted) return;
      if (!credentials.ok) setState({ kind: 'failed', message: credentials.message });
      else if (!sensors.ok) setState({ kind: 'failed', message: sensors.message });
      else if (!inventory.ok) setState({ kind: 'failed', message: inventory.message });
      else {
        setState({
          kind: 'ready',
          data: { monitors: monitors.value, credentials: credentials.value, sensors: sensors.value, inventory: inventory.value },
        });
      }
    };
    void run();
    return () => controller.abort();
  }, [tenantId, round]);

  useEffect(() => () => lookupRef.current?.abort(), []);
  const reviewing = review !== null;
  useEffect(() => { if (reviewing) reviewHeading.current?.focus(); }, [reviewing]);

  if (state.kind === 'hidden') return null;

  const close = () => {
    lookupRef.current?.abort();
    setEditor(null);
    setReview(null);
    setConfirmed(false);
    setAddingCredential(false);
    setError('');
  };

  const patch = (change: Partial<Editor>) => setEditor((e) => (e ? { ...e, ...change } : e));
  const patchDraft = (change: Partial<SshDraft>) =>
    setEditor((e) => (e ? { ...e, draft: { ...e.draft, ...change } } : e));

  const lookUp = (entityId: string, original: SshMonitor | null) => {
    lookupRef.current?.abort();
    if (!entityId) { patch({ lookup: { kind: 'none' } }); return; }
    const controller = new AbortController();
    lookupRef.current = controller;
    patch({ lookup: { kind: 'loading' } });
    void loadPrimaryAddress(tenantId, entityId, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (!result.ok) { patch({ lookup: { kind: 'failed', message: result.message } }); return; }
      setEditor((e) => {
        if (!e) return e;
        // A stored key belongs to the address it was confirmed for.
        const moved = original !== null && result.value !== original.address;
        return {
          ...e,
          lookup: { kind: 'known', address: result.value },
          draft: moved ? { ...e.draft, hostKeySha256: '' } : e.draft,
        };
      });
    });
  };

  const header = (
    <div className="threshold-rules__header">
      <div>
        <h2 id="ssh-monitor-title">SSH-monitored servers</h2>
        <p className="notify-settings__hint">Collect CPU, memory, disk, network and service status from Linux servers without an agent.</p>
      </div>
      {state.kind === 'ready' ? (
        <div className="threshold-rules__actions">
          <button type="button" disabled={busy} onClick={reload}>Refresh</button>
          <button
            type="button"
            disabled={busy || editor !== null}
            onClick={() => {
              const only = state.data.sensors.length === 1 ? state.data.sensors[0].sensorId : '';
              setNotice('');
              setError('');
              setEditor({
                mode: 'new', original: null, entityId: '', name: '', address: '',
                lookup: { kind: 'none' }, draft: emptyDraft(only), enabled: true,
              });
            }}
          >
            Add SSH server
          </button>
        </div>
      ) : null}
    </div>
  );

  if (state.kind !== 'ready') {
    return (
      <section className="threshold-rules" aria-labelledby="ssh-monitor-title">
        {header}
        {state.kind === 'loading' ? (
          <p className="device-list__status" role="status">Loading SSH-monitored servers...</p>
        ) : (
          <div role="alert">
            <p>{state.message}</p>
            <button type="button" onClick={() => { setState({ kind: 'loading' }); reload(); }}>Retry</button>
          </div>
        )}
      </section>
    );
  }

  const { monitors, credentials, sensors, inventory } = state.data;
  const nameOf = (entityId: string) => inventory.devices.find((d) => d.entityId === entityId)?.displayName ?? entityId;
  const credentialOf = (profileId: string) => {
    const found = credentials.find((c) => c.profileId === profileId);
    return found ? credentialLabel(found) : 'Unknown credential';
  };
  const candidates = inventory.devices.filter(
    (d) => d.lifecycleState === 'ACTIVE' && !monitors.some((m) => m.entityId === d.entityId),
  );

  const openEdit = (monitor: SshMonitor, enabled: boolean) => {
    setNotice('');
    setError('');
    setReview(null);
    setEditor({
      mode: 'edit', original: monitor, entityId: monitor.entityId, name: nameOf(monitor.entityId), address: '',
      lookup: { kind: 'loading' }, draft: draftFrom(monitor), enabled,
    });
    lookUp(monitor.entityId, monitor);
  };

  const disable = async (monitor: SshMonitor) => {
    setBusy(true);
    setError('');
    setNotice('');
    const result = await saveMonitor(tenantId, monitor.entityId, disabledSettings(monitor));
    setBusy(false);
    if (result.ok) { setNotice(`SSH monitoring disabled for ${nameOf(monitor.entityId)}.`); reload(); }
    else setError(result.message);
  };

  const toReview = (event: React.FormEvent) => {
    event.preventDefault();
    if (!editor) return;
    let target: SshTarget;
    const known = editor.lookup.kind === 'known' ? editor.lookup.address : null;
    const typed = parseAddress(editor.address);
    const badAddress = 'Enter an IP address or a fully qualified host name.';
    if (editor.mode === 'new') {
      const name = editor.name.trim();
      if (!name) { setError('Enter a server name.'); return; }
      if (!typed) { setError(badAddress); return; }
      target = { entityId: null, name, address: typed.address, newAddress: typed };
    } else {
      if (!editor.entityId) { setError('Choose a device.'); return; }
      if (editor.lookup.kind !== 'known') { setError('The address of this device is not available yet.'); return; }
      if (!known && !typed) { setError(badAddress); return; }
      target = { entityId: editor.entityId, name: editor.name, address: known ?? typed!.address, newAddress: known ? null : typed };
    }
    const settings = settingsFrom(editor.draft, editor.enabled);
    if (!settings.ok) { setError(settings.message); return; }
    const clash = monitors.find((m) =>
      m.entityId !== target.entityId && m.address === target.address && m.sshPort === settings.value.sshPort);
    if (clash) { setError(`${nameOf(clash.entityId)} is already monitored at that address and port.`); return; }
    setError('');
    setConfirmed(false);
    setReview({ target, settings: settings.value });
  };

  const save = async () => {
    if (!review || !confirmed) return;
    setBusy(true);
    setError('');
    const { target, result } = await saveTarget(tenantId, review.target, review.settings);
    setBusy(false);
    if (target !== review.target) { onInventoryChanged?.(); reload(); }
    if (result.ok) {
      close();
      setNotice(`SSH monitoring saved for ${target.name}.`);
      reload();
      return;
    }
    if (target.entityId) {
      // Keep what was created, so that going back or retrying reuses it.
      const entityId = target.entityId;
      setEditor((e) => (e ? {
        ...e,
        mode: e.mode === 'edit' ? 'edit' : 'existing',
        entityId,
        name: target.name,
        lookup: { kind: 'known', address: target.newAddress ? null : target.address || null },
        draft: result.message === ADDRESS_MOVED ? { ...e.draft, hostKeySha256: '' } : e.draft,
      } : e));
    }
    setConfirmed(false);
    if (result.message === ADDRESS_MOVED) setReview(null);
    else setReview({ target, settings: review.settings });
    setError(target.entityId && review.target.entityId === null
      ? `${result.message} The server was added to inventory; retrying will reuse it.`
      : result.message);
  };

  const needsAddress = editor !== null
    && (editor.mode === 'new' || (editor.lookup.kind === 'known' && editor.lookup.address === null));
  const original = editor?.original ?? null;
  const moved = original !== null && editor?.lookup.kind === 'known' && editor.lookup.address !== original.address;

  return (
    <section className="threshold-rules" aria-labelledby="ssh-monitor-title">
      {header}
      {notice ? <p className="device-list__status" role="status">{notice}</p> : null}
      {error && !editor ? <p role="alert">{error}</p> : null}

      {editor && addingCredential ? (
        <CredentialForm
          tenantId={tenantId}
          onCancel={() => setAddingCredential(false)}
          onCreated={(credential) => {
            setState((s) => (s.kind === 'ready'
              ? { kind: 'ready', data: { ...s.data, credentials: [...s.data.credentials, credential] } } : s));
            patchDraft({ credentialProfileId: credential.profileId });
            setAddingCredential(false);
          }}
        />
      ) : null}

      {editor && !review && !addingCredential ? (
        <form className="threshold-rules__form" onSubmit={toReview} aria-label="SSH server settings">
          <h3>{editor.mode === 'edit' ? `Edit ${editor.name}` : 'Add SSH server'}</h3>
          {sensors.length === 0 ? <p role="alert">No active Sensor can monitor over SSH.</p> : null}
          {editor.mode !== 'edit' ? (
            <label className="notify-settings__field">
              Server
              <select
                value={editor.mode}
                onChange={(e) => {
                  lookupRef.current?.abort();
                  patch({ mode: e.target.value as 'new' | 'existing', entityId: '', name: '', address: '', lookup: { kind: 'none' } });
                }}
              >
                <option value="new">New server</option>
                <option value="existing">Existing device</option>
              </select>
            </label>
          ) : null}
          {editor.mode === 'new' ? (
            <label className="notify-settings__field">
              Server name
              <input value={editor.name} maxLength={200} onChange={(e) => patch({ name: e.target.value })} />
            </label>
          ) : null}
          {editor.mode === 'existing' ? (
            <label className="notify-settings__field">
              Device
              <select
                value={editor.entityId}
                onChange={(e) => {
                  const entityId = e.target.value;
                  patchDraft({ hostKeySha256: '' });
                  patch({ entityId, name: entityId ? nameOf(entityId) : '', address: '' });
                  lookUp(entityId, null);
                }}
              >
                <option value="">Choose an active device</option>
                {editor.entityId && !candidates.some((d) => d.entityId === editor.entityId)
                  ? <option value={editor.entityId}>{editor.name}</option> : null}
                {candidates.map((d) => <option key={d.entityId} value={d.entityId}>{d.displayName}</option>)}
              </select>
            </label>
          ) : null}
          {editor.lookup.kind === 'loading' ? <p role="status">Reading address...</p> : null}
          {editor.lookup.kind === 'failed' ? (
            <div role="alert">
              <p>{editor.lookup.message}</p>
              <button type="button" onClick={() => lookUp(editor.entityId, original)}>Retry</button>
            </div>
          ) : null}
          {editor.lookup.kind === 'known' && editor.lookup.address ? <p>Address: <code>{editor.lookup.address}</code></p> : null}
          {moved ? <p role="alert">This server was monitored at {original?.address}. Enter the host key for its current address.</p> : null}
          {needsAddress ? (
            <label className="notify-settings__field">
              IP address or host name
              <input value={editor.address} maxLength={253} spellCheck={false} onChange={(e) => patch({ address: e.target.value })} />
            </label>
          ) : null}
          <div className="threshold-rules__row">
            <label className="notify-settings__field">
              SSH port
              <input value={editor.draft.sshPort} inputMode="numeric" maxLength={5} onChange={(e) => patchDraft({ sshPort: e.target.value })} />
            </label>
            <label className="notify-settings__field">
              Interval (seconds)
              <input value={editor.draft.intervalSeconds} inputMode="numeric" maxLength={4} onChange={(e) => patchDraft({ intervalSeconds: e.target.value })} />
            </label>
            <label className="notify-settings__field">
              Sensor
              <select value={editor.draft.sensorId} onChange={(e) => patchDraft({ sensorId: e.target.value })}>
                <option value="">Choose a Sensor</option>
                {editor.draft.sensorId && !sensors.some((s) => s.sensorId === editor.draft.sensorId)
                  ? <option value={editor.draft.sensorId}>{editor.draft.sensorId} (unavailable)</option> : null}
                {sensors.map((s) => <option key={s.sensorId} value={s.sensorId}>{s.sensorId}</option>)}
              </select>
            </label>
          </div>
          <div className="threshold-rules__row">
            <label className="notify-settings__field">
              SSH credential
              <select value={editor.draft.credentialProfileId} onChange={(e) => patchDraft({ credentialProfileId: e.target.value })}>
                <option value="">Choose a credential</option>
                {credentials.map((c) => <option key={c.profileId} value={c.profileId}>{credentialLabel(c)}</option>)}
              </select>
            </label>
            <div className="ssh-monitor__inline">
              <button type="button" onClick={() => { setError(''); setAddingCredential(true); }}>New credential</button>
            </div>
          </div>
          <label className="notify-settings__field">
            Host key fingerprint
            <input
              value={editor.draft.hostKeySha256}
              maxLength={300}
              spellCheck={false}
              placeholder="SHA256:..."
              aria-describedby="ssh-monitor-key-hint"
              onChange={(e) => patchDraft({ hostKeySha256: e.target.value })}
            />
          </label>
          <p id="ssh-monitor-key-hint" className="notify-settings__hint">
            On the server, run <code>ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub</code>. If that file is missing, use the RSA key, then the ED25519 key.
          </p>
          <label className="notify-settings__field">
            Services to watch (optional, up to {MAX_SERVICES}, comma separated)
            <input value={editor.draft.services} spellCheck={false} placeholder="nginx, postgresql" onChange={(e) => patchDraft({ services: e.target.value })} />
          </label>
          {error ? <p role="alert">{error}</p> : null}
          <div className="notify-settings__actions">
            <button type="submit">Review</button>
            <button type="button" onClick={close}>Cancel</button>
          </div>
        </form>
      ) : null}

      {editor && review ? (
        <div className="threshold-rules__form" role="group" aria-labelledby="ssh-review-title">
          <h3 id="ssh-review-title" tabIndex={-1} ref={reviewHeading}>Confirm host key for {review.target.name}</h3>
          <dl className="ssh-monitor__facts">
            <dt>Connect to</dt><dd><code>{endpointLabel(review.target.address, review.settings.sshPort)}</code></dd>
            <dt>Credential</dt><dd>{credentialOf(review.settings.credentialProfileId)}</dd>
            <dt>Sensor</dt><dd>{review.settings.sensorId}</dd>
            <dt>Interval</dt><dd>Every {review.settings.intervalSeconds} seconds</dd>
            <dt>Services</dt><dd>{review.settings.services.join(', ') || 'None'}</dd>
            <dt>Monitoring</dt><dd>{review.settings.enabled ? 'Enabled' : 'Disabled'}</dd>
            {original?.hostKeySha256 && original.hostKeySha256 !== review.settings.hostKeySha256 ? (
              <><dt>Previous host key</dt><dd><code>{original.hostKeySha256}</code></dd></>
            ) : null}
            <dt>Host key</dt><dd><code>{review.settings.hostKeySha256}</code></dd>
          </dl>
          <label className="notify-settings__check">
            <input type="checkbox" checked={confirmed} disabled={busy} onChange={(e) => setConfirmed(e.target.checked)} />
            I have checked that this host key belongs to {review.target.name}.
          </label>
          {error ? <p role="alert">{error}</p> : null}
          <div className="notify-settings__actions">
            <button type="button" disabled={!confirmed || busy} onClick={() => void save()}>
              {busy ? 'Saving...' : 'Confirm and save'}
            </button>
            <button type="button" disabled={busy} onClick={() => { setReview(null); setError(''); }}>Back</button>
          </div>
        </div>
      ) : null}

      {inventory.truncated ? <p role="status">Only the first {inventory.devices.length} devices were read.</p> : null}
      <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="SSH-monitored servers table">
        <table className="health-overview__table">
          <caption>SSH-monitored servers ({monitors.length}).</caption>
          <thead>
            <tr>
              {['Server', 'Address', 'Status', 'Last run', 'Credential', 'Sensor', 'Host key', 'Actions'].map((h) => (
                <th key={h} scope="col">{h}</th>
              ))}
            </tr>
          </thead>
          <tbody>
            {monitors.length === 0 ? (
              <tr><td colSpan={8}><div className="health-overview__empty-rows">No SSH-monitored servers yet.</div></td></tr>
            ) : monitors.map((m) => {
              const name = nameOf(m.entityId);
              const locked = busy || editor !== null;
              return (
                <tr key={m.entityId}>
                  <td>{name}</td>
                  <td>{endpointLabel(m.address, m.sshPort)}</td>
                  <td>{monitorStatus(m)}</td>
                  <td>{m.lastRunAt ? new Date(m.lastRunAt).toLocaleString() : 'Never'}</td>
                  <td>{credentialOf(m.credentialProfileId)}</td>
                  <td>{m.sensorId}</td>
                  <td>
                    {hostKeyState(m)}
                    {m.hostKeySha256 ? <code className="ssh-monitor__key">{m.hostKeySha256}</code> : null}
                  </td>
                  <td>
                    <div className="threshold-rules__actions">
                      <button type="button" disabled={locked} aria-label={`Edit ${name}`} onClick={() => openEdit(m, m.enabled)}>Edit</button>
                      {m.enabled && m.hostKeyPolicy === 'ACCEPT_NEW' ? (
                        <button type="button" disabled={locked} aria-label={`Confirm host key for ${name}`} onClick={() => openEdit(m, true)}>Confirm key</button>
                      ) : null}
                      {m.enabled ? (
                        <button type="button" disabled={locked} aria-label={`Disable ${name}`} onClick={() => void disable(m)}>Disable</button>
                      ) : (
                        <button type="button" disabled={locked} aria-label={`Enable ${name}`} onClick={() => openEdit(m, true)}>Enable</button>
                      )}
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </section>
  );
};
