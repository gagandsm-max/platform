import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import {
  REPORT_FORMATS,
  REPORT_TYPES,
  RUN_POLL_MAX_ATTEMPTS,
  parseReportDefinition,
  parseReportRun,
  listReportDefinitions,
  listReportObligations,
  getReportDefinition,
  updateReportDefinition,
  transitionReportObligation,
  startReportRun,
  pollReportRun,
  downloadReportArtifact,
  artifactFilename,
  runWindowIssues,
  formatIssues,
  rruleIssues,
} from '../.test-dist/platform/reporting-client.js';
import {
  REPORT_TYPE_LABELS,
  REPORT_FORMAT_LABELS,
  reportTypeLabel,
  runQualityFacts,
  reportingFailure,
  downloadOutcome,
  runHasArtifact,
} from '../.test-dist/platform/reporting-vm.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const OTHER = '018f0e0a-0000-7000-8000-0000000000b2';
const D1 = '018f0e0a-0000-7000-8000-0000000000d1';
const O1 = '018f0e0a-0000-7000-8000-0000000000f1';
const R1 = '018f0e0a-0000-7000-8000-000000000101';
const NOW = '2026-12-07T08:00:00Z';

const definition = (o = {}) => ({
  reportDefId: D1, tenantId: T, name: 'Weekly availability', type: 'AVAILABILITY', scope: {}, periodSpec: {}, format: 'PDF',
  brandingRef: null, currentVersionNo: 2, version: 2, createdAt: NOW, updatedAt: NOW, ...o,
});
const obligation = (o = {}) => ({
  obligationId: O1, tenantId: T, reportDefId: D1, rrule: 'FREQ=WEEKLY', timezone: 'UTC', recipients: [], delivery: 'ARTIFACT_ONLY',
  state: 'ACTIVE', ownerPrincipal: 'op', version: 3, createdAt: NOW, updatedAt: NOW, ...o,
});
const run = (o = {}) => ({
  runId: R1, tenantId: T, reportDefId: D1, definitionVersionNo: 2, obligationId: null, plannedAt: null, requestedBy: 'op',
  state: 'SUCCEEDED', failureCode: null, quality: { reportType: 'AVAILABILITY' }, artifact: null, version: 1, createdAt: NOW, updatedAt: NOW, ...o,
});

const json = (body, status = 200, headers = {}) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json', ...headers } });
const session = (handler) => {
  const calls = [];
  return { calls, evidenceClass: 'CONTROLLED_FIXTURE', transport: async (path, init) => { calls.push({ path, init }); return handler(path, init, calls.length); } };
};
const sha = (bytes) => createHash('sha256').update(bytes).digest('hex');

test('the UI offers exactly PDF and CSV, and every report type has a customer label', () => {
  assert.deepEqual([...REPORT_FORMATS], ['PDF', 'CSV']);
  assert.deepEqual(Object.keys(REPORT_FORMAT_LABELS).sort(), ['CSV', 'PDF']);
  assert.equal(REPORT_TYPES.length, 8);
  for (const type of REPORT_TYPES) {
    assert.ok(REPORT_TYPE_LABELS[type], type);
    assert.notEqual(REPORT_TYPE_LABELS[type], type, 'label is not the raw code');
  }
  assert.deepEqual(formatIssues('PDF'), []);
  assert.notDeepEqual(formatIssues('XLSX'), []);
  assert.notDeepEqual(formatIssues('HTML'), []);
});

test('definition parser rejects other formats and another tenant; a newer type is shown, not dropped', () => {
  assert.equal(parseReportDefinition(definition(), T).format, 'PDF');
  assert.throws(() => parseReportDefinition(definition({ format: 'XLSX' }), T));
  assert.throws(() => parseReportDefinition(definition({ tenantId: OTHER }), T));
  const newer = parseReportDefinition(definition({ type: 'CAPACITY_FORECAST' }), T);
  assert.equal(reportTypeLabel(newer.type) === 'CAPACITY_FORECAST', false);
});

test('run parser requires a 64-hex artifact checksum and known states', () => {
  const artifact = { artifactId: '018f0e0a-0000-7000-8000-0000000001a1', format: 'PDF', sha256: 'a'.repeat(64), sizeBytes: 10, state: 'AVAILABLE', expiresAt: NOW };
  assert.equal(parseReportRun(run({ artifact }), T).artifact.sha256, 'a'.repeat(64));
  assert.throws(() => parseReportRun(run({ artifact: { ...artifact, sha256: 'abc' } }), T));
  assert.throws(() => parseReportRun(run({ state: 'DONE' }), T));
  assert.throws(() => parseReportRun(run({ tenantId: OTHER }), T));
});

test('definitions page uses the server window; total is not presented as a grand total', async () => {
  const s = session(() => json({ items: [definition()], page: 1, limit: 50, total: 1, hasMore: false }));
  const r = await listReportDefinitions(s, T, { page: 1, limit: 50 });
  assert.equal(r.kind, 'ok');
  assert.equal(r.value.items.length, 1);
  assert.equal(s.calls[0].path, `/api/v1/tenants/${T}/report-definitions?limit=50&page=1`);
});

test('obligation list accepts the bare JSON array the Core returns', async () => {
  const s = session(() => json([obligation()]));
  const r = await listReportObligations(s, T, { page: 1, limit: 50 });
  assert.equal(r.kind, 'ok');
  assert.equal(r.value.items[0].obligationId, O1);
  assert.equal(r.value.mayHaveMore, false);
});

test('an ETag that disagrees with the body version is rejected', async () => {
  const s = session(() => json(definition(), 200, { etag: '"7"' }));
  const r = await getReportDefinition(s, T, D1);
  assert.equal(r.kind, 'invalid-response');
});

test('PATCH sends If-Match with the quoted version, expectedVersion and only changed fields', async () => {
  const s = session(() => json(definition({ name: 'Renamed', version: 3 }), 200, { etag: '"3"' }));
  const r = await updateReportDefinition(s, T, D1, 2, { name: ' Renamed ' });
  assert.equal(r.kind, 'ok');
  const { init } = s.calls[0];
  assert.equal(init.method, 'PATCH');
  assert.equal(init.headers['If-Match'], '"2"');
  assert.deepEqual(JSON.parse(init.body), { expectedVersion: 2, name: 'Renamed' });
  assert.equal((await updateReportDefinition(s, T, D1, 2, {})).kind, 'invalid-input');
});

test('409 STALE_VERSION is stale and its copy says nothing was applied', async () => {
  const s = session(() => json({ code: 'STALE_VERSION', message: 'x', correlationId: 'c', timestamp: NOW }, 409));
  const r = await updateReportDefinition(s, T, D1, 2, { name: 'New' });
  assert.equal(r.kind, 'stale');
  const copy = reportingFailure(r, 'update-definition');
  assert.equal(copy.action, 'reload');
  assert.match(copy.message, /nothing was applied/);
  const t = await transitionReportObligation(s, T, O1, 3, 'cancel');
  assert.equal(t.kind, 'stale');
  assert.equal(s.calls[1].path, `/api/v1/tenants/${T}/report-obligations/${O1}:cancel`);
  assert.equal(s.calls[1].init.headers['If-Match'], '"3"');
});

test('a transition answer in the wrong state is not accepted as success', async () => {
  const s = session(() => json(obligation({ state: 'ACTIVE', version: 4 }), 200, { etag: '"4"' }));
  assert.equal((await transitionReportObligation(s, T, O1, 3, 'pause')).kind, 'invalid-response');
});

test('start run expects 202 and may return an already-terminal run', async () => {
  const s = session(() => json(run({ state: 'PARTIAL', failureCode: 'PARTIAL_EVIDENCE_COVERAGE' }), 202, { etag: '"1"' }));
  const r = await startReportRun(s, T, { definitionId: D1, from: null, to: null });
  assert.equal(r.kind, 'ok');
  assert.equal(r.value.state, 'PARTIAL');
  const other = session(() => json(run(), 200, { etag: '"1"' }));
  assert.equal((await startReportRun(other, T, { definitionId: D1, from: null, to: null })).kind, 'invalid-response');
});

test('run window: to after from and at most 90 days', () => {
  const now = Date.parse(NOW);
  assert.deepEqual(runWindowIssues('2026-12-01T00:00:00Z', '2026-12-07T00:00:00Z', now), []);
  assert.notDeepEqual(runWindowIssues('2026-12-07T00:00:00Z', '2026-12-01T00:00:00Z', now), []);
  assert.notDeepEqual(runWindowIssues('2026-08-01T00:00:00Z', '2026-12-07T00:00:00Z', now), []);
  assert.notDeepEqual(rruleIssues('every monday'), []);
});

const neverWait = async () => true;

test('poll stops at the first terminal state', async () => {
  const states = ['RUNNING', 'SUCCEEDED'];
  const s = session((path, init, n) => json(run({ state: states[n - 1], version: n + 1 }), 200, { etag: `"${n + 1}"` }));
  const r = await pollReportRun(s, T, run({ state: 'QUEUED' }), { signal: new AbortController().signal, wait: neverWait });
  assert.equal(r.kind, 'terminal');
  assert.equal(r.attempts, 2);
  assert.equal(s.calls.length, 2);
});

test('poll does not read at all when the initial run is already terminal', async () => {
  const s = session(() => assert.fail('no read expected'));
  const r = await pollReportRun(s, T, run({ state: 'SUCCEEDED' }), { signal: new AbortController().signal, wait: neverWait });
  assert.equal(r.kind, 'terminal');
  assert.equal(s.calls.length, 0);
});

test('poll is bounded by the cap and the cap cannot be raised above the maximum', async () => {
  const s = session(() => json(run({ state: 'RUNNING' }), 200, { etag: '"1"' }));
  const r = await pollReportRun(s, T, run({ state: 'RUNNING' }), { signal: new AbortController().signal, wait: neverWait, maxAttempts: 5 });
  assert.equal(r.kind, 'cap-reached');
  assert.equal(s.calls.length, 5);
  const s2 = session(() => json(run({ state: 'RUNNING' }), 200, { etag: '"1"' }));
  const r2 = await pollReportRun(s2, T, run({ state: 'RUNNING' }), { signal: new AbortController().signal, wait: neverWait, maxAttempts: 10_000 });
  assert.equal(r2.kind, 'cap-reached');
  assert.equal(s2.calls.length, RUN_POLL_MAX_ATTEMPTS);
});

test('poll stops without another read once aborted', async () => {
  const controller = new AbortController();
  const s = session(() => {
    controller.abort();
    return json(run({ state: 'RUNNING' }), 200, { etag: '"1"' });
  });
  const r = await pollReportRun(s, T, run({ state: 'RUNNING' }), { signal: controller.signal, wait: neverWait });
  assert.equal(r.kind, 'aborted');
  assert.equal(s.calls.length, 1);
});

const artifactResponse = (bytes, headers = {}) => new Response(bytes, {
  status: 200,
  headers: { 'content-type': 'application/pdf', 'cache-control': 'no-store', 'content-disposition': `attachment; filename="amrudai-report-${R1}.pdf"`, ...headers },
});
const PDF = new TextEncoder().encode('%PDF-1.4 fixture');

test('artifact download verifies X-Content-SHA256 and keeps the Content-Disposition filename', async () => {
  const s = session(() => artifactResponse(PDF, { 'x-content-sha256': sha(PDF) }));
  const r = await downloadReportArtifact(s, T, R1, null);
  assert.equal(r.kind, 'ok');
  assert.equal(r.checksum, 'verified');
  assert.equal(r.filename, `amrudai-report-${R1}.pdf`);
  assert.equal(r.noStore, true);
  assert.equal(s.calls[0].path, `/api/v1/tenants/${T}/report-runs/${R1}/artifact`);
  assert.equal(s.calls[0].init.method, 'GET');
  assert.match(downloadOutcome(r).message, /checksum matches/);
});

test('a checksum mismatch returns no bytes and says the file was not saved', async () => {
  const s = session(() => artifactResponse(PDF, { 'x-content-sha256': '0'.repeat(64) }));
  const r = await downloadReportArtifact(s, T, R1, null);
  assert.equal(r.kind, 'checksum-mismatch');
  assert.equal('bytes' in r, false);
  assert.match(downloadOutcome(r).message, /not saved/);
  const malformed = session(() => artifactResponse(PDF, { 'x-content-sha256': 'not-a-digest' }));
  assert.equal((await downloadReportArtifact(malformed, T, R1, null)).kind, 'checksum-mismatch');
  const disagree = session(() => artifactResponse(PDF, { 'x-content-sha256': sha(PDF) }));
  assert.equal((await downloadReportArtifact(disagree, T, R1, 'b'.repeat(64))).kind, 'checksum-mismatch');
});

test('without a header the run summary checksum is used; without either the file is labelled unchecked', async () => {
  const summary = session(() => artifactResponse(PDF));
  assert.equal((await downloadReportArtifact(summary, T, R1, sha(PDF))).checksum, 'verified');
  const none = session(() => artifactResponse(PDF));
  const r = await downloadReportArtifact(none, T, R1, null);
  assert.equal(r.checksum, 'not-provided');
  assert.match(downloadOutcome(r).message, /could not be checked/);
});

test('410 ARTIFACT_EXPIRED has clear copy to run the report again', async () => {
  const s = session(() => json({ code: 'ARTIFACT_EXPIRED', message: 'x', correlationId: 'c', timestamp: NOW }, 410));
  const r = await downloadReportArtifact(s, T, R1, null);
  assert.equal(r.httpStatus, 410);
  const copy = downloadOutcome(r);
  assert.equal(copy.title, 'Report file has expired');
  assert.match(copy.message, /Run the report again/);
});

test('a non-PDF/CSV artifact is refused', async () => {
  const s = session(() => new Response('<html>', { status: 200, headers: { 'content-type': 'text/html' } }));
  assert.equal((await downloadReportArtifact(s, T, R1, null)).kind, 'unsupported-type');
});

test('Content-Disposition names that are unsafe or mismatched fall back to the Core default', () => {
  const fallback = `amrudai-report-${R1}.pdf`;
  assert.equal(artifactFilename('attachment; filename="weekly.pdf"', R1, 'PDF'), 'weekly.pdf');
  assert.equal(artifactFilename("attachment; filename*=UTF-8''weekly%20ops.pdf", R1, 'PDF'), 'weekly ops.pdf');
  assert.equal(artifactFilename('attachment; filename="../../etc/passwd.pdf"', R1, 'PDF'), fallback);
  assert.equal(artifactFilename('attachment; filename="report.exe"', R1, 'PDF'), fallback);
  assert.equal(artifactFilename('attachment; filename="report.csv"', R1, 'PDF'), fallback);
  assert.equal(artifactFilename(null, R1, 'CSV'), `amrudai-report-${R1}.csv`);
});

test('quality facts never turn unevaluated availability or MTTR into a number', () => {
  const facts = runQualityFacts(run({
    state: 'PARTIAL',
    quality: { reportType: 'OPERATIONAL_EXECUTIVE', availabilityMeasuredEntities: 0, availabilityUnevaluatedEntities: 4, mttaSampleCount: 0, alertMttrSampleCount: 0, incidentMttrSampleCount: 3, responseMethodology: 'OBSERVED_TIMESTAMP_DELTAS_ONLY' },
  }));
  const byKey = Object.fromEntries(facts.map((f) => [f.key, f]));
  assert.equal(byKey.availability.unevaluated, true);
  assert.match(byKey.availability.value, /Not evaluated/);
  assert.doesNotMatch(byKey.availability.value, /%|\d+(\.\d+)? ?percent/);
  assert.equal(byKey.mttaSampleCount.unevaluated, true);
  assert.match(byKey.mttaSampleCount.value, /^Not evaluated/);
  assert.equal(byKey.incidentMttrSampleCount.unevaluated, false);
  assert.match(byKey.responseMethodology.value, /No estimate, baseline or savings figure/);
  assert.equal(facts.some((f) => /savings of|saved \d|% faster/i.test(f.value)), false);
  assert.deepEqual(runQualityFacts(run({ quality: {} })), [], 'nothing is filled in when the Core reports nothing');
});

test('availability is described as a current-state snapshot, not period-accurate', () => {
  const [fact] = runQualityFacts(run({ quality: { availabilityMeasuredEntities: 3, availabilityUnevaluatedEntities: 0 } }));
  assert.match(fact.value, /when the report ran \(not over the report period\)/);
});

test('download is offered only for finished runs with a usable file', () => {
  assert.equal(runHasArtifact(parseReportRun(run({ state: 'SUCCEEDED' }), T)), true);
  assert.equal(runHasArtifact(parseReportRun(run({ state: 'RUNNING' }), T)), false);
  assert.equal(runHasArtifact(parseReportRun(run({ state: 'FAILED' }), T)), false);
  const expired = { artifactId: '018f0e0a-0000-7000-8000-0000000001a1', format: 'PDF', sha256: 'a'.repeat(64), sizeBytes: 1, state: 'EXPIRED', expiresAt: NOW };
  assert.equal(runHasArtifact(parseReportRun(run({ artifact: expired }), T)), false);
});
