// CONTROLLED FIXTURE for browser behaviour tests only. Not live product telemetry.
// Sensor recurring assignments shaped exactly like Core b9ebf393 RecurringScheduleDtos.AssignmentsResponse /
// AssignmentItem / SnmpParamsDto / IcmpParamsDto and ApiExceptionHandler error bodies.
// Sensor inventory + execution-admission mirror Codex 62e93ac SensorInventoryController /
// RecurringExecutionAdmissionController (executionAdmissionAuthorized always false).
// Management-endpoint GETs mirror EntityManagementEndpointController / ManagementEndpointResponse
// (addressType, address, state, primary, source — no secrets). BrowserApiPaths at 62e93ac still does
// not allowlist management-endpoints; fixture sessions exercise happy path; ma-endpoint-404 simulates live 404.
// Modes: ma-conflict (first PUT loses a generation race), ma-403 (PUT target not the management address),
// ma-scope (PUT entity outside the Sensor's scope), ma-404 (routes concealed as 404 RESOURCE_NOT_FOUND),
// ma-endpoint-404 (management-endpoints concealed as 404; recurring assignments still work),
// ma-endpoint-missing (entity has no ACTIVE primary; /primary → 404).
(function () {
  const P1 = '018f0e0a-0000-7000-8000-0000000000f1';
  const P2 = '018f0e0a-0000-7000-8000-0000000000f2';
  const UNKNOWN_ENTITY = '018f0e0a-0000-7000-8000-0000000000e9';
  const SUBJECT = '018f0e0a-0000-7000-8000-0000000000aa';
  const EP = {
    '192.0.2.10': '018f0e0a-0000-7000-8000-0000000000d1',
    '192.0.2.11': '018f0e0a-0000-7000-8000-0000000000d2',
    '192.0.2.12': '018f0e0a-0000-7000-8000-0000000000d3',
    '192.0.2.99': '018f0e0a-0000-7000-8000-0000000000d9',
  };
  const checksum = (gen) => (gen === 0 ? null : `f1c7${String(gen).padStart(60, '0')}`);
  const err = (json, code, message, status) => json({ code, message, correlationId: `fixture-${code.toLowerCase()}`, timestamp: '2026-12-07T08:00:00Z' }, status);

  let state = null;
  const init = (ctx) => {
    if (state) return state;
    const { E, now, T } = ctx;
    // The orphan entity exists for Core but is not visible to this user, so its name cannot be resolved.
    const managementAddress = { [E[0]]: '192.0.2.10', [E[1]]: '192.0.2.11', [E[2]]: '192.0.2.12', [UNKNOWN_ENTITY]: '192.0.2.99' };
    const endpointDto = (entityId, address, primary = true, endpointState = 'ACTIVE') => ({
      endpointId: EP[address],
      tenantId: T,
      entityId,
      addressType: 'IPV4',
      address,
      state: endpointState,
      source: 'MANUAL',
      primary: primary && endpointState === 'ACTIVE',
      createdBy: SUBJECT,
      createdAt: now,
      updatedBy: SUBJECT,
      updatedAt: now,
    });
    const endpointsByEntity = {
      [E[0]]: [endpointDto(E[0], '192.0.2.10')],
      [E[1]]: [endpointDto(E[1], '192.0.2.11')],
      [E[2]]: [endpointDto(E[2], '192.0.2.12')],
      [UNKNOWN_ENTITY]: [endpointDto(UNKNOWN_ENTITY, '192.0.2.99')],
    };
    const icmp = (assignmentId, entityId, target) => ({
      assignmentId, entityId, monitorDefinitionId: 'fixture-icmp-liveness', schedulingClass: 'LIVENESS', executionClass: 'NETWORK_POLL',
      cadenceMs: 60000, freshnessMs: 180000, phaseVersion: 1, executionTimeoutMs: 5000, credentialProfileRef: '', protocol: 'ICMP',
      snmp: null, assignedBy: SUBJECT, assignedAt: now, icmp: { target, ipVersion: 4, samples: 3, timeoutMs: 1000 },
    });
    const snmpRow = {
      assignmentId: 'fixture-snmp-1', entityId: E[1], monitorDefinitionId: 'fixture-snmp-sysuptime', schedulingClass: 'OPERATIONAL_DETAIL',
      executionClass: 'NETWORK_POLL', cadenceMs: 300000, freshnessMs: 900000, phaseVersion: 1, executionTimeoutMs: 30000,
      credentialProfileRef: P1, protocol: 'SNMP',
      snmp: { target: '192.0.2.11', port: 161, version: '3', operation: 'GET', oids: ['1.3.6.1.2.1.1.3.0'], timeoutMs: 2000,
        limits: { maxOids: 128, maxWalkEntries: 1000, maxBulkRepetitions: 10, maxResults: 1000, maxResultBytes: 65536 } },
      assignedBy: SUBJECT, assignedAt: now, icmp: null,
    };
    state = {
      managementAddress,
      endpointsByEntity,
      endpointGets: [],
      icmp,
      sensors: {
        'fixture-sensor-1': { desiredGeneration: 3, appliedGeneration: 2, appliedAt: '2026-12-07T07:30:00Z',
          assignments: [icmp('fixture-icmp-1', E[0], '192.0.2.10'), snmpRow, icmp('fixture-icmp-orphan', UNKNOWN_ENTITY, '192.0.2.99')] },
        'fixture-sensor-2': { desiredGeneration: 0, appliedGeneration: 0, appliedAt: null, assignments: [] },
      },
      puts: [],
      conflictSent: false,
    };
    return state;
  };

  const response = (sensorId, s) => ({
    sensorId,
    desiredGeneration: s.desiredGeneration,
    desiredChecksum: checksum(s.desiredGeneration),
    appliedGeneration: s.appliedGeneration,
    appliedChecksum: checksum(s.appliedGeneration),
    appliedAt: s.appliedAt,
    assignments: s.assignments,
  });

  const toItem = (item, now) => {
    const isIcmp = item.protocol === 'ICMP';
    return {
      assignmentId: item.assignmentId.trim(), entityId: item.entityId.toLowerCase(), monitorDefinitionId: item.monitorDefinitionId.trim(),
      schedulingClass: item.schedulingClass, executionClass: item.executionClass, cadenceMs: item.cadenceMs, freshnessMs: item.freshnessMs,
      phaseVersion: item.phaseVersion, executionTimeoutMs: item.executionTimeoutMs, credentialProfileRef: isIcmp ? '' : item.credentialProfileRef,
      protocol: item.protocol, snmp: isIcmp ? null : item.snmp, assignedBy: SUBJECT, assignedAt: now, icmp: isIcmp ? item.icmp : null,
    };
  };

  const profiles = (T, now) => [
    { profileId: P1, tenantId: T, type: 'SNMP', displayName: 'Core SNMPv3 (fixture)', status: 'ACTIVE', revision: 1, allowedSensorIds: ['fixture-sensor-1'],
      nonsecretParameters: { version: '3', legacyAcknowledged: false, username: 'fixture-ops', securityLevel: 'AUTH_PRIV', authProtocol: 'SHA256', privacyProtocol: 'AES', contextName: null }, createdBy: null, updatedAt: now },
    { profileId: P2, tenantId: T, type: 'SNMP', displayName: 'Old branch v2c (fixture)', status: 'REVOKED', revision: 2, allowedSensorIds: ['fixture-sensor-2'],
      nonsecretParameters: { version: '2c', legacyAcknowledged: true, username: null, securityLevel: null, authProtocol: null, privacyProtocol: null, contextName: null }, createdBy: null, updatedAt: now },
  ];

  (globalThis.__fixtureExtraRoutes ||= []).push((url, reqInit, ctx) => {
    const { T, json, calls, mode, now } = ctx;
    const p = url.pathname;
    const method = (reqInit && reqInit.method) || 'GET';
    if (p === `/api/v1/tenants/${T}/credential-profiles` && method === 'GET') {
      const offset = Number(url.searchParams.get('offset'));
      return json(profiles(T, now).slice(offset, offset + Number(url.searchParams.get('limit'))));
    }
    if (p === `/api/v1/tenants/${T}/sensors` && method === 'GET') {
      const s = init(ctx);
      calls.recurring = s;
      const page = Number(url.searchParams.get('page') || '1');
      const limit = Number(url.searchParams.get('limit') || '50');
      const siteId = '018f0e0a-0000-7000-8000-0000000000b1';
      const items = Object.keys(s.sensors).map((sensorId, index) => ({
        sensorId,
        tenantId: T,
        siteId: index === 0 ? siteId : null,
        role: index === 0 ? 'NETWORK' : 'INFRASTRUCTURE',
        status: 'ACTIVE',
        capabilityState: 'NOT_REPORTED',
        roleCapabilities: index === 0
          ? ['DISCOVERY', 'FLOW', 'GNMI', 'ICMP', 'NETCONF', 'REST', 'SNMP', 'SNMP_TRAP', 'SSH', 'SYSLOG']
          : ['AGENT_INGRESS', 'DATABASE', 'INFRA', 'KUBERNETES', 'OTEL', 'REDFISH', 'REST', 'SSH', 'VMWARE', 'WINRM'],
        executionCapabilityVerified: false,
      }));
      if (mode === 'ma-sensors-404') return err(json, 'RESOURCE_NOT_FOUND', 'Resource not found', 404);
      if (mode === 'ma-sensors-empty') {
        return json({ items: [], page, limit, total: 0, hasMore: false });
      }
      return json({ items, page, limit, total: items.length, hasMore: false });
    }
    const sensorDetail = new RegExp(`^/api/v1/tenants/${T}/sensors/([^/]+)$`).exec(p);
    if (sensorDetail) {
      const s = init(ctx);
      calls.recurring = s;
      if (method !== 'GET') return err(json, 'METHOD_NOT_ALLOWED', 'HTTP method is not supported for this resource', 405);
      const sensorId = decodeURIComponent(sensorDetail[1]);
      if (!s.sensors[sensorId]) return err(json, 'SENSOR_NOT_FOUND', 'Sensor not found', 404);
      const index = Object.keys(s.sensors).indexOf(sensorId);
      return json({
        sensorId,
        tenantId: T,
        siteId: index === 0 ? '018f0e0a-0000-7000-8000-0000000000b1' : null,
        role: index === 0 ? 'NETWORK' : 'INFRASTRUCTURE',
        status: 'ACTIVE',
        capabilityState: 'NOT_REPORTED',
        roleCapabilities: index === 0
          ? ['DISCOVERY', 'FLOW', 'GNMI', 'ICMP', 'NETCONF', 'REST', 'SNMP', 'SNMP_TRAP', 'SSH', 'SYSLOG']
          : ['AGENT_INGRESS', 'DATABASE', 'INFRA', 'KUBERNETES', 'OTEL', 'REDFISH', 'REST', 'SSH', 'VMWARE', 'WINRM'],
        executionCapabilityVerified: false,
      });
    }
    const admission = new RegExp(`^/api/v1/tenants/${T}/sensors/([^/]+)/recurring-assignments/execution-admission$`).exec(p);
    if (admission) {
      const s = init(ctx);
      calls.recurring = s;
      if (method !== 'GET') return err(json, 'METHOD_NOT_ALLOWED', 'HTTP method is not supported for this resource', 405);
      const sensorId = decodeURIComponent(admission[1]);
      if (!s.sensors[sensorId]) return err(json, 'SENSOR_NOT_FOUND', 'Sensor not found', 404);
      return json({
        state: 'CORE_LEASE_REQUIRED',
        provider: 'POSTGRESQL',
        observedAt: '2026-12-08T06:50:28.740716Z',
        unexpiredLeaseRecords: 0,
        unresolvedPriorExecutionCustody: 0,
        heldLeaseRecords: [],
        heldLeaseRecordsTruncated: false,
        executionOutcome: 'NOT_ESTABLISHED_BY_LEASE_RECORDS',
        executionAdmissionAuthorized: false,
      });
    }
    const ep = new RegExp(`^/api/v1/tenants/${T}/entities/([^/]+)/management-endpoints(/primary)?$`).exec(p);
    if (ep) {
      const s = init(ctx);
      calls.recurring = s;
      const entityId = decodeURIComponent(ep[1]).toLowerCase();
      s.endpointGets.push({ entityId, primary: Boolean(ep[2]), method });
      if (method !== 'GET') return err(json, 'METHOD_NOT_ALLOWED', 'HTTP method is not supported for this resource', 405);
      if (mode === 'ma-endpoint-404') return err(json, 'RESOURCE_NOT_FOUND', 'Resource not found', 404);
      if (mode === 'ma-endpoint-missing') {
        if (ep[2]) return new Response(null, { status: 404 });
        return json([]);
      }
      const list = s.endpointsByEntity[entityId] || [];
      if (ep[2]) {
        const primary = list.find((item) => item.primary && item.state === 'ACTIVE');
        if (!primary) return new Response(null, { status: 404 });
        return json(primary);
      }
      return json(list);
    }
    const m = new RegExp(`^/api/v1/tenants/${T}/sensors/([^/]+)/recurring-assignments$`).exec(p);
    if (!m) return null;
    const s = init(ctx);
    calls.recurring = s;
    if (mode === 'ma-404') return err(json, 'RESOURCE_NOT_FOUND', 'Resource not found', 404);
    const sensorId = decodeURIComponent(m[1]);
    const sensor = s.sensors[sensorId];
    if (!sensor) return err(json, 'SENSOR_NOT_FOUND', 'Sensor not found', 404);
    if (method === 'GET') return json(response(sensorId, sensor));
    if (method !== 'PUT') return err(json, 'METHOD_NOT_ALLOWED', 'HTTP method is not supported for this resource', 405);
    const body = JSON.parse(reqInit.body);
    s.puts.push({ sensorId, body, xsrf: reqInit.headers ? reqInit.headers['X-XSRF-TOKEN'] ?? null : null });
    if (mode === 'ma-conflict' && !s.conflictSent) {
      s.conflictSent = true;
      sensor.assignments = [...sensor.assignments, s.icmp('fixture-icmp-other', ctx.E[2], '192.0.2.12')];
      sensor.desiredGeneration += 1;
    }
    if (body.expectedGeneration !== sensor.desiredGeneration) {
      return err(json, 'RECURRING_SCHEDULE_SENSOR_GENERATION_CONFLICT', 'Sensor recurring schedule generation conflict', 409);
    }
    for (const item of body.assignments) {
      if (mode === 'ma-scope' && item.entityId === ctx.E[2]) {
        return err(json, 'ERR_ENTITY_SCOPE_UNAUTHORIZED', `Entity is not authorized for this Sensor: ${item.entityId}`, 403);
      }
      const target = item.protocol === 'ICMP' ? item.icmp.target : item.snmp.target;
      if (mode === 'ma-403' || s.managementAddress[item.entityId] !== target) {
        return err(json, 'ERR_RECURRING_TARGET_UNAUTHORIZED', 'Target differs from canonical management endpoint', 403);
      }
    }
    sensor.assignments = body.assignments.map((item) => toItem(item, now));
    sensor.desiredGeneration += 1;
    return json(response(sensorId, sensor));
  });
})();
