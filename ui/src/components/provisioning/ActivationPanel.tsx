import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import {
  DECISION_REASON_MAX,
  activateCandidate,
  activationEligible,
  type ActivationResultRecord,
  type OnboardingCandidateRecord,
} from '../../platform/onboarding-client';
import {
  EMPTY_ACTIVATION_DRAFT,
  activationBlockerLabel,
  activationFailure,
  activationFormIssues,
  activationInputFromDraft,
  activationResultMessage,
  technicalSummary,
  type ActivationFormDraft,
  type ActivationFormIssues,
} from '../../platform/provisioning-vm';
import {
  listCredentialProfiles,
  type CredentialProfileRecord,
} from '../../platform/credential-profile-client';
import {
  getMonitoringProfileVersion,
  type MonitoringProfileSnapshot,
} from '../../platform/monitoring-profile-client';
import {
  listSensors,
  preferSensorsWithCapability,
  selectableSensors,
  sensorLabel,
  sensorSupportsCapability,
  type SensorSummaryRecord,
} from '../../platform/sensor-inventory-client';
import { OutcomeNotice, TechnicalDetails } from './ProvisioningStatus';
import { isPositiveSafeInteger } from '../../platform/core-api-http';
import { isUuid } from '../../platform/metric-observations';

interface ActivationPanelProps {
  session: CoreApiSession;
  tenantId: string;
  candidate: OnboardingCandidateRecord;
  onActivated: () => void;
}

export const ActivationPanel: React.FC<ActivationPanelProps> = ({
  session,
  tenantId,
  candidate,
  onActivated,
}) => {
  const [draft, setDraft] = useState<ActivationFormDraft>(EMPTY_ACTIVATION_DRAFT);
  const [issues, setIssues] = useState<ActivationFormIssues>({});
  const [submitting, setSubmitting] = useState(false);
  const [result, setResult] = useState<ActivationResultRecord | null>(null);
  const [failure, setFailure] = useState<CoreFailure | null>(null);
  const [sensors, setSensors] = useState<{
    loading: boolean;
    failure: CoreFailure | null;
    items: readonly SensorSummaryRecord[] | null;
  }>({ loading: true, failure: null, items: null });
  const [profiles, setProfiles] = useState<{
    loading: boolean;
    failure: CoreFailure | null;
    items: readonly CredentialProfileRecord[] | null;
  }>({ loading: true, failure: null, items: null });
  const [profileCheck, setProfileCheck] = useState<{
    loading: boolean;
    failure: CoreFailure | null;
    snapshot: MonitoringProfileSnapshot | null;
  }>({ loading: false, failure: null, snapshot: null });
  const idempotency = useRef<{ fingerprint: string; key: string } | null>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const reasonRef = useRef<HTMLTextAreaElement>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);

  useEffect(() => {
    setDraft(EMPTY_ACTIVATION_DRAFT);
    setIssues({});
    setResult(null);
    setFailure(null);
    setProfileCheck({ loading: false, failure: null, snapshot: null });
    idempotency.current = null;
  }, [candidate.candidateId, candidate.revision]);

  useEffect(() => {
    const controller = new AbortController();
    setSensors({ loading: true, failure: null, items: null });
    void listSensors(session, tenantId, { page: 1, limit: 50 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setSensors(next.kind === 'ok'
        ? {
          loading: false,
          failure: null,
          items: preferSensorsWithCapability(selectableSensors(next.page.items), 'DISCOVERY'),
        }
        : { loading: false, failure: next, items: null });
    });
    return () => controller.abort();
  }, [session, tenantId, candidate.candidateId]);

  useEffect(() => {
    const controller = new AbortController();
    setProfiles({ loading: true, failure: null, items: null });
    void listCredentialProfiles(session, tenantId, { limit: 100, offset: 0 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setProfiles(next.kind === 'ok'
        ? { loading: false, failure: null, items: next.profiles.filter((p) => p.status === 'ACTIVE') }
        : { loading: false, failure: next, items: null });
    });
    return () => controller.abort();
  }, [session, tenantId, candidate.candidateId]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  if (!activationEligible(candidate)) {
    return null;
  }

  const updateDraft = (patch: Partial<ActivationFormDraft>) => {
    setDraft((current) => ({ ...current, ...patch }));
    setIssues({});
    if (patch.profileId !== undefined || patch.profileVersion !== undefined) {
      setProfileCheck({ loading: false, failure: null, snapshot: null });
    }
  };

  const verifyProfile = async () => {
    const profileId = draft.profileId.trim();
    const version = Number(draft.profileVersion.trim());
    if (!isUuid(profileId) || !isPositiveSafeInteger(version)) {
      setIssues(activationFormIssues(draft));
      return;
    }
    setProfileCheck({ loading: true, failure: null, snapshot: null });
    const outcome = await getMonitoringProfileVersion(session, tenantId, profileId, version);
    if (outcome.kind === 'ok') {
      setProfileCheck({ loading: false, failure: null, snapshot: outcome.profile });
    } else {
      setProfileCheck({ loading: false, failure: outcome, snapshot: null });
    }
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (submitting) return;
    const found = activationFormIssues(draft);
    setIssues(found);
    if (found.profileId) {
      document.getElementById('provisioning-activate-profile-id')?.focus();
      return;
    }
    if (found.profileVersion) {
      document.getElementById('provisioning-activate-profile-version')?.focus();
      return;
    }
    if (found.sensorId) {
      document.getElementById('provisioning-activate-sensor-id')?.focus();
      return;
    }
    if (found.credentialProfileRef) {
      document.getElementById('provisioning-activate-credential')?.focus();
      return;
    }
    if (found.reason) {
      reasonRef.current?.focus();
      return;
    }
    const input = activationInputFromDraft(draft, candidate.revision);
    const fingerprint = JSON.stringify([candidate.candidateId, input]);
    if (idempotency.current?.fingerprint !== fingerprint) {
      idempotency.current = { fingerprint, key: crypto.randomUUID() };
    }
    setSubmitting(true);
    setFailure(null);
    setResult(null);
    const outcome = await activateCandidate(session, tenantId, candidate.candidateId, input, idempotency.current.key);
    setSubmitting(false);
    if (outcome.kind === 'activated') {
      idempotency.current = null;
      setResult(outcome.result);
      // PREFLIGHT is a durable denial at the same revision — keep the blockers visible.
      // Only ACTIVE advances lifecycle/revision and needs a candidate re-read.
      if (outcome.result.state === 'ACTIVE') {
        onActivated();
      }
    } else {
      setFailure(outcome);
    }
    setFocusOutcome((count) => count + 1);
  };

  const customerFailure = failure ? activationFailure(failure) : null;
  const eligibleProfiles = profiles.items ?? [];

  return (
    <div className="provisioning__activation" data-testid="provisioning-activation">
      <h3 id="provisioning-activate-heading">Request activation</h3>
      <p className="provisioning__hint">
        Core validates entitlement, monitoring profile, capacity, credentials and Sensor assignment.
        A PREFLIGHT reply means blockers were recorded and the device is still not monitored.
      </p>

      {result ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone={result.state === 'ACTIVE' ? 'success' : 'error'}
          title={result.state === 'PREFLIGHT' ? 'Activation blocked' : undefined}
          message={activationResultMessage(result)}
          testId="provisioning-activate-result"
          technical={`request ${result.requestId} · state ${result.state} · revision ${result.candidateRevision}${result.blockers.length ? ` · blockers ${result.blockers.join(',')}` : ''}`}
        />
      ) : null}
      {result && result.state === 'PREFLIGHT' ? (
        <ul className="provisioning__note" data-testid="provisioning-activate-blockers">
          {result.blockers.map((code) => (
            <li key={code} data-blocker={code}>{activationBlockerLabel(code)}</li>
          ))}
        </ul>
      ) : null}
      {customerFailure && failure ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone="error"
          title={customerFailure.title}
          message={customerFailure.message}
          actionLabel={customerFailure.action === 'reload' ? 'Reload candidate' : customerFailure.action === 'retry' ? 'Try again' : undefined}
          onAction={customerFailure.action === 'retry'
            ? () => document.getElementById('provisioning-activate-submit')?.click()
            : customerFailure.action === 'reload'
              ? onActivated
              : undefined}
          technical={technicalSummary(failure)}
          testId="provisioning-activate-failure"
        />
      ) : null}

      <form className="provisioning__form" onSubmit={submit} noValidate aria-labelledby="provisioning-activate-heading">
        <div className="provisioning__field">
          <label htmlFor="provisioning-activate-profile-id">Monitoring profile ID</label>
          <input
            id="provisioning-activate-profile-id"
            type="text"
            autoComplete="off"
            spellCheck={false}
            value={draft.profileId}
            aria-invalid={issues.profileId ? true : undefined}
            aria-describedby={issues.profileId ? 'provisioning-activate-profile-id-error' : 'provisioning-activate-profile-id-hint'}
            onChange={(event) => updateDraft({ profileId: event.target.value })}
          />
          <span id="provisioning-activate-profile-id-hint" className="provisioning__hint">
            Monitoring profile catalogue is not browser-listed yet; enter the Core profile UUID.
          </span>
          {issues.profileId ? <span id="provisioning-activate-profile-id-error" className="provisioning__field-error">{issues.profileId}</span> : null}
        </div>
        <div className="provisioning__field">
          <label htmlFor="provisioning-activate-profile-version">Monitoring profile version</label>
          <input
            id="provisioning-activate-profile-version"
            type="text"
            inputMode="numeric"
            autoComplete="off"
            value={draft.profileVersion}
            aria-invalid={issues.profileVersion ? true : undefined}
            aria-describedby={issues.profileVersion ? 'provisioning-activate-profile-version-error' : undefined}
            onChange={(event) => updateDraft({ profileVersion: event.target.value })}
          />
          {issues.profileVersion ? <span id="provisioning-activate-profile-version-error" className="provisioning__field-error">{issues.profileVersion}</span> : null}
          <div className="provisioning__row-actions">
            <button
              type="button"
              className="button"
              data-testid="provisioning-activate-verify-profile"
              disabled={profileCheck.loading}
              onClick={() => { void verifyProfile(); }}
            >
              {profileCheck.loading ? 'Verifying profile…' : 'Verify exact profile version'}
            </button>
          </div>
          {profileCheck.snapshot ? (
            <p className="provisioning__hint" data-testid="provisioning-activate-profile-verified" role="status">
              Immutable revision confirmed · digest {profileCheck.snapshot.digest.slice(0, 16)}…
              {' '}· {profileCheck.snapshot.monitors.length} monitors
              {' '}· cost model {profileCheck.snapshot.demand.costModelVersion}
              {profileCheck.snapshot.etag ? ` · ETag ${profileCheck.snapshot.etag}` : ''}
              . Profile demand is validated by Core against certified capacity — this UI does not invent occupancy.
            </p>
          ) : null}
          {profileCheck.failure ? (
            <p className="provisioning__note" data-testid="provisioning-activate-profile-verify-error" role="alert">
              {profileCheck.failure.code === 'PROFILE_UNAVAILABLE'
                ? 'Exact monitoring profile version was not found (requires profile.read).'
                : profileCheck.failure.kind === 'forbidden' || profileCheck.failure.kind === 'not-found'
                  ? 'Profile read is not permitted for your role, or the version is not visible for this tenant.'
                  : 'Profile version could not be verified. Activation still requires Core to re-check the exact revision.'}
            </p>
          ) : null}
        </div>
        <div className="provisioning__field">
          <label htmlFor="provisioning-activate-sensor-id">Sensor</label>
          {sensors.loading ? (
            <p className="provisioning__hint" data-testid="provisioning-activate-sensors-loading">Reading authorized Sensors…</p>
          ) : null}
          {sensors.failure ? (
            <p className="provisioning__note" data-testid="provisioning-activate-sensors-error">
              Sensor inventory could not be loaded. You can still type a Sensor ID; Core remains the authority.
            </p>
          ) : null}
          {sensors.items && sensors.items.length > 0 ? (
            <>
              <p className="provisioning__hint" data-testid="provisioning-activate-sensor-compat-hint">
                Sensors with enrolled DISCOVERY compatibility are listed first when Core reports role capabilities.
                Capability is enrolled compatibility only and does not prove collection is running.
              </p>
              <ul className="provisioning__row-actions" data-testid="provisioning-activate-sensor-results">
                {sensors.items.slice(0, 8).map((sensor) => {
                  const discovery = sensorSupportsCapability(sensor, 'DISCOVERY');
                  return (
                    <li key={sensor.sensorId}>
                      <button
                        type="button"
                        className="provisioning__row-link"
                        data-testid={`provisioning-activate-sensor-pick-${sensor.sensorId}`}
                        onClick={() => updateDraft({ sensorId: sensor.sensorId })}
                      >
                        {sensorLabel(sensor)}
                        {discovery === false ? ' · no DISCOVERY enrollment' : ''}
                      </button>
                    </li>
                  );
                })}
              </ul>
            </>
          ) : null}
          <input
            id="provisioning-activate-sensor-id"
            type="text"
            autoComplete="off"
            spellCheck={false}
            value={draft.sensorId}
            aria-invalid={issues.sensorId ? true : undefined}
            aria-describedby={issues.sensorId ? 'provisioning-activate-sensor-id-error' : undefined}
            onChange={(event) => updateDraft({ sensorId: event.target.value })}
          />
          {issues.sensorId ? <span id="provisioning-activate-sensor-id-error" className="provisioning__field-error">{issues.sensorId}</span> : null}
        </div>
        <div className="provisioning__field">
          <label htmlFor="provisioning-activate-credential">Credential profile (optional)</label>
          <select
            id="provisioning-activate-credential"
            value={draft.credentialProfileRef}
            aria-invalid={issues.credentialProfileRef ? true : undefined}
            aria-describedby={issues.credentialProfileRef ? 'provisioning-activate-credential-error' : undefined}
            onChange={(event) => updateDraft({ credentialProfileRef: event.target.value })}
            disabled={profiles.loading}
          >
            <option value="">{profiles.loading ? 'Loading credential profiles…' : 'None'}</option>
            {eligibleProfiles.map((profile) => (
              <option key={profile.profileId} value={profile.profileId}>
                {profile.displayName}
              </option>
            ))}
          </select>
          {issues.credentialProfileRef ? <span id="provisioning-activate-credential-error" className="provisioning__field-error">{issues.credentialProfileRef}</span> : null}
        </div>
        <div className="provisioning__field">
          <label htmlFor="provisioning-activate-reason">Reason (required, recorded in the audit history)</label>
          <textarea
            id="provisioning-activate-reason"
            ref={reasonRef}
            rows={3}
            value={draft.reason}
            maxLength={DECISION_REASON_MAX}
            aria-required="true"
            aria-invalid={issues.reason ? true : undefined}
            aria-describedby={issues.reason ? 'provisioning-activate-reason-error' : 'provisioning-activate-reason-count'}
            onChange={(event) => updateDraft({ reason: event.target.value })}
          />
          <span id="provisioning-activate-reason-count" className="provisioning__hint">
            {draft.reason.length} of {DECISION_REASON_MAX} characters
          </span>
          {issues.reason ? <span id="provisioning-activate-reason-error" className="provisioning__field-error">{issues.reason}</span> : null}
        </div>
        <div className="provisioning__actions">
          <button id="provisioning-activate-submit" type="submit" className="button button--primary" disabled={submitting}>
            {submitting ? 'Requesting activation…' : 'Request activation'}
          </button>
        </div>
      </form>
      <TechnicalDetails
        summary={`activate candidate ${candidate.candidateId} · revision ${candidate.revision}${candidate.entityId ? ` · entity ${candidate.entityId}` : ''}`}
      />
    </div>
  );
};
