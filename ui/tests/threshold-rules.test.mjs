import test from 'node:test';
import assert from 'node:assert/strict';
import {
  buildMetricIdFromDraft,
  createThresholdRule,
  draftFromThresholdRule,
  emptyThresholdRuleDraft,
  loadThresholdRules,
  metricDisplayLabel,
  parseThresholdRule,
  parseThresholdRuleList,
  RULES_REFUSED,
  RULES_SHARED_DEFAULT,
  RULES_SIGNED_OUT,
  setThresholdRuleEnabled,
  thresholdRulePath,
  thresholdRulesPath,
  thresholdRuleTogglePath,
  updateThresholdRule,
  validateThresholdRuleDraft,
} from '../.test-dist/platform/threshold-rules.js';

const tenantId = '11111111-1111-4111-8111-111111111111';
const ruleId = '22222222-2222-4222-8222-222222222222';

const sampleRule = {
  ruleId,
  tenantId,
  sharedDefault: false,
  title: 'Memory high',
  metricId: 'system.memory.utilization',
  operator: 'GE',
  limitValue: 85,
  consecutiveSamples: 2,
  severity: 'WARNING',
  unknownBehavior: 'SKIP',
  enabled: true,
  createdAt: '2027-01-01T10:00:00Z',
  updatedAt: '2027-01-01T10:00:00Z',
};

test('threshold rule paths stay on tenant route', () => {
  assert.equal(thresholdRulesPath(tenantId), `/api/v1/tenants/${tenantId}/threshold-rules`);
  assert.equal(thresholdRulePath(tenantId, ruleId), `/api/v1/tenants/${tenantId}/threshold-rules/${ruleId}`);
  assert.equal(thresholdRuleTogglePath(tenantId, ruleId, false), `/api/v1/tenants/${tenantId}/threshold-rules/${ruleId}/disable`);
  assert.equal(thresholdRuleTogglePath(tenantId, ruleId, true), `/api/v1/tenants/${tenantId}/threshold-rules/${ruleId}/enable`);
});

test('metric builders and draft validation cover ping, cpu, memory, and interface status', () => {
  assert.equal(buildMetricIdFromDraft('icmp.packet_loss_pct', '1'), 'icmp.packet_loss_pct');
  assert.equal(buildMetricIdFromDraft('icmp.rtt_avg_micros', '1'), 'icmp.rtt_avg_micros');
  assert.equal(buildMetricIdFromDraft('system.cpu.utilization', '1'), 'system.cpu.utilization');
  assert.equal(buildMetricIdFromDraft('system.memory.utilization', '1'), 'system.memory.utilization');
  assert.equal(buildMetricIdFromDraft('snmp.interface.oper_status', '3'), '.1.3.6.1.2.1.2.2.1.8.3');
  assert.equal(buildMetricIdFromDraft('snmp.interface.oper_status', '0'), null);
  assert.equal(metricDisplayLabel('.1.3.6.1.2.1.2.2.1.8.4'), 'Interface status (ifIndex 4)');

  const ifDraft = draftFromThresholdRule({ ...sampleRule, metricId: '.1.3.6.1.2.1.2.2.1.8.7', operator: 'NE', limitValue: 1 });
  assert.equal(ifDraft.presetId, 'snmp.interface.oper_status');
  assert.equal(ifDraft.ifIndex, '7');

  assert.equal(validateThresholdRuleDraft({ ...emptyThresholdRuleDraft(), title: '' }).ok, false);
  assert.equal(validateThresholdRuleDraft({ ...emptyThresholdRuleDraft(), title: 'Mem', limitValue: '105' }).ok, false);
  assert.equal(validateThresholdRuleDraft({ ...emptyThresholdRuleDraft(), title: 'Mem', consecutiveSamples: '0' }).ok, false);
  assert.equal(validateThresholdRuleDraft({ ...emptyThresholdRuleDraft(), title: 'Mem' }).ok, true);
});

test('parsers validate rule and rule list contracts', () => {
  assert.equal(parseThresholdRule(sampleRule)?.ruleId, ruleId);
  assert.equal(parseThresholdRule({ ...sampleRule, limitValue: 'NaN' }), null);
  assert.equal(parseThresholdRuleList({ items: [sampleRule] })?.length, 1);
  assert.equal(parseThresholdRuleList({ items: [{ ruleId }] }), null);
});

test('create, edit, enable, disable and failure codes map cleanly', async () => {
  let methodSeen = '';
  let urlSeen = '';
  const created = await createThresholdRule(
    tenantId,
    { ...emptyThresholdRuleDraft(), title: 'Memory high' },
    new AbortController().signal,
    async (url, init) => {
      urlSeen = String(url);
      methodSeen = String(init?.method);
      return new Response(JSON.stringify(sampleRule), { status: 201, headers: { 'content-type': 'application/json' } });
    },
  );
  assert.equal(created.ok, true);
  assert.equal(methodSeen, 'POST');
  assert.equal(urlSeen, thresholdRulesPath(tenantId));

  const updated = await updateThresholdRule(
    tenantId,
    ruleId,
    { ...emptyThresholdRuleDraft(), title: 'Memory edited', limitValue: '90' },
    new AbortController().signal,
    async () => new Response(JSON.stringify({ ...sampleRule, limitValue: 90 }), { status: 200 }),
  );
  assert.equal(updated.ok, true);

  const disabled = await setThresholdRuleEnabled(
    tenantId,
    ruleId,
    false,
    new AbortController().signal,
    async () => new Response(JSON.stringify({ ...sampleRule, enabled: false }), { status: 200 }),
  );
  assert.equal(disabled.ok, true);
  if (disabled.ok) assert.equal(disabled.value.enabled, false);

  const sharedForbidden = await setThresholdRuleEnabled(
    tenantId,
    ruleId,
    false,
    new AbortController().signal,
    async () => new Response(JSON.stringify({ code: 'THRESHOLD_RULE_SHARED_DEFAULT' }), { status: 403 }),
  );
  assert.equal(sharedForbidden.ok, false);
  if (!sharedForbidden.ok) assert.equal(sharedForbidden.message, RULES_SHARED_DEFAULT);

  const denied = await loadThresholdRules(
    tenantId,
    new AbortController().signal,
    async () => new Response('', { status: 404 }),
  );
  assert.equal(denied.ok, false);
  if (!denied.ok) assert.equal(denied.message, RULES_REFUSED);

  const signedOut = await loadThresholdRules(
    tenantId,
    new AbortController().signal,
    async () => new Response('', { status: 401 }),
  );
  assert.equal(signedOut.ok, false);
  if (!signedOut.ok) assert.equal(signedOut.message, RULES_SIGNED_OUT);
});
