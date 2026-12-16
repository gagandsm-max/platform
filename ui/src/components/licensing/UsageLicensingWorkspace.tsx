import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { OutcomeNotice, ReadStatus } from '../provisioning/ProvisioningStatus';
import type { MonitoringSession } from '../../platform/entity-monitoring';
import { isAbortFailure, readCurrentTenantId, type CoreFailure } from '../../platform/core-api-http';
import { availabilityFromRead } from '../../platform/feature-availability';
import { readDataState, technicalSummary } from '../../platform/provisioning-vm';
import {
  getLicence,
  isLicenceFailure,
  loadLicenceArtifact,
  type LicenceView,
} from '../../platform/licence-client';
import { reportingFailure } from '../../platform/reporting-vm';
import type { CustomerFailure } from '../../platform/provisioning-vm';

function licenceFailure(failure: CoreFailure, mode: 'read' | 'write'): CustomerFailure {
  if (failure.kind === 'forbidden') {
    return {
      state: 'permission-restricted',
      title: 'Permission needed',
      message: mode === 'read'
        ? 'Your role does not allow reading licence state.'
        : 'Your role does not allow loading a licence artifact. Nothing was applied.',
      action: 'none',
    };
  }
  if (failure.kind === 'stale') {
    return {
      state: 'stale',
      title: 'Licence changed elsewhere',
      message: 'The licence version no longer matches. Reload the current state and try again. Nothing was applied.',
      action: 'reload',
    };
  }
  return reportingFailure(failure, 'read');
}

function formatWhen(iso: string | null): string {
  if (!iso) return 'Not reported';
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
}

function stateLabel(state: string): string {
  switch (state) {
    case 'LICENCE_MISSING': return 'No effective licence';
    case 'ACTIVE': return 'Active';
    case 'EXPIRED_GRACE_15D': return 'Expired — 15-day grace';
    case 'EXPIRED': return 'Expired';
    case 'NOT_YET_VALID': return 'Not yet valid';
    default: return state;
  }
}

interface UsageLicensingWorkspaceProps {
  session: MonitoringSession;
  activeTab: string;
}

/**
 * Usage & Licensing workspace bound to GET/POST /licence.
 * Forecast / growth / module-history tabs stay truthful unavailable — no invented charts.
 */
export const UsageLicensingWorkspace: React.FC<UsageLicensingWorkspaceProps> = ({
  session,
  activeTab,
}) => {
  const [loading, setLoading] = useState(true);
  const [failure, setFailure] = useState<CoreFailure | null>(null);
  const [tenantId, setTenantId] = useState<string | null>(null);
  const [view, setView] = useState<LicenceView | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [artifact, setArtifact] = useState('');
  const [busy, setBusy] = useState(false);
  const [outcome, setOutcome] = useState<{
    tone: 'success' | 'error';
    title: string;
    message: string;
    technical: string | null;
  } | null>(null);
  const outcomeRef = useRef<HTMLDivElement | null>(null);
  const artifactId = useId();

  const reload = useCallback(() => setReloadKey((n) => n + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setFailure(null);
    void (async () => {
      const tenant = await readCurrentTenantId(session, controller.signal);
      if (controller.signal.aborted) return;
      if (tenant.kind !== 'ok') {
        if (isAbortFailure(tenant)) return;
        setTenantId(null);
        setView(null);
        setFailure(tenant);
        setLoading(false);
        return;
      }
      setTenantId(tenant.tenantId);
      const result = await getLicence(session, tenant.tenantId, controller.signal);
      if (controller.signal.aborted) return;
      if (isLicenceFailure(result)) {
        setView(null);
        setFailure(result);
        setLoading(false);
        return;
      }
      setView(result.value);
      setFailure(null);
      setLoading(false);
    })();
    return () => controller.abort();
  }, [session, reloadKey]);

  useEffect(() => {
    if (outcome) outcomeRef.current?.focus();
  }, [outcome]);

  const onLoad = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!view || !tenantId) return;
    setBusy(true);
    setOutcome(null);
    const result = await loadLicenceArtifact(session, tenantId, artifact, view.version);
    setBusy(false);
    if (isLicenceFailure(result)) {
      const copy = licenceFailure(result, 'write');
      setOutcome({
        tone: 'error',
        title: copy.title,
        message: copy.message,
        technical: technicalSummary(result),
      });
      if (result.kind === 'stale') reload();
      return;
    }
    setArtifact('');
    setView(result.value);
    setOutcome({
      tone: 'success',
      title: 'Licence artifact accepted',
      message: `State is now ${stateLabel(result.value.state)}. Activation permitted: ${result.value.withinActivationValidity ? 'yes' : 'no'}. Polling permitted: ${result.value.withinPollingValidity ? 'yes' : 'no'}.`,
      technical: null,
    });
  };

  if (failure && (failure.kind === 'not-found' || failure.kind === 'forbidden' || failure.kind === 'unauthenticated')) {
    return (
      <div data-testid="licence-unavailable">
        <FeatureAvailabilityNotice status={availabilityFromRead('Usage and licensing', failure)} />
        <div className="provisioning__toolbar">
          <button type="button" className="button button--secondary" onClick={reload}>Try again</button>
        </div>
      </div>
    );
  }

  const state = readDataState({ loading, failure, itemCount: view ? 1 : null }, 'collection');
  if (loading || (failure && !view)) {
    return (
      <ReadStatus
        state={state}
        failure={failure}
        scope="collection"
        loadingTitle="Loading licence state"
        emptyTitle="No licence state"
        emptyMessage=""
        onRetry={reload}
        copy={failure ? licenceFailure(failure, 'read') : undefined}
      />
    );
  }

  if (!view) return null;

  const tab = activeTab.toLowerCase();
  const showExpiry = tab.includes('expiry') || tab.includes('grace') || tab === 'expiry/grace state' || tab === '';
  const showMeters = tab.includes('licensed') || tab.includes('module') || tab.includes('usage');
  const showForecast = tab.includes('growth') || tab.includes('forecast');

  if (showForecast && !showExpiry && !showMeters) {
    return (
      <section className="licence-workspace" data-testid="licence-forecast-unavailable" aria-labelledby="licence-forecast-heading">
        <h2 id="licence-forecast-heading">Growth and forecast</h2>
        <p className="provisioning__hint">
          Forecast and growth views need a usage-history service that is not available yet. This tab does not invent charts or projections from the current snapshot.
        </p>
        <button type="button" className="button button--secondary" onClick={reload}>Refresh licence snapshot</button>
      </section>
    );
  }

  return (
    <section className="licence-workspace" data-testid="licence-workspace" aria-labelledby="licence-heading">
      <h2 id="licence-heading" tabIndex={-1}>Usage and licensing</h2>
      <p className="provisioning__hint">
        State comes from the signed licence currently admitted for your tenant. Missing licence is not the same as unlimited entitlement.
        The 15-day post-expiry grace is distinct from the pre-expiry reminder.
      </p>

      <dl className="licence-workspace__grid" data-testid="licence-state-grid">
        <div><dt>State</dt><dd data-testid="licence-state">{stateLabel(view.state)}</dd></div>
        {view.authorityCode ? <div><dt>Authority code</dt><dd><code>{view.authorityCode}</code></dd></div> : null}
        <div><dt>Expires</dt><dd>{formatWhen(view.expiryAt)}</dd></div>
        <div><dt>Grace until</dt><dd>{formatWhen(view.graceUntil)}</dd></div>
        <div><dt>New activations permitted</dt><dd>{view.withinActivationValidity ? 'Yes' : 'No'}</dd></div>
        <div><dt>Polling permitted</dt><dd>{view.withinPollingValidity ? 'Yes' : 'No'}</dd></div>
        <div><dt>Unreconciled active entities</dt><dd>{view.unreconciledEntities}</dd></div>
        <div><dt>Licence version</dt><dd><code title={view.version}>{view.version.slice(0, 12)}…</code></dd></div>
      </dl>

      {(showMeters || showExpiry) && view.meters.length > 0 ? (
        <div className="licence-workspace__meters" role="region" aria-label="Licensed meters" tabIndex={0}>
          <h3>Licensed meters</h3>
          <table className="incident-rca__table" data-testid="licence-meters">
            <thead>
              <tr>
                <th scope="col">Meter</th>
                <th scope="col">Licensed</th>
                <th scope="col">Used</th>
                <th scope="col">Unit</th>
              </tr>
            </thead>
            <tbody>
              {view.meters.map((meter) => (
                <tr key={meter.meterKey}>
                  <td>{meter.meterKey}</td>
                  <td>{meter.unlimited ? 'Unlimited' : (meter.licensed ?? 'Not reported')}</td>
                  <td>{meter.used}</td>
                  <td>{meter.unit}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : null}

      {(showMeters || showExpiry) && view.meters.length === 0 ? (
        <p className="provisioning__hint" data-testid="licence-meters-empty">
          No meter rows were returned for this tenant. That is not proof of unlimited capacity.
        </p>
      ) : null}

      <form className="licence-workspace__load" onSubmit={(event) => void onLoad(event)}>
        <h3>Load signed licence artifact</h3>
        <p className="provisioning__hint">
          Requires permission to manage licences. The load uses the exact current licence version so a concurrent change cannot be overwritten. Wildcard versions are rejected.
        </p>
        <label htmlFor={artifactId}>Signed artifact</label>
        <textarea
          id={artifactId}
          name="artifact"
          rows={4}
          value={artifact}
          onChange={(event) => setArtifact(event.target.value)}
          disabled={busy}
          autoComplete="off"
          spellCheck={false}
        />
        <div className="provisioning__actions">
          <button type="submit" className="button button--primary" disabled={busy || artifact.trim().length === 0}>
            {busy ? 'Loading…' : 'Load artifact'}
          </button>
          <button type="button" className="button button--secondary" onClick={reload} disabled={busy}>Refresh</button>
        </div>
      </form>

      {outcome ? (
        <OutcomeNotice
          ref={outcomeRef}
          tone={outcome.tone}
          title={outcome.title}
          message={outcome.message}
          technical={outcome.technical}
          testId="licence-outcome"
        />
      ) : null}
    </section>
  );
};
