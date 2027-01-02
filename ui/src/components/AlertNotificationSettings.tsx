import React, { useEffect, useState } from 'react';
import { demoModeEnabled } from '../platform/demo-mode';
import { tenantOptionLabel, type TenantChoice } from '../platform/entity-read';
import {
  emptyNotifySettings,
  loadNotifySettings,
  loadNotifyTenants,
  saveNotifySettings,
  sendNotifyTest,
  type NotifySave,
  type NotifySettings,
} from '../platform/alert-notify-settings';

type ScreenState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly message: string; readonly tenants: readonly TenantChoice[]; readonly tenantId: string }
  | { readonly kind: 'ready'; readonly tenants: readonly TenantChoice[]; readonly tenantId: string; readonly settings: NotifySettings };

const draftFrom = (settings: NotifySettings): NotifySave => ({
  emailEnabled: settings.emailEnabled,
  smtpHost: settings.smtpHost,
  smtpPort: settings.smtpPort,
  smtpStartTls: settings.smtpStartTls,
  smtpUsername: settings.smtpUsername,
  smtpPassword: '',
  mailFrom: settings.mailFrom,
  mailTo: settings.mailTo,
  webhookEnabled: settings.webhookEnabled,
  webhookUrl: settings.webhookUrl,
  smtpSecurity: settings.smtpSecurity,
  smtpAuth: settings.smtpAuth,
  oauthTenant: settings.oauthTenant,
  oauthClientId: settings.oauthClientId,
  smtpCaCertificate: settings.smtpCaCertificate,
});

export const AlertNotificationSettings: React.FC = () => {
  const demoMode = demoModeEnabled();
  const [tenantId, setTenantId] = useState('');
  const [state, setState] = useState<ScreenState>({ kind: 'loading' });
  const [draft, setDraft] = useState<NotifySave>(draftFrom(emptyNotifySettings()));
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });
    setNotice(null);
    const run = async () => {
      const tenants = await loadNotifyTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!tenants.ok) {
        setState({
          kind: 'failed',
          message: tenants.kind === 'unauthorized'
            ? 'Sign in to change notification settings.'
            : tenants.kind === 'not-found'
              ? 'You do not have permission to change notification settings.'
              : 'Notification settings could not be loaded.',
          tenants: [],
          tenantId: '',
        });
        return;
      }
      const selected = tenants.value.items.some((tenant) => tenant.tenantId === tenantId)
        ? tenantId
        : tenants.value.items[0]?.tenantId ?? '';
      if (selected !== tenantId) setTenantId(selected);
      if (!selected) {
        setState({ kind: 'ready', tenants: [], tenantId: '', settings: emptyNotifySettings() });
        setDraft(draftFrom(emptyNotifySettings()));
        return;
      }
      const settings = await loadNotifySettings(selected, controller.signal);
      if (controller.signal.aborted) return;
      if (!settings.ok) {
        setState({
          kind: 'failed',
          message: settings.message,
          tenants: tenants.value.items,
          tenantId: selected,
        });
        return;
      }
      setDraft(draftFrom(settings.value));
      setState({
        kind: 'ready',
        tenants: tenants.value.items,
        tenantId: selected,
        settings: settings.value,
      });
    };
    void run().catch(() => {
      if (controller.signal.aborted) return;
      setState({
        kind: 'failed',
        message: 'Notification settings could not be loaded.',
        tenants: [],
        tenantId: '',
      });
    });
    return () => controller.abort();
  }, [tenantId]);

  const tenants = state.kind === 'loading' ? [] : state.tenants;
  const selectedTenant = state.kind === 'loading' ? tenantId : state.tenantId;

  const update = (patch: Partial<NotifySave>) => setDraft((current) => ({ ...current, ...patch }));

  const onSave = async () => {
    if (!selectedTenant || busy) return;
    setBusy(true);
    setNotice(null);
    const controller = new AbortController();
    const saved = await saveNotifySettings(selectedTenant, draft, controller.signal);
    setBusy(false);
    if (!saved.ok) {
      setNotice(saved.message);
      return;
    }
    setDraft(draftFrom(saved.value));
    setState({ kind: 'ready', tenants, tenantId: selectedTenant, settings: saved.value });
    setNotice('Notification settings saved.');
  };

  const onTest = async () => {
    if (!selectedTenant || busy) return;
    setBusy(true);
    setNotice(null);
    const controller = new AbortController();
    const result = await sendNotifyTest(selectedTenant, controller.signal);
    setBusy(false);
    if (!result.ok) {
      setNotice(result.message);
      return;
    }
    setNotice(result.value.message);
  };

  return (
    <section className="notify-settings" data-notify-settings-state={state.kind} data-demo-mode={demoMode ? 'on' : 'off'}>
      <header className="workspace-header">
        <div>
          <p className="eyebrow">Administration</p>
          <h1>Alert notifications</h1>
          <p className="workspace-description">
            Choose how this tenant is told when an alert opens or clears. Notifications stay off until you turn them on and save.
          </p>
        </div>
      </header>

      {tenants.length > 1 ? (
        <label className="notify-settings__field">
          Tenant
          <select
            value={selectedTenant}
            onChange={(event) => setTenantId(event.target.value)}
          >
            {tenants.map((tenant) => (
              <option key={tenant.tenantId} value={tenant.tenantId}>
                {tenantOptionLabel(tenants, tenant)}
              </option>
            ))}
          </select>
        </label>
      ) : null}

      {state.kind === 'loading' ? <p role="status">Loading notification settings.</p> : null}
      {state.kind === 'failed' ? <p role="status">{state.message}</p> : null}
      {state.kind === 'ready' && !state.tenantId ? <p role="status">No tenant is available for notification settings.</p> : null}

      {state.kind === 'ready' && state.tenantId ? (
        <form
          className="notify-settings__form"
          onSubmit={(event) => {
            event.preventDefault();
            void onSave();
          }}
        >
          <label className="notify-settings__check">
            <input
              type="checkbox"
              checked={draft.emailEnabled}
              onChange={(event) => update({ emailEnabled: event.target.checked })}
            />
            Send an email
          </label>
          <label className="notify-settings__field">
            Mail server
            <input value={draft.smtpHost} onChange={(event) => update({ smtpHost: event.target.value })} autoComplete="off" />
          </label>
          <label className="notify-settings__field">
            Port
            <input value={draft.smtpPort} onChange={(event) => update({ smtpPort: event.target.value })} inputMode="numeric" autoComplete="off" />
          </label>
          <label className="notify-settings__field">
            Connection security
            <select
              value={draft.smtpSecurity}
              onChange={(event) => update({ smtpSecurity: event.target.value as NotifySave['smtpSecurity'] })}
            >
              <option value="STARTTLS">STARTTLS (usually port 587)</option>
              <option value="TLS">TLS from the start (usually port 465)</option>
              <option value="NONE">None, for an internal relay without a login (usually port 25)</option>
            </select>
          </label>
          <label className="notify-settings__field">
            Sign-in method
            <select
              value={draft.smtpAuth}
              onChange={(event) => update({ smtpAuth: event.target.value as NotifySave['smtpAuth'] })}
            >
              <option value="PASSWORD">Password, or no login</option>
              <option value="MICROSOFT365">Microsoft 365 (OAuth)</option>
              <option value="GOOGLE">Google Workspace (OAuth)</option>
            </select>
          </label>
          {draft.smtpAuth === 'MICROSOFT365' ? (
            <>
              <label className="notify-settings__field">
                Directory (tenant) ID
                <input value={draft.oauthTenant} onChange={(event) => update({ oauthTenant: event.target.value })} autoComplete="off" />
              </label>
              <label className="notify-settings__field">
                Application (client) ID
                <input value={draft.oauthClientId} onChange={(event) => update({ oauthClientId: event.target.value })} autoComplete="off" />
              </label>
            </>
          ) : null}
          <label className="notify-settings__field">
            Mail login name
            <input value={draft.smtpUsername} onChange={(event) => update({ smtpUsername: event.target.value })} autoComplete="off" />
          </label>
          {draft.smtpAuth === 'GOOGLE' ? (
            <label className="notify-settings__field">
              Service account key file (paste the whole JSON)
              <textarea
                rows={4}
                value={draft.smtpPassword}
                onChange={(event) => update({ smtpPassword: event.target.value })}
                autoComplete="off"
              />
            </label>
          ) : (
            <label className="notify-settings__field">
              {draft.smtpAuth === 'MICROSOFT365' ? 'Client secret' : 'Mail login'}
              <input
                type="password"
                value={draft.smtpPassword}
                onChange={(event) => update({ smtpPassword: event.target.value })}
                autoComplete="new-password"
              />
            </label>
          )}
          <p className="notify-settings__hint">
            {state.settings.mailLoginSet
              ? 'A mail login is saved. Leave this blank to keep it unless you change the server, port, login name, security, sign-in method, or certificate. The saved login is never shown.'
              : 'No mail login is saved yet. Any login you save is never shown again.'}
          </p>
          <label className="notify-settings__field">
            Private certificate authority (PEM, only if your mail server needs it)
            <textarea rows={3} value={draft.smtpCaCertificate} onChange={(event) => update({ smtpCaCertificate: event.target.value })} autoComplete="off" />
          </label>
          <label className="notify-settings__field">
            From address
            <input value={draft.mailFrom} onChange={(event) => update({ mailFrom: event.target.value })} autoComplete="off" />
          </label>
          <label className="notify-settings__field">
            Send to
            <input value={draft.mailTo} onChange={(event) => update({ mailTo: event.target.value })} autoComplete="off" />
          </label>
          <label className="notify-settings__check">
            <input
              type="checkbox"
              checked={draft.webhookEnabled}
              onChange={(event) => update({ webhookEnabled: event.target.checked })}
            />
            Send a webhook
          </label>
          <label className="notify-settings__field">
            Webhook address
            <input value={draft.webhookUrl} onChange={(event) => update({ webhookUrl: event.target.value })} autoComplete="off" />
          </label>
          <div className="notify-settings__actions">
            <button type="submit" disabled={busy}>Save settings</button>
            <button type="button" disabled={busy} onClick={() => void onTest()}>Send a test</button>
          </div>
        </form>
      ) : null}

      {notice ? <p role="status">{notice}</p> : null}
    </section>
  );
};
