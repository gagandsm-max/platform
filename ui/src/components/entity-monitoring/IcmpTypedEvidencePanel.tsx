/**
 * Bounded ICMP typed-evidence panel for the selected entity.
 * Uses allowlisted GET …/typed-evidence?family=ICMP. NO_DATA ≠ DEVICE_DOWN.
 */

import React, { useEffect, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { codeLabel } from '../../platform/customer-labels';
import {
  getTypedEvidence,
  typedEvidenceStateMessage,
  type TypedEvidenceRecord,
} from '../../platform/typed-evidence-client';

interface IcmpTypedEvidencePanelProps {
  session: CoreApiSession;
  tenantId: string | null;
  entityId: string | null;
  from: string;
  to: string;
}

type LoadState =
  | { readonly kind: 'idle' }
  | { readonly kind: 'loading' }
  | { readonly kind: 'ok'; readonly evidence: TypedEvidenceRecord }
  | { readonly kind: 'failure'; readonly failure: CoreFailure };

const when = (iso: string): string => {
  const ms = Date.parse(iso);
  return Number.isFinite(ms) ? new Date(ms).toLocaleString() : iso;
};

export const IcmpTypedEvidencePanel: React.FC<IcmpTypedEvidencePanelProps> = ({
  session,
  tenantId,
  entityId,
  from,
  to,
}) => {
  const [state, setState] = useState<LoadState>({ kind: 'idle' });
  const [reloadKey, setReloadKey] = useState(0);

  useEffect(() => {
    if (!tenantId || !entityId) {
      setState({ kind: 'idle' });
      return undefined;
    }
    // Prefer the metric draft window when it is a valid <=24h range; otherwise use last hour.
    const fromMs = Date.parse(from);
    const toMs = Date.parse(to);
    const windowOk = Number.isFinite(fromMs) && Number.isFinite(toMs) && fromMs < toMs && (toMs - fromMs) <= 24 * 60 * 60 * 1000;
    const queryFrom = windowOk ? from : new Date(Date.now() - 60 * 60 * 1000).toISOString();
    const queryTo = windowOk ? to : new Date().toISOString();
    const controller = new AbortController();
    setState({ kind: 'loading' });
    getTypedEvidence(
      session,
      tenantId,
      entityId,
      { family: 'ICMP', from: queryFrom, to: queryTo, limit: 50 },
      controller.signal,
    ).then((result) => {
      if (controller.signal.aborted) return;
      setState(result.kind === 'ok'
        ? { kind: 'ok', evidence: result.evidence }
        : { kind: 'failure', failure: result });
    });
    return () => controller.abort();
  }, [session, tenantId, entityId, from, to, reloadKey]);

  if (!tenantId || !entityId) {
    return (
      <section className="entity-monitoring__typed-evidence" data-testid="icmp-typed-evidence" data-state="idle">
        <h3>ICMP typed evidence</h3>
        <p className="entity-monitoring__hint">Select an entity to load ICMP probe history for the metric window.</p>
      </section>
    );
  }

  return (
    <section className="entity-monitoring__typed-evidence" data-testid="icmp-typed-evidence" data-state={state.kind}>
      <h3>ICMP typed evidence</h3>
      <p className="entity-monitoring__hint">
        Historical ICMP probe records for this entity. Missing history never means the device is down.
      </p>
      {state.kind === 'loading' ? <p role="status">Loading ICMP typed evidence…</p> : null}
      {state.kind === 'failure' ? (
        <div role="alert" data-testid="icmp-typed-evidence-failure">
          <p>
            {state.failure.kind === 'forbidden'
              ? 'ICMP typed evidence is not authorized for this entity.'
              : state.failure.kind === 'unavailable'
                ? 'Telemetry store was unavailable. Try again; this is not device down.'
                : 'ICMP typed evidence could not be shown for this window.'}
          </p>
          <button type="button" onClick={() => setReloadKey((key) => key + 1)}>Retry</button>
        </div>
      ) : null}
      {state.kind === 'ok' ? (
        <>
          <p role="status" data-testid="icmp-typed-evidence-state" data-evidence-state={state.evidence.state}>
            {typedEvidenceStateMessage(state.evidence.state)}
          </p>
          {state.evidence.observations.length > 0 ? (
            <div className="entity-monitoring__table-scroll" role="region" aria-label="ICMP typed evidence" tabIndex={0}>
              <table>
                <caption className="sr-only">ICMP typed observations</caption>
                <thead>
                  <tr>
                    <th scope="col">Observed</th>
                    <th scope="col">Sensor</th>
                    <th scope="col">Quality</th>
                    <th scope="col">Status</th>
                    <th scope="col">Record</th>
                  </tr>
                </thead>
                <tbody>
                  {state.evidence.observations.map((row) => (
                    <tr key={`${row.sequenceId}-${row.timestamp}`}>
                      <td><time dateTime={row.timestamp}>{when(row.timestamp)}</time></td>
                      <td>{row.sensorId}</td>
                      <td>{codeLabel(row.quality)}</td>
                      <td>{codeLabel(row.status)}</td>
                      <td>{row.recordType}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : null}
        </>
      ) : null}
    </section>
  );
};
