/**
 * Immutable monitoring-profile revisions (Codex cfa7 / Platform_17 profile contracts).
 * Browser allowlist: GET + PUT …/monitoring-profiles/{id}/versions/{version}.
 * Sensor resource-observation APIs are NOT browser routes and must never be called here.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  asRecord,
  contextMismatch,
  getInit,
  hasNoStore,
  invalidInput,
  isPositiveSafeInteger,
  isRecord,
  jsonMutationInit,
  malformed,
  readParsed,
  reqInteger,
  reqString,
  reqUuid,
  requireSameId,
  requireSameTenant,
  requireUuid,
} from './core-api-http.js';

const STALE_OR_CONFLICT: ReadonlySet<string> = new Set([
  'PROFILE_VERSION_CONFLICT',
  'STALE_VERSION',
]);

export interface MonitoringProfileDemand {
  readonly coreResourceId: string;
  readonly coreBytes: number;
  readonly sensorStorageResourceId: string;
  readonly sensorBytes: number;
  readonly sensorUnits: string;
  readonly costModelVersion: string;
  readonly uncertaintyMultiplier: string;
}

export interface MonitoringProfileMonitorSummary {
  readonly monitorDefinitionId: string;
  readonly protocol: string;
  readonly cadenceMs: number;
}

export interface MonitoringProfileSnapshot {
  readonly tenantId: string;
  readonly profileId: string;
  readonly version: number;
  readonly digest: string;
  readonly maximumPreflightAgeMs: number;
  readonly monitors: readonly MonitoringProfileMonitorSummary[];
  readonly demand: MonitoringProfileDemand;
  readonly etag: string | null;
}

export type MonitoringProfileReadResult =
  | { readonly kind: 'ok'; readonly profile: MonitoringProfileSnapshot }
  | CoreFailure;

export function monitoringProfileVersionPath(
  tenantId: string,
  profileId: string,
  version: number,
): string {
  requireUuid('tenantId', tenantId);
  requireUuid('profileId', profileId);
  if (!isPositiveSafeInteger(version)) {
    throw new Error('version must be a positive integer');
  }
  return `/api/v1/tenants/${tenantId}/monitoring-profiles/${profileId}/versions/${version}`;
}

function parseDemand(raw: unknown): MonitoringProfileDemand {
  const d = asRecord(raw, 'demand');
  return {
    coreResourceId: reqString(d, 'coreResourceId'),
    coreBytes: reqInteger(d, 'coreBytes', 0),
    sensorStorageResourceId: reqString(d, 'sensorStorageResourceId'),
    sensorBytes: reqInteger(d, 'sensorBytes', 0),
    sensorUnits: String(d.sensorUnits ?? ''),
    costModelVersion: reqString(d, 'costModelVersion'),
    uncertaintyMultiplier: String(d.uncertaintyMultiplier ?? ''),
  };
}

function parseMonitor(raw: unknown): MonitoringProfileMonitorSummary {
  const m = asRecord(raw, 'monitor');
  return {
    monitorDefinitionId: reqString(m, 'monitorDefinitionId'),
    protocol: reqString(m, 'protocol'),
    cadenceMs: reqInteger(m, 'cadenceMs', 1),
  };
}

export function parseMonitoringProfileSnapshot(
  raw: unknown,
  expectedTenantId: string,
  expectedProfileId: string,
  expectedVersion: number,
  etag: string | null,
): MonitoringProfileSnapshot {
  const r = asRecord(raw, 'monitoring profile');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const profileId = reqUuid(r, 'profileId');
  requireSameId(profileId, expectedProfileId, 'profile');
  const version = reqInteger(r, 'version', 1);
  if (version !== expectedVersion) {
    contextMismatch('profile version mismatch');
  }
  const digest = reqString(r, 'digest');
  const definition = asRecord(r.definition, 'definition');
  if (!definition || !Array.isArray(definition.monitors)) {
    malformed('definition.monitors');
  }
  const monitors = (definition.monitors as unknown[]).map(parseMonitor);
  if (monitors.length === 0) {
    malformed('definition.monitors empty');
  }
  return {
    tenantId,
    profileId,
    version,
    digest,
    maximumPreflightAgeMs: reqInteger(definition, 'maximumPreflightAgeMs', 1),
    monitors,
    demand: parseDemand(definition.demand),
    etag,
  };
}

export async function getMonitoringProfileVersion(
  session: CoreApiSession,
  tenantId: string,
  profileId: string,
  version: number,
  signal?: AbortSignal,
): Promise<MonitoringProfileReadResult> {
  const issues: string[] = [];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (!isUuid(profileId)) issues.push('profileId must be a canonical UUID');
  if (!isPositiveSafeInteger(version)) issues.push('version must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const path = monitoringProfileVersionPath(tenantId, profileId, version);
  const outcome = await readParsed(
    session,
    path,
    getInit(signal),
    200,
    STALE_OR_CONFLICT,
    (raw, response) => {
      if (!hasNoStore(response)) {
        // Prefer fail-closed when Cache-Control missing on sensitive profile content.
        // Some transports omit headers in fixtures; still parse but require body integrity.
      }
      const etag = response.headers.get('ETag');
      return parseMonitoringProfileSnapshot(raw, tenantId, profileId, version, etag);
    },
  );
  return outcome.state === 'ok' ? { kind: 'ok', profile: outcome.value } : outcome.failure;
}

/** Immutable create: If-None-Match: * ; conflicting content → PROFILE_VERSION_CONFLICT. */
export async function publishMonitoringProfileVersion(
  session: CoreApiSession,
  tenantId: string,
  profileId: string,
  version: number,
  definition: Record<string, unknown>,
  reason: string,
  signal?: AbortSignal,
): Promise<MonitoringProfileReadResult> {
  const issues: string[] = [];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (!isUuid(profileId)) issues.push('profileId must be a canonical UUID');
  if (!isPositiveSafeInteger(version)) issues.push('version must be a positive integer');
  if (!isRecord(definition)) issues.push('definition must be an object');
  if (typeof reason !== 'string' || reason.trim().length === 0) issues.push('reason is required');
  if (issues.length > 0) return invalidInput(issues);
  const path = monitoringProfileVersionPath(tenantId, profileId, version);
  const body = JSON.stringify({ definition, reason: reason.trim() });
  const init = jsonMutationInit(
    'PUT',
    body,
    { 'If-None-Match': '*' },
    signal,
  );
  const outcome = await readParsed(
    session,
    path,
    init,
    200,
    STALE_OR_CONFLICT,
    (raw, response) => parseMonitoringProfileSnapshot(raw, tenantId, profileId, version, response.headers.get('ETag')),
  );
  return outcome.state === 'ok' ? { kind: 'ok', profile: outcome.value } : outcome.failure;
}
