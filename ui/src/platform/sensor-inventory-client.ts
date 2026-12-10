/**
 * Tenant Sensor inventory list (selection only).
 * Matches SensorInventoryController + SensorSummary at Codex 62e93ac.
 * capabilityState is currently always NOT_REPORTED — never treat as protocol proof
 * or execution admission. Registration/status does not grant poll authority.
 *
 * BrowserApiPaths at 62e93ac allowlists GET …/sensors. Management-endpoint GETs remain
 * separately un-allowlisted; this module does not invent addresses.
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

export type SensorRole = (typeof SENSOR_ROLES)[number];
export type SensorStatus = (typeof SENSOR_STATUSES)[number];
export type SensorCapabilityState = (typeof SENSOR_CAPABILITY_STATES)[number];

export interface SensorSummaryRecord {
  readonly sensorId: string;
  readonly tenantId: string;
  readonly siteId: string | null;
  readonly role: SensorRole;
  readonly status: SensorStatus;
  readonly capabilityState: SensorCapabilityState;
}

export type SensorInventoryListResult =
  | { readonly kind: 'ok'; readonly page: Page<SensorSummaryRecord> }
  | CoreFailure;

export function sensorsPath(tenantId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  return `${tenantRoot(tenantId)}/sensors`;
}

export function listSensorsQuery(page: number, limit: number): string {
  if (!Number.isInteger(page) || page < 1) throw new Error('page must be >= 1');
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    throw new Error(`limit must be 1..${PAGE_LIMIT_MAX}`);
  }
  return `page=${page}&limit=${limit}`;
}

function parseSensorSummary(raw: unknown, tenantId: string): SensorSummaryRecord {
  const body = asRecord(raw, 'sensor');
  const sensorId = reqString(body, 'sensorId');
  if (!SENSOR_ID_PATTERN.test(sensorId)) {
    malformed('sensorId shape rejected');
  }
  return {
    sensorId,
    tenantId: requireSameTenant(body, tenantId),
    siteId: optUuid(body, 'siteId'),
    role: reqEnum(body, 'role', SENSOR_ROLES),
    status: reqEnum(body, 'status', SENSOR_STATUSES),
    capabilityState: reqEnum(body, 'capabilityState', SENSOR_CAPABILITY_STATES),
  };
}

/** Prefer ACTIVE sensors for assignment selection; never invent rows. */
export function selectableSensors(items: readonly SensorSummaryRecord[]): readonly SensorSummaryRecord[] {
  return items.filter((item) => item.status === 'ACTIVE');
}

export function sensorLabel(sensor: SensorSummaryRecord): string {
  return `${sensor.sensorId} · ${sensor.role} · ${sensor.status}`;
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
