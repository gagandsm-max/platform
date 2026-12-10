import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import {
  getIncidentFlightRecorder,
  pinIncidentFlightRecorder,
  type FlightRecorderRead,
} from '../../platform/incident-rca-client';
import { formatWhen } from '../../platform/incident-rca-vm';
import { pinFailureOutcome } from '../../platform/flight-recorder-vm';
import { availabilityFromRead } from '../../platform/feature-availability';
import { technicalSummary } from '../../platform/provisioning-vm';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { OutcomeNotice } from '../provisioning/ProvisioningStatus';

interface FlightRecorderPanelProps {
  readonly session: CoreApiSession;
  readonly tenantId: string;
  readonly incidentId: string;
}

/**
 * Bounded Incident Flight Recorder against reviewed OI OperationalApiPaths
 * (GET …/flight-recorder, POST …:pin). Concealed 404 on product heads without
 * the allowlist shows unavailable — never invents packet or completeness claims.
 */
export const FlightRecorderPanel: React.FC<FlightRecorderPanelProps> = ({
  session,
  tenantId,
  incidentId,
}) => {
  const [loading, setLoading] = useState(true);
  const [failure, setFailure] = useState<CoreFailure | null>(null);
  const [read, setRead] = useState<FlightRecorderRead | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [pinning, setPinning] = useState(false);
  const [outcome, setOutcome] = useState<{ tone: 'success' | 'error'; message: string; technical: string | null } | null>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setFailure(null);
    getIncidentFlightRecorder(session, tenantId, incidentId, null, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      if (next.kind === 'ok') {
        setRead(next.read);
        setFailure(null);
      } else {
        setRead(null);
        setFailure(next);
      }
      setLoading(false);
    });
    return () => controller.abort();
  }, [session, tenantId, incidentId, reloadKey]);

  useEffect(() => {
    if (outcome) outcomeRef.current?.focus();
  }, [outcome]);

  const pin = async () => {
    if (pinning) return;
    setPinning(true);
    setOutcome(null);
    const next = await pinIncidentFlightRecorder(session, tenantId, incidentId);
    setPinning(false);
    if (next.kind === 'pinned') {
      setOutcome({
        tone: 'success',
        message: `Evidence window pinned (${next.manifest.state}, completeness ${next.manifest.completenessScore}).`,
        technical: `window ${next.manifest.evidenceWindowId} · event ${next.manifest.eventId} · hash ${next.manifest.manifestHash.slice(0, 12)}…`,
      });
      setReloadKey((n) => n + 1);
      return;
    }
    const copy = pinFailureOutcome(next);
    setOutcome({ tone: copy.tone, message: copy.message, technical: copy.technical });
    if (copy.shouldRefresh) setReloadKey((n) => n + 1);
  };

  if (failure && (failure.kind === 'not-found' || failure.kind === 'forbidden' || failure.kind === 'unauthenticated')) {
    return (
      <div data-testid="flight-recorder-unavailable">
        <FeatureAvailabilityNotice status={availabilityFromRead('Incident Flight Recorder', failure)} headingLevel={3} />
        <button type="button" className="button button--secondary" onClick={() => setReloadKey((n) => n + 1)}>Try again</button>
      </div>
    );
  }

  if (loading && !read) {
    return <p role="status" data-testid="flight-recorder-loading">Loading Incident Flight Recorder…</p>;
  }

  if (failure && !read) {
    return (
      <div data-testid="flight-recorder-error">
        <FeatureAvailabilityNotice
          headingLevel={3}
          status={availabilityFromRead('Incident Flight Recorder', failure)}
        />
        <p className="incident-rca__hint" role="note">{technicalSummary(failure)}</p>
        <button type="button" className="button button--secondary" onClick={() => setReloadKey((n) => n + 1)}>Try again</button>
      </div>
    );
  }

  if (!read) return null;
  const { bundle } = read;

  return (
    <section className="incident-rca__panel" aria-labelledby="flight-recorder-heading" data-testid="flight-recorder-panel">
      <h3 id="flight-recorder-heading">Incident Flight Recorder</h3>
      <p className="incident-rca__hint">
        Bounded evidence window from Core. Partial state and missing sources are explicit — completeness is not invented.
        Packet capture attachment remains a separate governed capability when Core exposes it.
      </p>
      <dl className="incident-rca__facts" data-testid="flight-recorder-facts">
        <div><dt>Window state</dt><dd data-testid="flight-recorder-state">{bundle.state}</dd></div>
        <div><dt>Completeness score</dt><dd>{bundle.completenessScore}</dd></div>
        <div><dt>Trigger</dt><dd>{bundle.triggerType}</dd></div>
        <div><dt>Requested by</dt><dd>{bundle.requestedBy}</dd></div>
        <div><dt>Window start</dt><dd>{formatWhen(bundle.windowStart)}</dd></div>
        <div><dt>Window end</dt><dd>{formatWhen(bundle.windowEnd)}</dd></div>
        <div><dt>Captured</dt><dd>{formatWhen(bundle.capturedAt)}</dd></div>
        <div><dt>Evidence window</dt><dd><code>{bundle.evidenceWindowId}</code></dd></div>
      </dl>
      {bundle.missingSources.length > 0 ? (
        <div data-testid="flight-recorder-missing">
          <h4 className="incident-rca__subheading">Missing sources</h4>
          <ul className="incident-rca__evidence">
            {bundle.missingSources.map((source) => <li key={source}><code>{source}</code></li>)}
          </ul>
        </div>
      ) : (
        <p className="incident-rca__hint">No missing sources were reported for this window.</p>
      )}
      <div className="incident-rca__table-scroll" role="region" aria-label="Flight Recorder timeline" tabIndex={0}>
        {bundle.timeline.length === 0 ? (
          <p className="incident-rca__hint" data-testid="flight-recorder-timeline-empty">No timeline entries in this window.</p>
        ) : (
          <table className="incident-rca__table" data-testid="flight-recorder-timeline">
            <caption className="sr-only">Flight Recorder timeline</caption>
            <thead>
              <tr>
                <th scope="col">When</th>
                <th scope="col">Stream</th>
                <th scope="col">Summary</th>
                <th scope="col">Quality</th>
              </tr>
            </thead>
            <tbody>
              {bundle.timeline.map((entry, index) => (
                <tr key={`${entry.sourceRef}-${index}`}>
                  <td>{formatWhen(entry.occurredAt)}</td>
                  <td>{entry.stream}</td>
                  <td>{entry.summary}</td>
                  <td>{entry.quality}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
      {read.pinnedManifests.length > 0 ? (
        <div data-testid="flight-recorder-pinned">
          <h4 className="incident-rca__subheading">Pinned windows</h4>
          <ul className="incident-rca__evidence">
            {read.pinnedManifests.map((event) => (
              <li key={event.eventId}>
                {event.type} · seq {event.seq} · {formatWhen(event.occurredAt)} · <code>{event.eventId}</code>
              </li>
            ))}
          </ul>
        </div>
      ) : null}
      <div className="incident-rca__actions">
        <button type="button" className="button button--secondary" onClick={() => setReloadKey((n) => n + 1)} disabled={loading || pinning}>
          Refresh window
        </button>
        <button type="button" className="button button--primary" onClick={() => void pin()} disabled={pinning}>
          {pinning ? 'Pinning…' : 'Pin evidence window'}
        </button>
      </div>
      <p className="incident-rca__hint">Pin requires incidents.manage. It records a durable manifest; it does not claim root cause.</p>
      {outcome ? (
        <div ref={outcomeRef} tabIndex={-1}>
          <OutcomeNotice tone={outcome.tone} message={outcome.message} technical={outcome.technical} />
        </div>
      ) : null}
    </section>
  );
};
