import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { codeLabel } from '../../platform/customer-labels';
import {
  SNMP_AUTH_PROTOCOLS,
  SNMP_PRIVACY_PROTOCOLS,
  SNMP_SECURITY_LEVELS,
  SNMP_VERSIONS,
  createCredentialProfile,
  legacyAcknowledgementRequired,
  listCredentialProfiles,
  revokeCredentialProfile,
  rotateCredentialProfile,
  type CredentialProfileRecord,
} from '../../platform/credential-profile-client';
import {
  EMPTY_CREDENTIAL_DRAFT,
  clearCredentialSecrets,
  credentialFailure,
  credentialFormIssues,
  credentialInputFromDraft,
  readDataState,
  technicalSummary,
  type CredentialFormDraft,
} from '../../platform/provisioning-vm';
import { OutcomeNotice, ReadStatus } from './ProvisioningStatus';

const PAGE_SIZE = 50;

const SECURITY_LEVEL_LABELS: Readonly<Record<string, string>> = {
  NO_AUTH_NO_PRIV: 'No authentication, no privacy',
  AUTH_NO_PRIV: 'Authentication, no privacy',
  AUTH_PRIV: 'Authentication and privacy',
};

type FormMode = { kind: 'create' } | { kind: 'rotate'; profile: CredentialProfileRecord };
type Outcome = { tone: 'success' | 'error'; title?: string; message: string; technical: string | null; reload: boolean };

const profileSummary = (profile: CredentialProfileRecord): string => {
  const p = profile.nonsecretParameters;
  if (!p.version) return codeLabel(profile.type);
  if (p.version !== '3') return `SNMP v${p.version}`;
  return `SNMP v3 · ${p.securityLevel ? SECURITY_LEVEL_LABELS[p.securityLevel] ?? codeLabel(p.securityLevel) : 'security level not reported'}`;
};

interface CredentialProfilesPanelProps {
  session: CoreApiSession;
  tenantId: string;
}

export const CredentialProfilesPanel: React.FC<CredentialProfilesPanelProps> = ({ session, tenantId }) => {
  const [offset, setOffset] = useState(0);
  const [listKey, setListKey] = useState(0);
  const [list, setList] = useState<{ loading: boolean; failure: CoreFailure | null; profiles: readonly CredentialProfileRecord[] | null }>(
    { loading: true, failure: null, profiles: null },
  );
  const [mode, setMode] = useState<FormMode | null>(null);
  const [draft, setDraft] = useState<CredentialFormDraft>(EMPTY_CREDENTIAL_DRAFT);
  const [issues, setIssues] = useState<string[]>([]);
  const [revoking, setRevoking] = useState<CredentialProfileRecord | null>(null);
  const [busy, setBusy] = useState(false);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const returnFocus = useRef<HTMLElement | null>(null);
  const formHeadingRef = useRef<HTMLHeadingElement>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const issuesRef = useRef<HTMLDivElement>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    setList((current) => ({ ...current, loading: true, failure: null }));
    listCredentialProfiles(session, tenantId, { limit: PAGE_SIZE, offset }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setList(next.kind === 'ok' ? { loading: false, failure: null, profiles: next.profiles } : { loading: false, failure: next, profiles: null });
    });
    return () => controller.abort();
  }, [session, tenantId, offset, listKey]);

  useEffect(() => {
    if (mode) formHeadingRef.current?.focus();
  }, [mode]);

  useEffect(() => {
    if (revoking) confirmHeadingRef.current?.focus();
  }, [revoking]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  const openForm = (next: FormMode, trigger: HTMLElement) => {
    returnFocus.current = trigger;
    setRevoking(null);
    setOutcome(null);
    setIssues([]);
    setDraft(next.kind === 'rotate'
      ? { ...EMPTY_CREDENTIAL_DRAFT, displayName: next.profile.displayName, sensorIdsText: next.profile.allowedSensorIds.join('\n') }
      : EMPTY_CREDENTIAL_DRAFT);
    setMode(next);
  };

  const closeForm = () => {
    setMode(null);
    setDraft(EMPTY_CREDENTIAL_DRAFT);
    setIssues([]);
    returnFocus.current?.focus();
  };

  const update = (patch: Partial<CredentialFormDraft>) => {
    setDraft((current) => ({ ...current, ...patch }));
    setIssues([]);
  };

  const finish = (next: Outcome, keepFormOpen: boolean) => {
    setOutcome(next);
    if (!keepFormOpen) setMode(null);
    if (next.tone === 'success') setListKey((key) => key + 1);
    setFocusOutcome((count) => count + 1);
  };

  const submitForm = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!mode || busy) return;
    const found = credentialFormIssues(draft);
    if (found.length > 0) {
      setIssues(found);
      setTimeout(() => issuesRef.current?.focus(), 0);
      return;
    }
    const input = credentialInputFromDraft(draft);
    setDraft(clearCredentialSecrets(draft));
    setBusy(true);
    setOutcome(null);
    const result = mode.kind === 'create'
      ? await createCredentialProfile(session, tenantId, input)
      : await rotateCredentialProfile(session, tenantId, mode.profile.profileId, mode.profile.revision, input);
    setBusy(false);
    if (result.kind === 'created' || result.kind === 'rotated') {
      setDraft(EMPTY_CREDENTIAL_DRAFT);
      finish({
        tone: 'success',
        message: result.kind === 'created'
          ? `Profile "${result.profile.displayName}" was created. Its secret values are stored by the server and cannot be shown again.`
          : `Profile "${result.profile.displayName}" was rotated. The new secret values are stored by the server and cannot be shown again.`,
        technical: `profile ${result.profile.profileId} · revision ${result.profile.revision}`,
        reload: false,
      }, false);
    } else {
      const customer = credentialFailure(result, mode.kind);
      finish({ tone: 'error', title: customer.title, message: customer.message, technical: technicalSummary(result), reload: customer.action === 'reload' }, true);
    }
  };

  const confirmRevoke = async () => {
    if (!revoking || busy) return;
    setBusy(true);
    const result = await revokeCredentialProfile(session, tenantId, revoking.profileId, revoking.revision);
    setBusy(false);
    setRevoking(null);
    if (result.kind === 'revoked') {
      finish({ tone: 'success', message: `Profile "${result.profile.displayName}" was revoked. Discovery and monitoring can no longer use it.`, technical: `profile ${result.profile.profileId} · revision ${result.profile.revision}`, reload: false }, false);
    } else {
      const customer = credentialFailure(result, 'revoke');
      finish({ tone: 'error', title: customer.title, message: customer.message, technical: technicalSummary(result), reload: customer.action === 'reload' }, false);
    }
  };

  const cancelRevoke = () => {
    setRevoking(null);
    returnFocus.current?.focus();
  };

  const state = readDataState({ loading: list.loading, failure: list.failure, itemCount: list.profiles ? list.profiles.length : null }, 'collection');
  const v3 = draft.version === '3';
  const auth = v3 && draft.securityLevel !== 'NO_AUTH_NO_PRIV';
  const privacy = v3 && draft.securityLevel === 'AUTH_PRIV';
  const legacy = legacyAcknowledgementRequired({ version: draft.version, securityLevel: draft.securityLevel, authProtocol: draft.authProtocol, privacyProtocol: draft.privacyProtocol });

  return (
    <div className="provisioning__stack">
      <div className="provisioning__toolbar">
        <button type="button" className="button button--primary" onClick={(event) => openForm({ kind: 'create' }, event.currentTarget)}>
          New credential profile
        </button>
        <button type="button" onClick={() => setListKey((key) => key + 1)}>Refresh</button>
      </div>
      <p className="provisioning__hint">
        Secret values are write-only. After you save, they are never shown again; to change them, rotate the profile.
      </p>

      {outcome ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone={outcome.tone}
          title={outcome.title}
          message={outcome.message}
          technical={outcome.technical}
          actionLabel={outcome.reload ? 'Reload profiles' : undefined}
          onAction={outcome.reload ? () => { setOutcome(null); setMode(null); setListKey((key) => key + 1); } : undefined}
          testId="provisioning-credential-outcome"
        />
      ) : null}

      {revoking ? (
        <section className="provisioning__panel provisioning__panel--warning" role="alertdialog" aria-modal="false"
          aria-labelledby="provisioning-revoke-heading" aria-describedby="provisioning-revoke-message"
          onKeyDown={(event) => { if (event.key === 'Escape') cancelRevoke(); }}>
          <h3 id="provisioning-revoke-heading" ref={confirmHeadingRef} tabIndex={-1}>Revoke “{revoking.displayName}”?</h3>
          <p id="provisioning-revoke-message">
            Discovery and monitoring that use this profile will no longer be able to authenticate with it. A revoked profile cannot be
            reactivated from this screen.
          </p>
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" disabled={busy} onClick={confirmRevoke}>
              {busy ? 'Revoking…' : 'Revoke profile'}
            </button>
            <button type="button" className="button button--secondary" onClick={cancelRevoke}>Cancel</button>
          </div>
        </section>
      ) : null}

      {mode ? (
        <section className="provisioning__panel" aria-labelledby="provisioning-credential-form-heading"
          onKeyDown={(event) => { if (event.key === 'Escape' && !(event.target instanceof HTMLSelectElement)) closeForm(); }}>
          <h3 id="provisioning-credential-form-heading" ref={formHeadingRef} tabIndex={-1}>
            {mode.kind === 'create' ? 'New credential profile' : `Rotate “${mode.profile.displayName}”`}
          </h3>
          {mode.kind === 'rotate' ? (
            <p className="provisioning__hint">Rotation replaces all secret values. Enter the complete new credentials.</p>
          ) : null}
          {issues.length > 0 ? (
            <div ref={issuesRef} className="provisioning__outcome provisioning__outcome--error" role="alert" tabIndex={-1}>
              <strong>Check these details</strong>
              <ul>{issues.map((issue) => <li key={issue}>{issue}</li>)}</ul>
            </div>
          ) : null}
          <form className="provisioning__form" onSubmit={submitForm} noValidate autoComplete="off">
            <label htmlFor="provisioning-credential-name">
              Name
              <input id="provisioning-credential-name" type="text" value={draft.displayName} maxLength={255}
                onChange={(event) => update({ displayName: event.target.value })} />
            </label>
            <label htmlFor="provisioning-credential-sensors">
              Allowed Sensor IDs
              <textarea id="provisioning-credential-sensors" rows={2} value={draft.sensorIdsText}
                aria-describedby="provisioning-credential-sensors-hint" onChange={(event) => update({ sensorIdsText: event.target.value })} />
              <span id="provisioning-credential-sensors-hint" className="provisioning__hint">
                One Sensor ID per line or separated by commas. A Sensor picker is not available yet because the server does not offer a
                Sensor list to the browser.
              </span>
            </label>
            <label htmlFor="provisioning-credential-version">
              SNMP version
              <select id="provisioning-credential-version" value={draft.version}
                onChange={(event) => update({ ...clearCredentialSecrets(draft), version: event.target.value, legacyAcknowledged: false })}>
                {SNMP_VERSIONS.map((version) => <option key={version} value={version}>{`v${version}`}</option>)}
              </select>
            </label>
            {!v3 ? (
              <label htmlFor="provisioning-credential-community">
                Community string
                <input id="provisioning-credential-community" type="password" autoComplete="new-password" value={draft.community}
                  onChange={(event) => update({ community: event.target.value })} />
              </label>
            ) : (
              <>
                <label htmlFor="provisioning-credential-username">
                  Username
                  <input id="provisioning-credential-username" type="text" autoComplete="off" value={draft.username} maxLength={64}
                    onChange={(event) => update({ username: event.target.value })} />
                </label>
                <label htmlFor="provisioning-credential-level">
                  Security level
                  <select id="provisioning-credential-level" value={draft.securityLevel}
                    onChange={(event) => update({ ...clearCredentialSecrets(draft), securityLevel: event.target.value })}>
                    {SNMP_SECURITY_LEVELS.map((level) => <option key={level} value={level}>{SECURITY_LEVEL_LABELS[level]}</option>)}
                  </select>
                </label>
                {auth ? (
                  <div className="provisioning__inline-fields">
                    <label htmlFor="provisioning-credential-auth-protocol">
                      Authentication protocol
                      <select id="provisioning-credential-auth-protocol" value={draft.authProtocol} onChange={(event) => update({ authProtocol: event.target.value })}>
                        {SNMP_AUTH_PROTOCOLS.map((protocol) => <option key={protocol} value={protocol}>{protocol}</option>)}
                      </select>
                    </label>
                    <label htmlFor="provisioning-credential-auth-secret">
                      Authentication passphrase
                      <input id="provisioning-credential-auth-secret" type="password" autoComplete="new-password" value={draft.authSecret}
                        onChange={(event) => update({ authSecret: event.target.value })} />
                    </label>
                  </div>
                ) : null}
                {privacy ? (
                  <div className="provisioning__inline-fields">
                    <label htmlFor="provisioning-credential-privacy-protocol">
                      Privacy protocol
                      <select id="provisioning-credential-privacy-protocol" value={draft.privacyProtocol} onChange={(event) => update({ privacyProtocol: event.target.value })}>
                        {SNMP_PRIVACY_PROTOCOLS.map((protocol) => <option key={protocol} value={protocol}>{protocol}</option>)}
                      </select>
                    </label>
                    <label htmlFor="provisioning-credential-privacy-secret">
                      Privacy passphrase
                      <input id="provisioning-credential-privacy-secret" type="password" autoComplete="new-password" value={draft.privacySecret}
                        onChange={(event) => update({ privacySecret: event.target.value })} />
                    </label>
                  </div>
                ) : null}
                <label htmlFor="provisioning-credential-context">
                  Context name (optional)
                  <input id="provisioning-credential-context" type="text" value={draft.contextName} onChange={(event) => update({ contextName: event.target.value })} />
                </label>
              </>
            )}
            {legacy ? (
              <label className="provisioning__choice">
                <input type="checkbox" checked={draft.legacyAcknowledged} onChange={(event) => update({ legacyAcknowledged: event.target.checked })} />
                I understand this version, security level or algorithm is a legacy option with weaker protection.
              </label>
            ) : null}
            <div className="provisioning__actions">
              <button type="submit" className="button button--primary" disabled={busy}>
                {busy ? 'Saving…' : mode.kind === 'create' ? 'Create profile' : 'Rotate profile'}
              </button>
              <button type="button" className="button button--secondary" onClick={closeForm}>Cancel</button>
            </div>
          </form>
        </section>
      ) : null}

      <section aria-labelledby="provisioning-credential-list-heading">
        <h2 id="provisioning-credential-list-heading">Credential profiles</h2>
        <ReadStatus
          state={state}
          failure={list.failure}
          scope="collection"
          loadingTitle="Loading credential profiles"
          emptyTitle="No credential profiles"
          emptyMessage="The server returned no credential profiles for your tenant. Create one to use SNMP discovery."
          onRetry={() => setListKey((key) => key + 1)}
          copy={list.failure ? credentialFailure(list.failure, 'read') : undefined}
        />
        {state === 'normal' && list.profiles ? (
          <table className="provisioning__table">
            <caption className="sr-only">Credential profiles</caption>
            <thead>
              <tr><th scope="col">Name</th><th scope="col">Type</th><th scope="col">Status</th><th scope="col">Allowed Sensors</th><th scope="col">Actions</th></tr>
            </thead>
            <tbody>
              {list.profiles.map((profile) => (
                <tr key={profile.profileId} data-profile-id={profile.profileId}>
                  <td>{profile.displayName}</td>
                  <td>{profileSummary(profile)}</td>
                  <td>{codeLabel(profile.status)}</td>
                  <td>{profile.allowedSensorIds.length}</td>
                  <td>
                    {profile.status === 'ACTIVE' ? (
                      <div className="provisioning__row-actions">
                        <button type="button" onClick={(event) => openForm({ kind: 'rotate', profile }, event.currentTarget)}>
                          Rotate<span className="sr-only"> {profile.displayName}</span>
                        </button>
                        <button type="button" onClick={(event) => {
                          returnFocus.current = event.currentTarget;
                          setMode(null);
                          setOutcome(null);
                          setRevoking(profile);
                        }}>
                          Revoke<span className="sr-only"> {profile.displayName}</span>
                        </button>
                      </div>
                    ) : 'No actions'}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : null}
        {list.profiles ? (
          <div className="provisioning__pager" role="group" aria-label="Credential profile pages">
            <button type="button" disabled={offset === 0} onClick={() => setOffset((o) => Math.max(0, o - PAGE_SIZE))}>Previous</button>
            <button type="button" disabled={list.profiles.length < PAGE_SIZE} onClick={() => setOffset((o) => o + PAGE_SIZE)}>Next</button>
          </div>
        ) : null}
      </section>
    </div>
  );
};
