/**
 * Bounded Core incident reads for the Incident Console (UI-056).
 * A failed read is never shown as an empty incident list.
 */

import { getJson, isUuid, type ReadFailureKind, type ReadResult } from './entity-read.js';

/** Core returns at most this many incidents, unresolved first. */
export const INCIDENT_LIST_LIMIT = 100;

export type IncidentState = 'OPEN' | 'RECOVERING' | 'RESOLVED';
export type IncidentCause = 'PROBABLE' | 'INCONCLUSIVE';
export type IncidentRole = 'ROOT' | 'SYMPTOM';

export interface IncidentMember {
  readonly alertId: string;
  readonly entityId: string;
  readonly entityName: string;
  readonly role: IncidentRole;
  readonly suppressed: boolean;
  readonly reason: string;
  readonly joinedAt: string;
  readonly leftAt: string | null;
}

export interface Incident {
  readonly incidentId: string;
  readonly rootEntityId: string | null;
  readonly rootName: string;
  readonly state: IncidentState;
  readonly cause: IncidentCause;
  readonly ruleVersion: string;
  readonly openedAt: string;
  readonly updatedAt: string;
  readonly resolvedAt: string | null;
  readonly sensorId: string | null;
  readonly unmonitoredDevices: number | null;
  readonly members: readonly IncidentMember[];
}

export type IncidentTabPlan =
  | { readonly kind: 'query'; readonly states: readonly IncidentState[] }
  | { readonly kind: 'unavailable'; readonly message: string };

/** Only the lifecycle states Core records can be listed. */
export const incidentTabPlan = (tab: string): IncidentTabPlan => {
  if (tab === 'Open') return { kind: 'query', states: ['OPEN', 'RECOVERING'] };
  if (tab === 'Resolved') return { kind: 'query', states: ['RESOLVED'] };
  return {
    kind: 'unavailable',
    message: `The ${tab} view is not available. Incidents are recorded as open, recovering or resolved.`,
  };
};

export const filterIncidents = (
  incidents: readonly Incident[],
  states: readonly IncidentState[],
): readonly Incident[] => incidents.filter((incident) => states.includes(incident.state));

export const incidentFailureMessage = (kind: ReadFailureKind): string => {
  switch (kind) {
    case 'unauthorized':
      return 'Sign in to view incidents.';
    case 'not-found':
      return 'This incident was not found, or you do not have access to it.';
    case 'invalid':
      return 'Received unexpected incident data.';
    default:
      return 'Unable to load incidents.';
  }
};

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const text = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;

const uuid = (value: unknown): string | null => {
  const id = text(value);
  return id && isUuid(id) ? id : null;
};

const time = (value: unknown): string | null => {
  const at = text(value);
  return at && !Number.isNaN(Date.parse(at)) ? at : null;
};

const oneOf = <T extends string>(value: unknown, allowed: readonly T[]): T | null =>
  allowed.find((candidate) => candidate === value) ?? null;

const parseMember = (item: unknown): IncidentMember | null => {
  if (!isRecord(item)) return null;
  const alertId = uuid(item.alertId);
  const entityId = uuid(item.entityId);
  const role = oneOf<IncidentRole>(item.role, ['ROOT', 'SYMPTOM']);
  const reason = text(item.reason);
  const joinedAt = time(item.joinedAt);
  const leftAt = time(item.leftAt);
  if (!alertId || !entityId || !role || !reason || !joinedAt) return null;
  if (typeof item.suppressed !== 'boolean' || (item.leftAt != null && !leftAt)) return null;
  return {
    alertId,
    entityId,
    entityName: text(item.entityName) ?? entityId,
    role,
    suppressed: item.suppressed,
    reason,
    joinedAt,
    leftAt,
  };
};

export const parseIncident = (item: unknown): Incident | null => {
  if (!isRecord(item) || !Array.isArray(item.members)) return null;
  const incidentId = uuid(item.incidentId);
  const rootEntityId = uuid(item.rootEntityId);
  const sensorId = text(item.sensorId);
  const state = oneOf<IncidentState>(item.state, ['OPEN', 'RECOVERING', 'RESOLVED']);
  const cause = oneOf<IncidentCause>(item.cause, ['PROBABLE', 'INCONCLUSIVE']);
  const ruleVersion = text(item.ruleVersion);
  const openedAt = time(item.openedAt);
  const updatedAt = time(item.updatedAt);
  const resolvedAt = time(item.resolvedAt);
  if (!incidentId || !state || !cause || !ruleVersion || !openedAt || !updatedAt) return null;
  if ((item.rootEntityId != null && !rootEntityId) || (item.sensorId != null && !sensorId)) return null;
  if ((item.resolvedAt != null && !resolvedAt) || (!rootEntityId && !sensorId)) return null;
  let unmonitoredDevices: number | null = null;
  if (item.unmonitoredDevices != null) {
    const count = item.unmonitoredDevices;
    if (typeof count !== 'number' || !Number.isInteger(count) || count < 0) return null;
    unmonitoredDevices = count;
  }
  const members: IncidentMember[] = [];
  for (const raw of item.members) {
    const member = parseMember(raw);
    if (!member) return null;
    members.push(member);
  }
  return {
    incidentId,
    rootEntityId,
    rootName: text(item.rootName) ?? rootEntityId ?? `Sensor ${sensorId}`,
    state,
    cause,
    ruleVersion,
    openedAt,
    updatedAt,
    resolvedAt,
    sensorId,
    unmonitoredDevices,
    members,
  };
};

export const parseIncidentList = (payload: unknown): readonly Incident[] | null => {
  if (!Array.isArray(payload)) return null;
  const incidents: Incident[] = [];
  for (const raw of payload) {
    const incident = parseIncident(raw);
    if (!incident) return null;
    incidents.push(incident);
  }
  return incidents;
};

const fail = <T>(kind: ReadFailureKind): ReadResult<T> => ({
  ok: false,
  kind,
  message: incidentFailureMessage(kind),
});

export const incidentPath = (tenantId: string, incidentId?: string): string =>
  `/api/v1/tenants/${tenantId}/incidents${incidentId ? `/${incidentId}` : ''}`;

export const loadIncidents = async (
  tenantId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<readonly Incident[]>> => {
  if (!isUuid(tenantId)) return fail('invalid');
  const result = await getJson(incidentPath(tenantId), signal, fetcher);
  if (result.ok !== true) {
    return fail(result.ok === false ? result.kind : 'invalid');
  }
  const incidents = parseIncidentList(result.value);
  return incidents ? { ok: true, value: incidents } : fail('invalid');
};

export const loadIncident = async (
  tenantId: string,
  incidentId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<Incident>> => {
  if (!isUuid(tenantId) || !isUuid(incidentId)) return fail('invalid');
  const result = await getJson(incidentPath(tenantId, incidentId), signal, fetcher);
  if (result.ok !== true) {
    return fail(result.ok === false ? result.kind : 'invalid');
  }
  const incident = parseIncident(result.value);
  return incident && incident.incidentId === incidentId ? { ok: true, value: incident } : fail('invalid');
};

export const isSensorIncident = (incident: Incident): boolean => incident.rootEntityId === null;

const plural = (count: number, noun: string): string => `${count} ${noun}${count === 1 ? '' : 's'}`;

const distinctDevices = (members: readonly IncidentMember[]): number =>
  new Set(members.map((member) => member.entityId)).size;

/** A live incident counts the devices still in it; a resolved one counts every device it held. */
const countedMembers = (incident: Incident): readonly IncidentMember[] =>
  incident.members.filter(
    (member) => member.role === 'SYMPTOM' && (incident.state === 'RESOLVED' || member.leftAt === null),
  );

export const affectedSummary = (incident: Incident): string => {
  if (isSensorIncident(incident)) {
    return incident.unmonitoredDevices === null
      ? 'Number of unmonitored devices unknown'
      : `${plural(incident.unmonitoredDevices, 'device')} not monitored`;
  }
  return plural(distinctDevices(countedMembers(incident)), 'device');
};

export const heldCount = (incident: Incident): number =>
  distinctDevices(countedMembers(incident).filter((member) => member.suppressed));

export const heldSummary = (incident: Incident): string => {
  if (isSensorIncident(incident)) return 'None';
  const count = heldCount(incident);
  return count === 0 ? 'None' : `Marked for ${plural(count, 'device')}`;
};

export const HELD_NOTE =
  'A notification is held only if it was still waiting to be sent when the device was grouped. One that was already sent stays sent.';

export const memberNotification = (member: IncidentMember): string => {
  if (!member.suppressed) return 'Not held';
  if (member.leftAt === null) return 'Held';
  return member.reason === 'no longer explained by this cause' ? 'Released' : 'Was held';
};

export const stateLabel = (state: IncidentState): string =>
  ({ OPEN: 'Open', RECOVERING: 'Recovering', RESOLVED: 'Resolved' })[state];

export const confidenceLabel = (cause: IncidentCause): string =>
  cause === 'PROBABLE' ? 'Probable' : 'Inconclusive';

export const rootLabel = (incident: Incident): string => {
  if (isSensorIncident(incident)) return 'Sensor';
  return incident.cause === 'PROBABLE' ? 'Probable root device' : 'Possible root device';
};

export const causeExplanation = (incident: Incident): string => {
  if (isSensorIncident(incident)) {
    return incident.state === 'RESOLVED'
      ? 'This Sensor had stopped reporting. Its devices were not marked down because of it.'
      : 'This Sensor has stopped reporting. The state of its devices is unknown, and they are not marked down because of it.';
  }
  return incident.cause === 'PROBABLE'
    ? 'This device and the devices that depend on it stopped responding together. The cause is probable, not confirmed.'
    : 'The evidence is not enough to name a probable cause. Check the reasons listed for each device.';
};

/** Root first, then devices still in the incident, then those that left. */
export const orderedMembers = (incident: Incident): readonly IncidentMember[] => {
  const rank = (member: IncidentMember) => (member.role === 'ROOT' ? 0 : member.leftAt === null ? 1 : 2);
  return [...incident.members].sort((a, b) => rank(a) - rank(b));
};

export const formatIncidentTime = (at: string): string => new Date(at).toLocaleString();
