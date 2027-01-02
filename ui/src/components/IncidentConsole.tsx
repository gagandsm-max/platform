import React, { useEffect, useRef, useState } from 'react';
import { demoFailureText, demoModeEnabled, demoTenantTruncationNotice } from '../platform/demo-mode';
import { loadTenants, tenantOptionLabel, type ReadResult, type TenantChoice } from '../platform/entity-read';
import {
  HELD_NOTE,
  INCIDENT_LIST_LIMIT,
  affectedSummary,
  causeExplanation,
  confidenceLabel,
  filterIncidents,
  formatIncidentTime,
  heldSummary,
  incidentFailureMessage,
  incidentTabPlan,
  isSensorIncident,
  loadIncident,
  loadIncidents,
  memberNotification,
  orderedMembers,
  rootLabel,
  stateLabel,
  type Incident,
} from '../platform/incident-read';

type Load<T> =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly message: string }
  | { readonly kind: 'ready'; readonly value: T };

const LOADING = { kind: 'loading' } as const;

const settle = <T,>(result: ReadResult<T>, demoMode: boolean, list: boolean): Load<T> => {
  if (result.ok) return { kind: 'ready', value: result.value };
  if (list && result.kind === 'not-found') {
    return { kind: 'failed', message: 'Incidents are not available, or you do not have access to them.' };
  }
  return { kind: 'failed', message: demoFailureText(result.message, result.kind, 'incidents', demoMode) };
};

const useLoad = <T,>(
  key: string | null,
  load: (signal: AbortSignal) => Promise<ReadResult<T>>,
  demoMode: boolean,
  list = false,
): Load<T> => {
  const [loaded, setLoaded] = useState<{ key: string | null; state: Load<T> }>({ key: null, state: LOADING });
  useEffect(() => {
    if (key === null) return undefined;
    const controller = new AbortController();
    load(controller.signal)
      .then((result) => settle(result, demoMode, list))
      .catch((): Load<T> => ({ kind: 'failed', message: incidentFailureMessage('unavailable') }))
      .then((state) => {
        if (!controller.signal.aborted) setLoaded({ key, state });
      });
    return () => {
      controller.abort();
      setLoaded({ key: null, state: LOADING });
    };
    // `key` carries every input of `load`.
  }, [key, demoMode, list]);
  return loaded.key === key && key !== null ? loaded.state : LOADING;
};

const Time: React.FC<{ readonly at: string }> = ({ at }) => <time dateTime={at}>{formatIncidentTime(at)}</time>;

const IncidentDetail: React.FC<{ readonly incident: Incident }> = ({ incident }) => {
  const members = orderedMembers(incident);
  return (
    <>
      <p className="device-list__status">{causeExplanation(incident)}</p>
      <dl className="incident-facts">
        <div><dt>{rootLabel(incident)}</dt><dd>{incident.rootName}</dd></div>
        <div><dt>Confidence</dt><dd>{confidenceLabel(incident.cause)}</dd></div>
        <div><dt>State</dt><dd>{stateLabel(incident.state)}</dd></div>
        <div><dt>Affected devices</dt><dd>{affectedSummary(incident)}</dd></div>
        <div><dt>Held notifications</dt><dd>{heldSummary(incident)}</dd></div>
        <div><dt>Opened</dt><dd><Time at={incident.openedAt} /></dd></div>
        <div><dt>Last changed</dt><dd><Time at={incident.updatedAt} /></dd></div>
        {incident.resolvedAt ? <div><dt>Resolved</dt><dd><Time at={incident.resolvedAt} /></dd></div> : null}
        <div><dt>Rule version</dt><dd>{incident.ruleVersion}</dd></div>
      </dl>
      {incident.state === 'RECOVERING' ? (
        <p className="device-list__status">
          The root device is responding again. Waiting for a new reading from the devices behind it.
        </p>
      ) : null}
      {isSensorIncident(incident) ? null : (
        <>
          <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Incident devices">
            <table className="health-overview__table">
              <caption>Devices in this incident</caption>
              <thead>
                <tr>
                  <th scope="col">Device</th>
                  <th scope="col">Role</th>
                  <th scope="col">Notification</th>
                  <th scope="col">Reason</th>
                  <th scope="col">Joined</th>
                  <th scope="col">Left</th>
                </tr>
              </thead>
              <tbody>
                {members.length === 0 ? (
                  <tr>
                    <td colSpan={6}>
                      <div className="health-overview__empty-rows">No devices are recorded for this incident yet.</div>
                    </td>
                  </tr>
                ) : members.map((member, index) => (
                  <tr key={`${member.alertId}-${index}`}>
                    <td>{member.entityName}</td>
                    <td>{member.role === 'ROOT' ? 'Root' : 'Affected'}</td>
                    <td>{memberNotification(member)}</td>
                    <td>{member.reason}</td>
                    <td><Time at={member.joinedAt} /></td>
                    <td>{member.leftAt ? <Time at={member.leftAt} /> : 'Still in incident'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <p className="device-list__status">{HELD_NOTE}</p>
        </>
      )}
    </>
  );
};

export const IncidentConsole: React.FC<{ readonly activeTab?: string }> = ({ activeTab = 'Open' }) => {
  const demoMode = demoModeEnabled();
  const plan = incidentTabPlan(activeTab);
  const [chosenTenant, setChosenTenant] = useState('');
  const [selected, setSelected] = useState<{ tab: string; tenantId: string; incidentId: string } | null>(null);
  const [round, setRound] = useState(0);
  const [tenantRound, setTenantRound] = useState(0);
  const heading = useRef<HTMLHeadingElement>(null);
  const returnTo = useRef<string | null>(null);

  const tenants = useLoad(`tenants-${tenantRound}`, (signal) => loadTenants(signal), demoMode);
  const choices: readonly TenantChoice[] = tenants.kind === 'ready' ? tenants.value.items : [];
  const tenantId = choices.some((t) => t.tenantId === chosenTenant) ? chosenTenant : choices[0]?.tenantId ?? '';
  const incidentId = selected && selected.tab === activeTab && selected.tenantId === tenantId ? selected.incidentId : '';
  const scope = plan.kind === 'query' && tenantId ? `${tenantId}-${round}` : null;

  const list = useLoad(scope && !incidentId ? scope : null, (signal) => loadIncidents(tenantId, signal), demoMode, true);
  const detail = useLoad(
    scope && incidentId ? `${scope}-${incidentId}` : null,
    (signal) => loadIncident(tenantId, incidentId, signal),
    demoMode,
  );

  useEffect(() => {
    if (incidentId) heading.current?.focus();
  }, [incidentId]);

  useEffect(() => {
    if (list.kind === 'ready' && returnTo.current) {
      document.getElementById(`incident-${returnTo.current}`)?.focus();
      returnTo.current = null;
    }
  }, [list.kind]);

  if (plan.kind === 'unavailable') {
    return <div className="device-list"><p className="device-list__status" role="status">{plan.message}</p></div>;
  }

  const current: Load<unknown> = tenants.kind !== 'ready' || !tenantId ? tenants : incidentId ? detail : list;
  const rows = list.kind === 'ready' ? filterIncidents(list.value, plan.states) : [];
  const truncated = list.kind === 'ready' && list.value.length >= INCIDENT_LIST_LIMIT;

  return (
    <div className="device-list" data-incident-console-state={current.kind}>
      <div className="threshold-rules__actions">
        {choices.length > 1 ? (
          <label className="device-list__tenant">
            Tenant
            <select value={tenantId} onChange={(event) => { setSelected(null); setChosenTenant(event.target.value); }}>
              {choices.map((tenant) => (
                <option key={tenant.tenantId} value={tenant.tenantId}>{tenantOptionLabel(choices, tenant)}</option>
              ))}
            </select>
          </label>
        ) : null}
        <button type="button" className="context-button" onClick={() => { setRound((value) => value + 1); if (!tenantId) setTenantRound((value) => value + 1); }}>Refresh</button>
      </div>
      {tenants.kind === 'ready' && tenants.value.hasMore ? <p role="status">{demoTenantTruncationNotice(demoMode)}</p> : null}
      {tenants.kind === 'ready' && !tenantId ? (
        <p className="device-list__status" role="status">No tenants available for this account.</p>
      ) : null}

      {incidentId ? (
        <section className="threshold-rules" aria-labelledby="incident-detail-title">
          <div className="threshold-rules__header">
            <h2 id="incident-detail-title" tabIndex={-1} ref={heading}>
              {detail.kind === 'ready' ? `Incident: ${detail.value.rootName}` : 'Incident'}
            </h2>
            <button
              type="button"
              className="context-button"
              onClick={() => { returnTo.current = incidentId; setSelected(null); }}
            >
              Back to incidents
            </button>
          </div>
          {detail.kind === 'loading' ? <p className="device-list__status" role="status">Loading incident...</p> : null}
          {detail.kind === 'failed' ? <p role="alert">{detail.message}</p> : null}
          {detail.kind === 'ready' ? <IncidentDetail incident={detail.value} /> : null}
        </section>
      ) : (
        <>
          {current.kind === 'loading' ? <p className="device-list__status" role="status">Loading incidents...</p> : null}
          {current.kind === 'failed' ? <p role="alert">{current.message} No incidents are shown.</p> : null}
          {list.kind === 'ready' ? (
            <>
              <p className="device-list__status">
                Incidents group devices that stopped responding behind an upstream device, and Sensors that stopped reporting.
                Other alerts stay in the Alert Console.
              </p>
              <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Incident list">
                <table className="health-overview__table">
                  <caption>
                    {`${activeTab} incidents (${rows.length}).`}
                    {truncated ? ` Only the first ${INCIDENT_LIST_LIMIT} incidents, unresolved first, were read.` : ''}
                  </caption>
                  <thead>
                    <tr>
                      <th scope="col">Root</th>
                      <th scope="col">State</th>
                      <th scope="col">Confidence</th>
                      <th scope="col">Affected devices</th>
                      <th scope="col">Held notifications</th>
                      <th scope="col">Opened</th>
                      {activeTab === 'Resolved' ? <th scope="col">Resolved</th> : null}
                    </tr>
                  </thead>
                  <tbody>
                    {rows.length === 0 ? (
                      <tr>
                        <td colSpan={activeTab === 'Resolved' ? 7 : 6}>
                          <div className="health-overview__empty-rows" role="status">
                            {`No ${activeTab.toLowerCase()} incidents found. This does not mean everything is healthy.`}
                          </div>
                        </td>
                      </tr>
                    ) : rows.map((incident) => (
                      <tr key={incident.incidentId}>
                        <td>
                          <button
                            type="button"
                            id={`incident-${incident.incidentId}`}
                            className="context-button"
                            aria-label={`Open incident ${incident.rootName}, opened ${formatIncidentTime(incident.openedAt)}`}
                            onClick={() => setSelected({ tab: activeTab, tenantId, incidentId: incident.incidentId })}
                          >
                            {incident.rootName}
                          </button>
                        </td>
                        <td>{stateLabel(incident.state)}</td>
                        <td>{confidenceLabel(incident.cause)}</td>
                        <td>{affectedSummary(incident)}</td>
                        <td>{heldSummary(incident)}</td>
                        <td><Time at={incident.openedAt} /></td>
                        {activeTab === 'Resolved' ? (
                          <td>{incident.resolvedAt ? <Time at={incident.resolvedAt} /> : 'Unknown'}</td>
                        ) : null}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {rows.some((incident) => !isSensorIncident(incident)) ? (
                <p className="device-list__status">{HELD_NOTE}</p>
              ) : null}
            </>
          ) : null}
        </>
      )}
    </div>
  );
};
