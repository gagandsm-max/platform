import test from 'node:test';
import assert from 'node:assert/strict';
import {
  affectedSummary, causeExplanation, confidenceLabel, filterIncidents, heldSummary, incidentTabPlan,
  loadIncident, loadIncidents, memberNotification, orderedMembers, parseIncident, parseIncidentList, rootLabel,
} from '../.test-dist/platform/incident-read.js';

const id = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const at = '2027-01-03T01:00:00.123456Z';
const member = (n, over = {}) => ({
  alertId: id(100 + n), entityId: id(200 + n), entityName: `d${n}`, role: 'SYMPTOM', suppressed: true,
  reason: 'upstream is not responding', joinedAt: at, leftAt: null, ...over,
});
const incident = (over = {}) => ({
  incidentId: id(1), rootEntityId: id(200), rootName: 'core', state: 'OPEN', cause: 'PROBABLE',
  ruleVersion: 'corr-v1', openedAt: at, updatedAt: at, resolvedAt: null, sensorId: null, unmonitoredDevices: null,
  members: [member(1), member(0, { role: 'ROOT', suppressed: false, reason: 'not responding' }), member(2)],
  ...over,
});
const sensor = incident({ rootEntityId: null, rootName: 'Sensor s1', sensorId: 's1', unmonitoredDevices: 4, members: [] });
const reply = (body, status = 200) => async () =>
  new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const signal = new AbortController().signal;

test('tabs map only to recorded incident states', () => {
  assert.deepEqual(incidentTabPlan('Open').states, ['OPEN', 'RECOVERING']);
  assert.deepEqual(incidentTabPlan('Resolved').states, ['RESOLVED']);
  for (const tab of ['Acknowledged', 'Investigating', 'Closed', 'Suppressed']) {
    assert.equal(incidentTabPlan(tab).kind, 'unavailable');
  }
  const all = ['OPEN', 'RECOVERING', 'RESOLVED'].map((state) => incident({ state }));
  assert.equal(filterIncidents(all, incidentTabPlan('Open').states).length, 2);
});

test('parser accepts device and sensor incidents and rejects malformed ones', () => {
  assert.equal(parseIncidentList([incident(), sensor]).length, 2);
  assert.deepEqual(parseIncidentList([]), []);
  assert.equal(parseIncidentList({ items: [] }), null);
  for (const bad of [
    { incidentId: 'x' }, { state: 'CLOSED' }, { cause: 'CONFIRMED' }, { openedAt: 'soon' },
    { rootEntityId: null }, { unmonitoredDevices: -1 }, { members: null }, { resolvedAt: 5 },
    { members: [member(1, { suppressed: 'yes' })] }, { members: [member(1, { role: 'OTHER' })] },
  ]) {
    assert.equal(parseIncident(incident(bad)), null, JSON.stringify(bad));
  }
});

test('counts cover affected devices only and count a rejoining device once', () => {
  const i = incident();
  assert.equal(affectedSummary(i), '2 devices');
  assert.equal(heldSummary(i), 'Marked for 2 devices');
  assert.equal(orderedMembers(i)[0].role, 'ROOT');
  const left = member(1, { leftAt: at, reason: 'recovered' });
  assert.equal(affectedSummary(incident({ members: [left] })), '0 devices');
  assert.equal(affectedSummary(incident({ state: 'RESOLVED', members: [left, member(1, { alertId: id(9), leftAt: at })] })), '1 device');
  assert.equal(heldSummary(incident({ members: [member(1, { suppressed: false })] })), 'None');
});

test('sensor incidents report unmonitored devices', () => {
  assert.equal(affectedSummary(sensor), '4 devices not monitored');
  assert.equal(heldSummary(sensor), 'None');
  assert.equal(rootLabel(sensor), 'Sensor');
  assert.match(causeExplanation(sensor), /unknown/);
});

test('confidence and notification wording', () => {
  assert.equal(confidenceLabel('INCONCLUSIVE'), 'Inconclusive');
  assert.equal(rootLabel(incident({ cause: 'INCONCLUSIVE' })), 'Possible root device');
  assert.equal(memberNotification(member(1)), 'Held');
  assert.equal(memberNotification(member(1, { suppressed: false })), 'Not held');
  assert.equal(memberNotification(member(1, { leftAt: at, reason: 'recovered' })), 'Was held');
  assert.equal(memberNotification(member(1, { leftAt: at, reason: 'no longer explained by this cause' })), 'Released');
});

test('reads use the tenant path and failures stay failures', async () => {
  let seen;
  const ok = await loadIncidents(id(7), signal, async (url) => { seen = url; return reply([incident()])(); });
  assert.equal(seen, `/api/v1/tenants/${id(7)}/incidents`);
  assert.equal(ok.value.length, 1);
  assert.equal((await loadIncidents(id(7), signal, reply({}, 500))).kind, 'unavailable');
  assert.equal((await loadIncidents(id(7), signal, reply({}, 401))).kind, 'unauthorized');
  assert.equal((await loadIncidents(id(7), signal, reply([{}]))).kind, 'invalid');
  assert.equal((await loadIncidents('../x', signal, reply([]))).kind, 'invalid');
  assert.equal((await loadIncident(id(7), id(1), signal, reply(incident()))).ok, true);
  assert.equal((await loadIncident(id(7), id(2), signal, reply(incident()))).kind, 'invalid');
  assert.equal((await loadIncident(id(7), id(1), signal, reply({}, 404))).kind, 'not-found');
});
