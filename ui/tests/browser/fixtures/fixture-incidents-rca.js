// CONTROLLED FIXTURE for browser behaviour tests only. Not live product telemetry.
// Incident lifecycle, RCA, topology and service-impact routes shaped like Core at ag-oi/02bc1bd5
// (IncidentAndRcaController, TopologyDependencyController, ApiExceptionHandler).
// Modes: incidents-404 (routes concealed), stale (every write 409 STALE_VERSION after another
// change), recovery (resolve without override 409 RECOVERY_NOT_QUALIFIED), reopen-expired,
// ifr-pin-lost (POST flight-recorder:pin commits durable FLIGHT_RECORDER_PINNED then loses response).
(function () {
  const I = ['018f0e0a-0000-7000-8000-00000000a001', '018f0e0a-0000-7000-8000-00000000a002', '018f0e0a-0000-7000-8000-00000000a003', '018f0e0a-0000-7000-8000-00000000a004'];
  const RCA = '018f0e0a-0000-7000-8000-00000000b001';
  const RCA_2 = '018f0e0a-0000-7000-8000-00000000b002';
  const SERVICE = '018f0e0a-0000-7000-8000-00000000d001';
  const SERVICE_2 = '018f0e0a-0000-7000-8000-00000000d002';
  const ALERT = (n) => '018f0e0a-0000-7000-8000-0000000000c' + n;
  const store = (globalThis.__incidentFixture = {
    actions: [], creates: [], feedback: [], evaluations: 0, reruns: 0, correlations: 0, unknownFields: [],
    flightRecorderPins: 0, flightRecorderPinLost: 0,
  });
  let state = null;
  let seqNo = 100;
  let idNo = 0;
  const newId = (prefix) => `018f0e0a-0000-7000-8000-${prefix}${String(++idNo).padStart(12 - prefix.length, '0')}`;
  const WINDOW = '018f0e0a-0000-7000-8000-00000000e001';

  const FIELDS = {
    acknowledge: ['expectedVersion', 'reason'],
    assign: ['expectedVersion', 'assigneeRef', 'reason'],
    priority: ['expectedVersion', 'priority', 'reason'],
    note: ['expectedVersion', 'note'],
    'link-alert': ['expectedVersion', 'alertId', 'reason'],
    'unlink-alert': ['expectedVersion', 'alertId', 'reason'],
    resolve: ['expectedVersion', 'reason', 'manualOverride', 'evidenceRefs'],
    close: ['expectedVersion', 'reason'],
    reopen: ['expectedVersion', 'reason'],
    merge: ['expectedVersion', 'sourceIncidentIds', 'reason'],
    split: ['expectedVersion', 'alertIds', 'newTitle', 'reason'],
  };

  function seed(T, E, now) {
    const incident = (i, o) => ({
      incidentId: I[i], tenantId: T, correlationKey: `root:${E[1]}`, title: '', state: 'OPEN', priority: 'P2', ownerRef: null,
      rootScope: { rootEntityId: E[1], alertCount: 1 }, rcaStatus: 'PENDING', itsmSyncState: 'NOT_CONFIGURED',
      openedAt: '2026-12-07T07:30:00Z', resolvedAt: null, closedAt: null, reopenOf: null, version: 1,
      createdAt: '2026-12-07T07:30:00Z', updatedAt: now, ...o,
    });
    const incidents = [
      incident(0, { title: 'Core router unreachable (fixture)', priority: 'P1', rootScope: { rootEntityId: E[1], alertCount: 2 }, rcaStatus: 'INCONCLUSIVE', version: 3 }),
      incident(1, { title: 'Branch WAN latency (fixture)', state: 'ACKNOWLEDGED', ownerRef: 'noc-a', rootScope: { rootEntityId: E[0], alertCount: 1 }, version: 2 }),
      incident(2, { title: 'App host CPU saturation (fixture)', state: 'RESOLVED', priority: 'P3', rootScope: { rootEntityId: E[2], alertCount: 1 }, resolvedAt: '2026-12-07T07:50:00Z', version: 4 }),
      incident(3, { title: 'Old printer offline (fixture)', state: 'CLOSED', priority: 'P4', rootScope: { rootEntityId: E[2], alertCount: 0 }, resolvedAt: '2026-11-20T07:50:00Z', closedAt: '2026-11-20T08:00:00Z', version: 5 }),
    ];
    const event = (incidentId, seq, type, o = {}) => ({
      eventId: newId('0000ee'), tenantId: T, incidentId, seq, type, actor: 'system', reason: null, detail: {}, occurredAt: '2026-12-07T07:30:00Z', ...o,
    });
    const events = {
      [I[0]]: [
        event(I[0], 1, 'CREATED', { detail: { correlationKey: `root:${E[1]}` } }),
        event(I[0], 2, 'ALERT_LINKED', { actor: 'noc-a', reason: 'same root device', detail: { alertId: ALERT(1) }, occurredAt: '2026-12-07T07:35:00Z' }),
        event(I[0], 3, 'ALERT_LINKED', { actor: 'noc-a', reason: 'same root device', detail: { alertId: ALERT(3) }, occurredAt: '2026-12-07T07:36:00Z' }),
      ],
      [I[1]]: [event(I[1], 1, 'CREATED'), event(I[1], 2, 'ACKNOWLEDGED', { actor: 'noc-a' })],
      [I[2]]: [event(I[2], 1, 'CREATED'), event(I[2], 2, 'RESOLVED', { actor: 'noc-b', reason: 'load returned to normal' })],
      [I[3]]: [event(I[3], 1, 'CREATED'), event(I[3], 2, 'CLOSED', { actor: 'noc-b', reason: 'device retired' })],
    };
    const service = (o) => ({ serviceId: SERVICE, name: 'Payments (fixture)', criticality: 'HIGH', redundancyStatus: 'COMPONENT_FAILURE_REDUNDANCY_HEALTHY', semanticState: 'REDUNDANCY_LOST', healthyMembers: 1, unevaluatedMembers: 0, requiredMinHealthy: 1, restorationVerified: false, impactedEntityIds: [E[1]], ...o });
    const revision = (rcaId, no, o) => ({
      rcaId, tenantId: T, revisionNo: no, outcome: 'INCONCLUSIVE', likelyCause: null, confidence: 'LOW', hypotheses: [],
      supportingRefs: [], contradictingRefs: [], missingRefs: [], impactedServiceRefs: [],
      engineVersion: 'rca-engine-1 (fixture)', ruleSetVersion: 'rca-rules-1', evidenceSetHash: 'AAEC', createdAt: '2026-12-07T07:40:00Z', ...o,
    });
    const hypothesis = (o) => ({
      hypothesisId: newId('0000aa'), incidentId: I[0], candidateEntityId: E[1], causalRole: 'MONITORING_FAILURE', status: 'INCONCLUSIVE', confidence: 'LOW',
      supportingEvidenceRefs: [null], contradictingEvidenceRefs: [], missingExpectedEvidence: [`collector:${E[1]}:STALE`],
      expectedEffects: [E[0]], ruleSetVersion: 'rca-rules-1', evaluatedAt: '2026-12-07T07:40:00Z', ...o,
    });
    const rcas = {
      [I[0]]: {
        investigation: { rcaId: RCA, tenantId: T, incidentId: I[0], state: 'INCONCLUSIVE', currentRevisionNo: 1, version: 1, createdAt: '2026-12-07T07:40:00Z', updatedAt: '2026-12-07T07:40:00Z' },
        revisions: [revision(RCA, 1, {
          hypotheses: [hypothesis(), hypothesis({ causalRole: 'SYMPTOM', candidateEntityId: E[0], missingExpectedEvidence: [] })],
          supportingRefs: [null, 'fixture://evidence/1'],
          contradictingRefs: ['counterfactual:healthy_downstream_members:2'],
          missingRefs: [`collector:${E[1]}:STALE`],
          impactedServiceRefs: [service()],
        })],
      },
    };
    // Evaluating incident 2 concludes with HIGH confidence while a collector gap is still listed as missing.
    const evaluation = (incidentId) => revision(RCA_2, 1, {
      outcome: 'CONCLUDED', confidence: 'HIGH',
      likelyCause: {
        entityId: E[0],
        causalRole: 'PRIMARY_CAUSE',
        summary: 'WAN uplink degradation on edge-sw-1 (fixture)',
        advisorySimilarIncidents: [{
          incidentId: I[2],
          state: 'RESOLVED',
          rcaStatus: 'CONCLUDED',
          matchedEntityCount: 1,
          advisoryOnly: true,
          causalAuthority: false,
        }],
      },
      hypotheses: [hypothesis({ incidentId, candidateEntityId: E[0], causalRole: 'PRIMARY_CAUSE', status: 'ACCEPTED', confidence: 'HIGH', supportingEvidenceRefs: ['fixture://evidence/2'], missingExpectedEvidence: [`collector:${E[2]}:TELEMETRY_GAP`] })],
      supportingRefs: ['fixture://evidence/2'], contradictingRefs: [], missingRefs: [`collector:${E[2]}:TELEMETRY_GAP`],
      impactedServiceRefs: [service({ serviceId: SERVICE_2, name: 'Branch VPN (fixture)', criticality: 'MEDIUM', redundancyStatus: 'SERVICE_IMPACT', semanticState: 'SLA_DEGRADED', healthyMembers: 0, requiredMinHealthy: 1, impactedEntityIds: [E[0]] })],
      createdAt: '2026-12-07T08:00:00Z',
    });
    const edge = (n, src, dst, relationship, o = {}) => ({
      edgeId: `018f0e0a-0000-7000-8000-00000000f00${n}`, tenantId: T, srcEntityId: src, dstEntityId: dst, relationship, provenance: 'DISCOVERED', confidence: 'HIGH',
      observedAt: '2026-12-07T07:55:00Z', freshnessTtlSeconds: 3600, active: true, version: 1, createdAt: '2026-12-07T07:00:00Z', updatedAt: '2026-12-07T07:55:00Z', ...o,
    });
    const edges = [edge(1, E[2], E[1], 'DEPENDS_ON'), edge(2, E[1], E[0], 'UPSTREAM_OF', { provenance: 'MANUAL', confidence: 'MEDIUM' })];
    const serviceImpacts = { [SERVICE]: [service(), service({ serviceId: SERVICE_2, name: 'Branch VPN (fixture)', criticality: 'MEDIUM', redundancyStatus: 'COMPONENT_FAILURE_REDUNDANCY_DEGRADED', semanticState: 'SLA_DEGRADED', healthyMembers: 1, requiredMinHealthy: 2 })] };
    return { incidents, events, rcas, evaluation, edges, serviceImpacts };
  }

  const headerOf = (init, name) => {
    const headers = (init && init.headers) || {};
    for (const key of Object.keys(headers)) if (key.toLowerCase() === name.toLowerCase()) return headers[key];
    return null;
  };
  const err = (json, code, status) => json({ code, message: `fixture ${code}`, correlationId: 'fixture-corr-' + code.toLowerCase(), timestamp: '2026-12-07T08:00:00Z' }, status);
  const withEtag = (body, etag, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json', etag: `"${etag}"` } });

  (globalThis.__fixtureExtraRoutes ||= []).push(async (url, init, ctx) => {
    const { T, E, json, mode, now } = ctx;
    const TR = `/api/v1/tenants/${T}`;
    const p = url.pathname;
    const method = (init && init.method) || 'GET';
    const owned = p === `${TR}/incidents` || p.startsWith(`${TR}/incidents/`) || p.startsWith(`${TR}/incidents:`) || p.startsWith(`${TR}/rca/`)
      || p.startsWith(`${TR}/query/topology:graph`) || p.startsWith(`${TR}/services/`) || p.startsWith(`${TR}/topology/`);
    if (!owned) return null;
    if (mode === 'incidents-404') return err(json, 'RESOURCE_NOT_FOUND', 404);
    if (!state) state = seed(T, E, now);
    const S = state;
    const find = (id) => S.incidents.find((x) => x.incidentId === id);
    const addEvent = (inc, type, o = {}) => {
      const list = (S.events[inc.incidentId] ||= []);
      list.push({ eventId: newId('0000ee'), tenantId: T, incidentId: inc.incidentId, seq: list.length + 1, type, actor: 'fixture-user', reason: null, detail: {}, occurredAt: now, ...o });
      seqNo += 1;
    };

    const flightRecorder = /^\/api\/v1\/tenants\/[^/]+\/incidents\/([0-9a-f-]{36})\/flight-recorder(:pin)?$/.exec(p);
    if (flightRecorder) {
      const inc = find(flightRecorder[1]);
      if (!inc) return err(json, 'INCIDENT_NOT_FOUND', 404);
      const bundleOf = (triggerType, requestedBy) => ({
        evidenceWindowId: WINDOW,
        tenantId: T,
        incidentId: inc.incidentId,
        triggerType,
        requestedBy,
        windowStart: '2026-12-10T05:00:00Z',
        windowEnd: '2026-12-10T05:15:00Z',
        state: 'PARTIAL',
        completenessScore: 40,
        missingSources: ['PACKET_EVIDENCE'],
        timeline: [{
          occurredAt: '2026-12-10T05:01:00Z',
          stream: 'ALERT',
          sourceRef: 'alert:1',
          summary: 'Alert opened (fixture)',
          provenance: 'CORE',
          quality: 'OBSERVED',
        }],
        capturedAt: now,
      });
      const pinnedEvents = () => (S.events[inc.incidentId] || [])
        .filter((ev) => ev.type === 'FLIGHT_RECORDER_PINNED')
        .map((ev) => {
          const detail = { ...(ev.detail || {}) };
          delete detail.snapshot;
          return { ...ev, detail };
        });
      if (flightRecorder[2] === ':pin' && method === 'POST') {
        store.flightRecorderPins += 1;
        const eventId = newId('0000fe');
        const list = (S.events[inc.incidentId] ||= []);
        const pinned = {
          eventId,
          tenantId: T,
          incidentId: inc.incidentId,
          seq: list.length + 1,
          type: 'FLIGHT_RECORDER_PINNED',
          actor: 'fixture-user',
          reason: `Pinned flight recorder window ${WINDOW}`,
          detail: {
            evidenceWindowId: WINDOW,
            manifestHash: 'a'.repeat(64),
            snapshotBytes: 128,
            state: 'PARTIAL',
            completenessScore: 40,
            missingSources: ['PACKET_EVIDENCE'],
            windowStart: '2026-12-10T05:00:00Z',
            windowEnd: '2026-12-10T05:15:00Z',
            timelineCount: 1,
            telemetryEntityCount: 0,
          },
          occurredAt: now,
        };
        list.push(pinned);
        // Commit-then-lost-response: durable pin exists; browser never receives 201 (matches Core txn-before-response risk).
        if (mode === 'ifr-pin-lost') {
          store.flightRecorderPinLost += 1;
          throw new Error('fixture IFR pin response lost after durable commit');
        }
        return json({
          evidenceWindowId: WINDOW,
          eventId,
          manifestHash: 'a'.repeat(64),
          state: 'PARTIAL',
          completenessScore: 40,
          missingSources: ['PACKET_EVIDENCE'],
          bundle: bundleOf('PINNED', 'fixture-user'),
        }, 201);
      }
      if (!flightRecorder[2] && method === 'GET') {
        return json({
          bundle: bundleOf('ON_DEMAND', 'fixture-user'),
          pinnedManifests: pinnedEvents(),
        });
      }
      return err(json, 'RESOURCE_NOT_FOUND', 404);
    }

    if (p === `${TR}/incidents` && method === 'GET') {
      const st = url.searchParams.get('state');
      const pr = url.searchParams.get('priority');
      const ow = url.searchParams.get('owner');
      const limit = Number(url.searchParams.get('limit') || 50);
      const pg = Number(url.searchParams.get('page') || 1);
      const rows = S.incidents.filter((x) => (!st || x.state === st) && (!pr || x.priority === pr) && (!ow || x.ownerRef === ow));
      return json(rows.slice((pg - 1) * limit, pg * limit));
    }
    if (p === `${TR}/incidents` && method === 'POST') {
      const body = JSON.parse(init.body);
      store.creates.push(body);
      const created = { ...S.incidents[1], incidentId: newId('0000a1'), title: body.title, priority: body.priority, state: 'OPEN', ownerRef: null, rootScope: { rootEntityId: null, alertCount: (body.linkedAlertIds || []).length }, rcaStatus: 'PENDING', resolvedAt: null, closedAt: null, version: 1, correlationKey: 'manual:fixture' };
      S.incidents.unshift(created);
      S.events[created.incidentId] = [];
      addEvent(created, 'CREATED', { reason: body.reason });
      return withEtag(created, 1, 201);
    }
    if (p === `${TR}/incidents:correlate` && method === 'POST') {
      store.correlations += 1;
      return json([S.incidents[0]]);
    }
    const detail = /^\/api\/v1\/tenants\/[^/]+\/incidents\/([0-9a-f-]{36})(\/events|\/rca|\/rca:evaluate)?$/.exec(p);
    if (detail && method === 'GET') {
      const inc = find(detail[1]);
      if (!inc) return err(json, 'INCIDENT_NOT_FOUND', 404);
      if (!detail[2]) return withEtag(inc, inc.version);
      if (detail[2] === '/events') return json(S.events[inc.incidentId] || []);
      const rca = S.rcas[inc.incidentId];
      return rca ? json(rca) : err(json, 'RCA_NOT_FOUND', 404);
    }
    if (detail && detail[2] === '/rca:evaluate' && method === 'POST') {
      const inc = find(detail[1]);
      if (!inc) return err(json, 'INCIDENT_NOT_FOUND', 404);
      store.evaluations += 1;
      const existing = S.rcas[inc.incidentId];
      if (existing) return json(existing.revisions[existing.revisions.length - 1]);
      const rev = S.evaluation(inc.incidentId);
      S.rcas[inc.incidentId] = {
        investigation: { rcaId: rev.rcaId, tenantId: T, incidentId: inc.incidentId, state: rev.outcome, currentRevisionNo: 1, version: 1, createdAt: now, updatedAt: now },
        revisions: [rev],
      };
      inc.rcaStatus = rev.outcome;
      inc.version += 1;
      return json(rev);
    }
    const action = /^\/api\/v1\/tenants\/[^/]+\/incidents\/([0-9a-f-]{36}):([a-z-]+)$/.exec(p);
    if (action && method === 'POST') {
      const inc = find(action[1]);
      const name = action[2];
      if (!inc) return err(json, 'INCIDENT_NOT_FOUND', 404);
      if (!FIELDS[name]) return err(json, 'RESOURCE_NOT_FOUND', 404);
      const body = JSON.parse(init.body);
      const ifMatch = headerOf(init, 'If-Match');
      store.actions.push({ action: name, body, ifMatch });
      const extra = Object.keys(body).filter((k) => !FIELDS[name].includes(k));
      if (extra.length) {
        store.unknownFields.push(...extra);
        return err(json, 'VALIDATION_FAILED', 400);
      }
      if (mode === 'stale' && store.actions.length === 1) {
        inc.version += 1;
        inc.ownerRef = 'noc-b';
        return err(json, 'STALE_VERSION', 409);
      }
      if (ifMatch !== `"${inc.version}"` || body.expectedVersion !== inc.version) return err(json, 'STALE_VERSION', 409);
      const bump = () => { inc.version += 1; inc.updatedAt = now; };
      const open = ['OPEN', 'ACKNOWLEDGED', 'INVESTIGATING'].includes(inc.state);
      switch (name) {
        case 'acknowledge':
          if (inc.state !== 'OPEN') return err(json, 'INVALID_TRANSITION', 409);
          inc.state = 'ACKNOWLEDGED'; bump(); addEvent(inc, 'ACKNOWLEDGED', { reason: body.reason }); break;
        case 'assign':
          inc.ownerRef = body.assigneeRef; bump(); addEvent(inc, 'ASSIGNED', { reason: body.reason, detail: { assigneeRef: body.assigneeRef } }); break;
        case 'priority':
          inc.priority = body.priority; bump(); addEvent(inc, 'PRIORITY_CHANGED', { reason: body.reason }); break;
        case 'note':
          bump(); addEvent(inc, 'NOTE', { reason: body.note }); break;
        case 'link-alert':
          addEvent(inc, 'ALERT_LINKED', { reason: body.reason, detail: { alertId: body.alertId } }); break;
        case 'unlink-alert':
          addEvent(inc, 'ALERT_UNLINKED', { reason: body.reason, detail: { alertId: body.alertId } }); break;
        case 'resolve':
          if (!open) return err(json, 'INVALID_TRANSITION', 409);
          if (mode === 'recovery' && body.manualOverride !== true) return err(json, 'RECOVERY_NOT_QUALIFIED', 409);
          inc.state = 'RESOLVED'; inc.resolvedAt = now; bump();
          addEvent(inc, 'RESOLVED', { reason: body.reason, detail: { manualOverride: body.manualOverride === true } }); break;
        case 'close':
          if (inc.state !== 'RESOLVED') return err(json, 'INVALID_TRANSITION', 409);
          inc.state = 'CLOSED'; inc.closedAt = now; bump(); addEvent(inc, 'CLOSED', { reason: body.reason }); break;
        case 'reopen':
          if (inc.state !== 'RESOLVED' && inc.state !== 'CLOSED') return err(json, 'INVALID_TRANSITION', 409);
          if (mode === 'reopen-expired') return err(json, 'REOPEN_WINDOW_EXPIRED', 409);
          inc.state = 'OPEN'; bump(); addEvent(inc, 'REOPENED', { reason: body.reason }); break;
        case 'merge':
          for (const id of body.sourceIncidentIds) {
            const src = find(id);
            if (!src || src === inc || src.state === 'CLOSED') return err(json, 'MERGE_SOURCE_INVALID', 409);
          }
          for (const id of body.sourceIncidentIds) { const src = find(id); src.state = 'CLOSED'; src.closedAt = now; src.version += 1; }
          bump(); addEvent(inc, 'MERGE_RECEIVED', { reason: body.reason }); break;
        case 'split': {
          const created = { ...inc, incidentId: newId('0000a2'), title: body.newTitle || `${inc.title} (split)`, rootScope: { splitFrom: inc.incidentId }, version: 1, state: 'OPEN' };
          S.incidents.push(created);
          S.events[created.incidentId] = [];
          const before = { ...inc };
          bump(); addEvent(inc, 'SPLIT_CREATED', { reason: body.reason });
          return json([before, created]);
        }
        default:
          break;
      }
      return withEtag(inc, inc.version);
    }
    const rcaRoute = /^\/api\/v1\/tenants\/[^/]+\/rca\/([0-9a-f-]{36})(\/revisions(?:\/(\d+)(:feedback)?)?|:rerun)$/.exec(p);
    if (rcaRoute) {
      const entry = Object.values(S.rcas).find((r) => r.investigation.rcaId === rcaRoute[1]);
      if (!entry) return err(json, 'RCA_NOT_FOUND', 404);
      if (rcaRoute[2] === ':rerun' && method === 'POST') {
        store.reruns += 1;
        const last = entry.revisions[entry.revisions.length - 1];
        const next = { ...last, revisionNo: last.revisionNo + 1, contradictingRefs: [], createdAt: now };
        entry.revisions.push(next);
        entry.investigation.currentRevisionNo = next.revisionNo;
        return withEtag(next, next.revisionNo, 202);
      }
      if (rcaRoute[2] === '/revisions' && method === 'GET') return json(entry.revisions);
      const no = Number(rcaRoute[3]);
      const rev = entry.revisions.find((r) => r.revisionNo === no);
      if (!rev) return err(json, 'RCA_NOT_FOUND', 404);
      if (rcaRoute[4] && method === 'POST') {
        const body = JSON.parse(init.body);
        store.feedback.push(body);
        return json({ feedbackId: newId('0000fb'), tenantId: T, rcaId: rcaRoute[1], revisionNo: no, verdict: body.verdict, reasonCode: body.reasonCode, note: body.note, actorId: 'fixture-user', createdAt: now });
      }
      if (!rcaRoute[4] && method === 'GET') return withEtag(rev, rev.revisionNo);
    }
    if (p === `${TR}/query/topology:graph` && method === 'GET') {
      const entityId = url.searchParams.get('entity_id');
      const edges = S.edges.filter((e) => !entityId || e.srcEntityId === entityId || e.dstEntityId === entityId);
      return json({ edges, asOf: now });
    }
    const impact = /^\/api\/v1\/tenants\/[^/]+\/services\/([0-9a-f-]{36})\/impact$/.exec(p);
    if (impact && method === 'GET') return json(S.serviceImpacts[impact[1]] || []);
    return err(json, 'RESOURCE_NOT_FOUND', 404);
  });
})();
