/**
 * Tenant Sensor inventory list + detail (selection / compatibility only).
 * Matches SensorInventoryController + SensorSummary at Codex successor d94ccb9f
 * (additive roleCapabilities + executionCapabilityVerified=false on 62e93ac base).
 *
 * capabilityState remains NOT_REPORTED on current Core — never treat as protocol proof
 * or execution admission. roleCapabilities is enrolled control-plane compatibility only.
 * executionCapabilityVerified is always false until Core selects verified runtime proof.
 *
 * BrowserApiPaths (d94ccb9f) allowlists GET …/sensors and GET …/sensors/{sensorId}.
 * Management-endpoint GETs are separately allowlisted on that successor.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  type Page,
  NO_STALE_CODES,
  PAGE_LIMIT_MAX,
  asRecord,
  getInit,
  invalidInput,
  malformed,
  optUuid,
  parsePage,
  readParsed,
  reqEnum,
  reqString,
  requireSameTenant,
  stringArray,
  tenantRoot,
} from './core-api-http.js';
import { SENSOR_ID_PATTERN } from './recurring-assignment-client.js';

/** Exact SensorRole enum (sensor/internal/runtime/role.go / SensorRole.java). */
export const SENSOR_ROLES = [
  'NETWORK',
  'INFRASTRUCTURE',
  'STREAMING_EVENT',
  'SYNTHETIC',
  'CLOUD_API',
  'COMBINED',
] as const;

/** Exact SensorLifecycleStatus enum. */
export const SENSOR_STATUSES = ['ACTIVE', 'DISABLED', 'REVOKED'] as const;

/** Core currently returns NOT_REPORTED for every row; retain for forward compatibility. */
export const SENSOR_CAPABILITY_STATES = ['NOT_REPORTED', 'READY', 'DEGRADED', 'UNKNOWN'] as const;

/**
 * Enrolled role→capability tokens (SensorCapability.java). Sorted by Core when present.
 * Unknown tokens are retained as strings so a Core expansion cannot break the list parse.
 */
export const SENSOR_ROLE_CAPABILITIES = [
  'ICMP',
  'SNMP',
  'SSH',
  'NETCONF',
  'GNMI',
  'REST',
  'DISCOVERY',
  'SNMP_TRAP',
  'SYSLOG',
  'FLOW',
  'INFRA',
  'WINRM',
  'REDFISH',
  'VMWARE',
  'KUBERNETES',
  'DATABASE',
  'AGENT_INGRESS',
  'SYNTHETIC',
  'CLOUD_API',
  'OTEL',
] as const;

export type SensorRole = (typeof SENSOR_ROLES)[number];
export type SensorStatus = (typeof SENSOR_STATUSES)[number];
export type SensorCapabilityState = (typeof SENSOR_CAPABILITY_STATES)[number];
export type SensorRoleCapability = (typeof SENSOR_ROLE_CAPABILITIES)[number];

export interface SensorSummaryRecord {
  readonly sensorId: string;
  readonly tenantId: string;
  readonly siteId: string | null;
  readonly role: SensorRole;
  readonly status: SensorStatus;
  readonly capabilityState: SensorCapabilityState;
  /** Sorted enrolled compatibility matrix; empty when Core omitted the additive field. */
  readonly roleCapabilities: readonly string[];
  /** Always false on current Core; true is rejected as a material contract change. */
  readonly executionCapabilityVerified: boolean;
}

export type SensorInventoryListResult =
  | { readonly kind: 'ok'; readonly page: Page<SensorSummaryRecord> }
  | CoreFailure;

export type SensorInventoryGetResult =
  | { readonly kind: 'ok'; readonly sensor: SensorSummaryRecord }
  | CoreFailure;

export function sensorsPath(tenantId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  return `${tenantRoot(tenantId)}/sensors`;
}

export function sensorDetailPath(tenantId: string, sensorId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  if (!SENSOR_ID_PATTERN.test(sensorId)) throw new Error('sensorId shape rejected');
  return `${sensorsPath(tenantId)}/${encodeURIComponent(sensorId)}`;
}

export function listSensorsQuery(page: number, limit: number): string {
  if (!Number.isInteger(page) || page < 1) throw new Error('page must be >= 1');
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    throw new Error(`limit must be 1..${PAGE_LIMIT_MAX}`);
  }
  return `page=${page}&limit=${limit}`;
}

/** Core always forces false; absent field defaults false; true is malformed. */
function parseExecutionCapabilityVerified(body: Record<string, unknown>): boolean {
  const value = body.executionCapabilityVerified;
  if (value === undefined || value === null) {
    return false;
  }
  if (value === false) {
    return false;
  }
  if (value === true) {
    malformed('executionCapabilityVerified must be false until Core reports verified runtime capability');
  }
  malformed('executionCapabilityVerified must be boolean');
}

function parseSensorSummary(raw: unknown, tenantId: string): SensorSummaryRecord {
  const body = asRecord(raw, 'sensor');
  const sensorId = reqString(body, 'sensorId');
  if (!SENSOR_ID_PATTERN.test(sensorId)) {
    malformed('sensorId shape rejected');
  }
  const roleCapabilities = stringArray(body, 'roleCapabilities');
  for (const token of roleCapabilities) {
    if (token.trim().length === 0) {
      malformed('roleCapabilities entries must be non-empty strings');
    }
  }
  return {
    sensorId,
    tenantId: requireSameTenant(body, tenantId),
    siteId: optUuid(body, 'siteId'),
    role: reqEnum(body, 'role', SENSOR_ROLES),
    status: reqEnum(body, 'status', SENSOR_STATUSES),
    capabilityState: reqEnum(body, 'capabilityState', SENSOR_CAPABILITY_STATES),
    roleCapabilities,
    executionCapabilityVerified: parseExecutionCapabilityVerified(body),
  };
}

/** Prefer ACTIVE sensors for assignment selection; never invent rows. */
export function selectableSensors(items: readonly SensorSummaryRecord[]): readonly SensorSummaryRecord[] {
  return items.filter((item) => item.status === 'ACTIVE');
}

/**
 * Enrolled role compatibility for recurring ICMP/SNMP assignment protocols.
 * When roleCapabilities is empty (older Core / incomplete page), returns null (unknown — do not block).
 */
export function sensorSupportsProtocol(
  sensor: SensorSummaryRecord,
  protocol: 'ICMP' | 'SNMP',
): boolean | null {
  if (sensor.roleCapabilities.length === 0) {
    return null;
  }
  return sensor.roleCapabilities.includes(protocol);
}

/**
 * Enrolled capability token check (e.g. DISCOVERY for activation Sensor pick).
 * Empty roleCapabilities → null (unknown — do not block or reorder authoritatively).
 */
export function sensorSupportsCapability(
  sensor: SensorSummaryRecord,
  capability: string,
): boolean | null {
  if (sensor.roleCapabilities.length === 0) {
    return null;
  }
  return sensor.roleCapabilities.includes(capability);
}

/** Prefer Sensors that enroll the named capability; unknown matrix order is preserved. */
export function preferSensorsWithCapability(
  items: readonly SensorSummaryRecord[],
  capability: string,
): readonly SensorSummaryRecord[] {
  const preferred: SensorSummaryRecord[] = [];
  const other: SensorSummaryRecord[] = [];
  for (const sensor of items) {
    if (sensorSupportsCapability(sensor, capability) === true) preferred.push(sensor);
    else other.push(sensor);
  }
  return preferred.length === 0 ? items : [...preferred, ...other];
}

export function sensorLabel(sensor: SensorSummaryRecord): string {
  const base = `${sensor.sensorId} · ${sensor.role} · ${sensor.status}`;
  if (sensor.roleCapabilities.length === 0) {
    return `${base} · capability ${sensor.capabilityState}`;
  }
  const preview = sensor.roleCapabilities.slice(0, 4).join(',');
  const more = sensor.roleCapabilities.length > 4 ? `+${sensor.roleCapabilities.length - 4}` : '';
  const verified = sensor.executionCapabilityVerified ? 'verified' : 'unverified';
  return `${base} · ${preview}${more} · ${verified}`;
}

export async function listSensors(
  session: CoreApiSession,
  tenantId: string,
  query: { readonly page?: number; readonly limit?: number } = {},
  signal?: AbortSignal,
): Promise<SensorInventoryListResult> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const page = query.page ?? 1;
  const limit = query.limit ?? 50;
  if (!Number.isInteger(page) || page < 1) return invalidInput(['page must be >= 1']);
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    return invalidInput([`limit must be 1..${PAGE_LIMIT_MAX}`]);
  }
  const path = `${sensorsPath(tenantId)}?${listSensorsQuery(page, limit)}`;
  const outcome = await readParsed(
    session,
    path,
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => parsePage(raw, page, limit, (item) => parseSensorSummary(item, tenantId)),
  );
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}

export async function getSensor(
  session: CoreApiSession,
  tenantId: string,
  sensorId: string,
  signal?: AbortSignal,
): Promise<SensorInventoryGetResult> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  if (!SENSOR_ID_PATTERN.test(sensorId)) return invalidInput(['sensorId shape rejected']);
  const outcome = await readParsed(
    session,
    sensorDetailPath(tenantId, sensorId),
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => parseSensorSummary(raw, tenantId),
  );
  return outcome.state === 'ok' ? { kind: 'ok', sensor: outcome.value } : outcome.failure;
}
