/**
 * Tenant-scoped threshold rule lifecycle client (list, create, edit, enable, disable).
 * Built-in defaults (sharedDefault=true) are read-only; Core enforces authorization and bounds.
 */

import { isUuid } from './entity-read.js';
import { currentAccessToken } from './oidc-session.js';

export type ThresholdOperator = 'GT' | 'GE' | 'LT' | 'LE' | 'EQ' | 'NE';
export type ThresholdSeverity = 'INFO' | 'WARNING' | 'MINOR' | 'MAJOR' | 'CRITICAL';
export type UnknownBehavior = 'SKIP' | 'RESET';
export type MetricPresetId =
  | 'icmp.packet_loss_pct'
  | 'icmp.rtt_avg_micros'
  | 'system.cpu.utilization'
  | 'system.memory.utilization'
  | 'system.filesystem.utilization'
  | 'system.service.state'
  | 'system.ssh.reachable'
  | 'system.thermal.zone.temp_c'
  | 'snmp.interface.oper_status';

export interface MetricPreset {
  readonly id: MetricPresetId;
  readonly label: string;
  readonly min: number;
  readonly max: number;
  readonly needsIfIndex: boolean;
  readonly unitHint: string;
}

export const THRESHOLD_METRIC_PRESETS: readonly MetricPreset[] = [
  {
    id: 'icmp.packet_loss_pct',
    label: 'Ping packet loss (%)',
    min: 0,
    max: 100,
    needsIfIndex: false,
    unitHint: '0 to 100 %',
  },
  {
    id: 'icmp.rtt_avg_micros',
    label: 'Ping round-trip latency (us)',
    min: 0,
    max: 60_000_000,
    needsIfIndex: false,
    unitHint: '0 to 60,000,000 us',
  },
  {
    id: 'system.cpu.utilization',
    label: 'CPU utilization (%)',
    min: 0,
    max: 100,
    needsIfIndex: false,
    unitHint: '0 to 100 %',
  },
  {
    id: 'system.memory.utilization',
    label: 'Memory utilization (%)',
    min: 0,
    max: 100,
    needsIfIndex: false,
    unitHint: '0 to 100 %',
  },
  {
    id: 'system.filesystem.utilization',
    label: 'Disk usage (%), each disk',
    min: 0,
    max: 100,
    needsIfIndex: false,
    unitHint: '0 to 100 %',
  },
  {
    id: 'system.service.state',
    label: 'Watched service state, each service',
    min: 0,
    max: 1,
    needsIfIndex: false,
    unitHint: '1 = running, 0 = not running',
  },
  {
    id: 'system.ssh.reachable',
    label: 'Server reachable over SSH',
    min: 0,
    max: 1,
    needsIfIndex: false,
    unitHint: '1 = reachable, 0 = not reachable',
  },
  {
    id: 'system.thermal.zone.temp_c',
    label: 'Temperature (C), each sensor',
    min: -50,
    max: 200,
    needsIfIndex: false,
    unitHint: '-50 to 200 C',
  },
  {
    id: 'snmp.interface.oper_status',
    label: 'Interface operational status (SNMP ifOperStatus)',
    min: 0,
    max: 100,
    needsIfIndex: true,
    unitHint: '1 = up, 2 = down (0 to 100)',
  },
];

export const THRESHOLD_OPERATORS: readonly { readonly value: ThresholdOperator; readonly label: string }[] = [
  { value: 'GE', label: '>= (at or above)' },
  { value: 'GT', label: '> (above)' },
  { value: 'LE', label: '<= (at or below)' },
  { value: 'LT', label: '< (below)' },
  { value: 'EQ', label: '= (equal to)' },
  { value: 'NE', label: '!= (not equal to)' },
];

export const THRESHOLD_SEVERITIES: readonly ThresholdSeverity[] = [
  'WARNING',
  'CRITICAL',
  'MINOR',
  'MAJOR',
  'INFO',
];

export const IF_OPER_STATUS_PREFIX = '.1.3.6.1.2.1.2.2.1.8.';
const MAX_IF_INDEX = 2_147_483_647;

export interface ThresholdRuleRecord {
  readonly ruleId: string;
  readonly tenantId: string | null;
  readonly sharedDefault: boolean;
  readonly title: string;
  readonly metricId: string;
  readonly operator: ThresholdOperator;
  readonly limitValue: number;
  readonly consecutiveSamples: number;
  readonly severity: ThresholdSeverity;
  readonly unknownBehavior: UnknownBehavior;
  readonly enabled: boolean;
  readonly createdAt: string | null;
  readonly updatedAt: string | null;
}

export interface ThresholdRuleDraft {
  readonly title: string;
  readonly presetId: MetricPresetId;
  readonly ifIndex: string;
  readonly operator: ThresholdOperator;
  readonly limitValue: string;
  readonly consecutiveSamples: string;
  readonly severity: ThresholdSeverity;
}

export interface ThresholdRulePayload {
  readonly title: string;
  readonly metricId: string;
  readonly operator: ThresholdOperator;
  readonly limitValue: number;
  readonly consecutiveSamples: number;
  readonly severity: ThresholdSeverity;
  readonly unknownBehavior: UnknownBehavior;
  readonly enabled?: boolean;
}

export type RuleFailureKind = 'signed-out' | 'refused' | 'forbidden' | 'invalid' | 'unavailable';

export type RuleResult<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly kind: RuleFailureKind; readonly message: string };

export const RULES_SIGNED_OUT = 'Sign in to view or manage threshold rules.';
export const RULES_REFUSED = 'You do not have permission to change threshold rules.';
export const RULES_UNAVAILABLE = 'Threshold rules could not be loaded.';
export const RULES_SHARED_DEFAULT = 'Built-in default threshold rules cannot be modified.';

export const thresholdRulesPath = (tenantId: string): string =>
  `/api/v1/tenants/${tenantId}/threshold-rules`;

export const thresholdRulePath = (tenantId: string, ruleId: string): string =>
  `/api/v1/tenants/${tenantId}/threshold-rules/${ruleId}`;

export const thresholdRuleTogglePath = (tenantId: string, ruleId: string, enabled: boolean): string =>
  `/api/v1/tenants/${tenantId}/threshold-rules/${ruleId}/${enabled ? 'enable' : 'disable'}`;

export const emptyThresholdRuleDraft = (): ThresholdRuleDraft => ({
  title: '',
  presetId: 'system.memory.utilization',
  ifIndex: '1',
  operator: 'GE',
  limitValue: '85',
  consecutiveSamples: '2',
  severity: 'WARNING',
});

export const draftFromThresholdRule = (rule: ThresholdRuleRecord): ThresholdRuleDraft => {
  if (rule.metricId.startsWith(IF_OPER_STATUS_PREFIX)) {
    return {
      title: rule.title,
      presetId: 'snmp.interface.oper_status',
      ifIndex: rule.metricId.slice(IF_OPER_STATUS_PREFIX.length),
      operator: rule.operator,
      limitValue: String(rule.limitValue),
      consecutiveSamples: String(rule.consecutiveSamples),
      severity: rule.severity,
    };
  }
  const known = THRESHOLD_METRIC_PRESETS.find((preset) => preset.id === rule.metricId);
  return {
    title: rule.title,
    presetId: known ? known.id : 'system.cpu.utilization',
    ifIndex: '1',
    operator: rule.operator,
    limitValue: String(rule.limitValue),
    consecutiveSamples: String(rule.consecutiveSamples),
    severity: rule.severity,
  };
};

export const buildMetricIdFromDraft = (presetId: MetricPresetId, ifIndexText: string): string | null => {
  if (presetId !== 'snmp.interface.oper_status') {
    return presetId;
  }
  const trimmed = ifIndexText.trim();
  if (!/^[1-9][0-9]{0,9}$/.test(trimmed)) return null;
  const parsed = Number(trimmed);
  if (!Number.isInteger(parsed) || parsed < 1 || parsed > MAX_IF_INDEX) return null;
  return `${IF_OPER_STATUS_PREFIX}${parsed}`;
};

export const metricDisplayLabel = (metricId: string): string => {
  if (metricId.startsWith(IF_OPER_STATUS_PREFIX)) {
    return `Interface status (ifIndex ${metricId.slice(IF_OPER_STATUS_PREFIX.length)})`;
  }
  const found = THRESHOLD_METRIC_PRESETS.find((preset) => preset.id === metricId);
  return found ? found.label : metricId;
};

export const validateThresholdRuleDraft = (
  draft: ThresholdRuleDraft,
): { readonly ok: true; readonly payload: ThresholdRulePayload } | { readonly ok: false; readonly message: string } => {
  const title = draft.title.trim();
  if (title.length === 0 || title.length > 128) {
    return { ok: false, message: 'Enter a rule title between 1 and 128 characters.' };
  }
  for (let i = 0; i < title.length; i += 1) {
    const code = title.charCodeAt(i);
    if (code < 0x20 || code === 0x7f) {
      return { ok: false, message: 'Rule title must not contain control characters.' };
    }
  }
  const preset = THRESHOLD_METRIC_PRESETS.find((item) => item.id === draft.presetId);
  if (!preset) {
    return { ok: false, message: 'Select a supported metric.' };
  }
  const metricId = buildMetricIdFromDraft(draft.presetId, draft.ifIndex);
  if (!metricId) {
    return { ok: false, message: 'Enter a valid interface index (1 or higher).' };
  }
  const limitText = draft.limitValue.trim();
  const limitValue = limitText === '' ? Number.NaN : Number(limitText);
  if (!Number.isFinite(limitValue) || limitValue < preset.min || limitValue > preset.max) {
    return { ok: false, message: `Threshold value must be between ${preset.min} and ${preset.max}.` };
  }
  const samplesText = draft.consecutiveSamples.trim();
  if (!/^[1-9][0-9]{0,2}$/.test(samplesText)) {
    return { ok: false, message: 'Consecutive samples must be an integer between 1 and 100.' };
  }
  const consecutiveSamples = Number(samplesText);
  if (!Number.isInteger(consecutiveSamples) || consecutiveSamples < 1 || consecutiveSamples > 100) {
    return { ok: false, message: 'Consecutive samples must be an integer between 1 and 100.' };
  }
  return {
    ok: true,
    payload: {
      title,
      metricId,
      operator: draft.operator,
      limitValue,
      consecutiveSamples,
      severity: draft.severity,
      unknownBehavior: 'SKIP',
    },
  };
};

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const isOperator = (value: unknown): value is ThresholdOperator =>
  value === 'GT' || value === 'GE' || value === 'LT' || value === 'LE' || value === 'EQ' || value === 'NE';

const isSeverity = (value: unknown): value is ThresholdSeverity =>
  value === 'INFO' || value === 'WARNING' || value === 'MINOR' || value === 'MAJOR' || value === 'CRITICAL';

export const parseThresholdRule = (payload: unknown): ThresholdRuleRecord | null => {
  if (!isRecord(payload)) return null;
  if (typeof payload.ruleId !== 'string' || !isUuid(payload.ruleId)) return null;
  if (payload.tenantId != null && (typeof payload.tenantId !== 'string' || !isUuid(payload.tenantId))) return null;
  if (typeof payload.sharedDefault !== 'boolean') return null;
  if (typeof payload.title !== 'string' || payload.title.trim() === '') return null;
  if (typeof payload.metricId !== 'string' || payload.metricId.trim() === '') return null;
  if (!isOperator(payload.operator)) return null;
  if (typeof payload.limitValue !== 'number' || !Number.isFinite(payload.limitValue)) return null;
  if (typeof payload.consecutiveSamples !== 'number' || !Number.isInteger(payload.consecutiveSamples)) return null;
  if (!isSeverity(payload.severity)) return null;
  if (payload.unknownBehavior !== 'SKIP' && payload.unknownBehavior !== 'RESET') return null;
  if (typeof payload.enabled !== 'boolean') return null;
  return {
    ruleId: payload.ruleId,
    tenantId: typeof payload.tenantId === 'string' ? payload.tenantId : null,
    sharedDefault: payload.sharedDefault,
    title: payload.title,
    metricId: payload.metricId,
    operator: payload.operator,
    limitValue: payload.limitValue,
    consecutiveSamples: payload.consecutiveSamples,
    severity: payload.severity,
    unknownBehavior: payload.unknownBehavior,
    enabled: payload.enabled,
    createdAt: typeof payload.createdAt === 'string' ? payload.createdAt : null,
    updatedAt: typeof payload.updatedAt === 'string' ? payload.updatedAt : null,
  };
};

export const parseThresholdRuleList = (payload: unknown): readonly ThresholdRuleRecord[] | null => {
  if (!isRecord(payload) || !Array.isArray(payload.items)) return null;
  const items: ThresholdRuleRecord[] = [];
  for (const item of payload.items) {
    const parsed = parseThresholdRule(item);
    if (!parsed) return null;
    items.push(parsed);
  }
  return items;
};

export const loadThresholdRules = async (
  tenantId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<RuleResult<readonly ThresholdRuleRecord[]>> => {
  if (!isUuid(tenantId)) return { ok: false, kind: 'invalid', message: RULES_UNAVAILABLE };
  const result = await ruleRequest(thresholdRulesPath(tenantId), 'GET', signal, fetcher);
  if (result.ok !== true) return { ok: false, kind: result.kind, message: result.message };
  const parsed = parseThresholdRuleList(result.value);
  return parsed ? { ok: true, value: parsed } : { ok: false, kind: 'invalid', message: RULES_UNAVAILABLE };
};

export const createThresholdRule = async (
  tenantId: string,
  draft: ThresholdRuleDraft,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<RuleResult<ThresholdRuleRecord>> => {
  if (!isUuid(tenantId)) return { ok: false, kind: 'invalid', message: 'Threshold rule could not be created.' };
  const checked = validateThresholdRuleDraft(draft);
  if (checked.ok !== true) return { ok: false, kind: 'invalid', message: checked.message };
  const result = await ruleRequest(
    thresholdRulesPath(tenantId),
    'POST',
    signal,
    fetcher,
    { ...checked.payload, enabled: true },
  );
  if (result.ok !== true) return { ok: false, kind: result.kind, message: result.message };
  const parsed = parseThresholdRule(result.value);
  return parsed
    ? { ok: true, value: parsed }
    : { ok: false, kind: 'invalid', message: 'Threshold rule response was invalid.' };
};

export const updateThresholdRule = async (
  tenantId: string,
  ruleId: string,
  draft: ThresholdRuleDraft,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<RuleResult<ThresholdRuleRecord>> => {
  if (!isUuid(tenantId) || !isUuid(ruleId)) {
    return { ok: false, kind: 'invalid', message: 'Threshold rule could not be updated.' };
  }
  const checked = validateThresholdRuleDraft(draft);
  if (checked.ok !== true) return { ok: false, kind: 'invalid', message: checked.message };
  const result = await ruleRequest(
    thresholdRulePath(tenantId, ruleId),
    'PUT',
    signal,
    fetcher,
    checked.payload,
  );
  if (result.ok !== true) return { ok: false, kind: 'invalid', message: result.message };
  const parsed = parseThresholdRule(result.value);
  return parsed
    ? { ok: true, value: parsed }
    : { ok: false, kind: 'invalid', message: 'Threshold rule response was invalid.' };
};

export const setThresholdRuleEnabled = async (
  tenantId: string,
  ruleId: string,
  enabled: boolean,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<RuleResult<ThresholdRuleRecord>> => {
  if (!isUuid(tenantId) || !isUuid(ruleId)) {
    return { ok: false, kind: 'invalid', message: 'Threshold rule could not be updated.' };
  }
  const result = await ruleRequest(
    thresholdRuleTogglePath(tenantId, ruleId, enabled),
    'POST',
    signal,
    fetcher,
  );
  if (result.ok !== true) return { ok: false, kind: result.kind, message: result.message };
  const parsed = parseThresholdRule(result.value);
  return parsed
    ? { ok: true, value: parsed }
    : { ok: false, kind: 'invalid', message: 'Threshold rule response was invalid.' };
};

const ruleRequest = async (
  path: string,
  method: 'GET' | 'POST' | 'PUT',
  signal: AbortSignal,
  fetcher: typeof fetch,
  body?: unknown,
): Promise<RuleResult<unknown>> => {
  const token = currentAccessToken();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  let response: Response;
  try {
    response = await fetcher(path, {
      method,
      credentials: 'same-origin',
      headers,
      signal,
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    return { ok: false, kind: 'unavailable', message: RULES_UNAVAILABLE };
  }
  if (response.status === 401) return { ok: false, kind: 'signed-out', message: RULES_SIGNED_OUT };
  if (response.status === 403) return { ok: false, kind: 'forbidden', message: RULES_SHARED_DEFAULT };
  if (response.status === 404) return { ok: false, kind: 'refused', message: RULES_REFUSED };
  if (response.status === 400) {
    const problem = await readProblemMessage(response);
    return { ok: false, kind: 'invalid', message: problem ?? 'Check the threshold rule values and try again.' };
  }
  if (!response.ok) return { ok: false, kind: 'unavailable', message: RULES_UNAVAILABLE };
  const textBody = await response.text();
  if (!textBody) return { ok: false, kind: 'invalid', message: RULES_UNAVAILABLE };
  try {
    return { ok: true, value: JSON.parse(textBody) as unknown };
  } catch {
    return { ok: false, kind: 'invalid', message: RULES_UNAVAILABLE };
  }
};

const readProblemMessage = async (response: Response): Promise<string | null> => {
  const textBody = await response.text();
  if (!textBody) return null;
  try {
    const payload = JSON.parse(textBody) as unknown;
    if (!isRecord(payload) || typeof payload.message !== 'string') return null;
    if (payload.message.length === 0 || payload.message.length > 200) return null;
    return payload.message;
  } catch {
    return null;
  }
};
