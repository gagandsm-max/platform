/**
 * Entity management-endpoint reads (list + primary).
 * Paths match EntityManagementEndpointController in Codex Core; DTOs carry addressType,
 * address, state, primary and provenance — never secrets.
 *
 * BrowserApiPaths at Codex b9ebf393 allowlists entities and recurring-assignments but NOT
 * management-endpoints. Live browser sessions therefore 404 until Codex allowlists these
 * GETs; fixture sessions exercise the happy path. Never invent addresses from entity names
 * or discovery candidates.
 *
 * Integration obligation (CUR-to-CODEX-004): searchable Sensor selection remains blocked
 * until Codex publishes a browser-authorized Sensor inventory; this module does not invent one.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  NO_STALE_CODES,
  asRecord,
  getInit,
  invalidInput,
  malformed,
  optString,
  readParsed,
  reqBoolean,
  reqEnum,
  reqString,
  reqUuid,
  requireSameId,
  requireSameTenant,
  tenantRoot,
} from './core-api-http.js';

export const MANAGEMENT_ENDPOINT_ADDRESS_TYPES = ['IPV4', 'IPV6', 'FQDN'] as const;
export const MANAGEMENT_ENDPOINT_STATES = ['ACTIVE', 'INACTIVE'] as const;
export const MANAGEMENT_ENDPOINT_SOURCES = ['MANUAL', 'DISCOVERY', 'PROVISIONING'] as const;

export type ManagementEndpointAddressType = (typeof MANAGEMENT_ENDPOINT_ADDRESS_TYPES)[number];
export type ManagementEndpointState = (typeof MANAGEMENT_ENDPOINT_STATES)[number];
export type ManagementEndpointSource = (typeof MANAGEMENT_ENDPOINT_SOURCES)[number];

export interface ManagementEndpointRecord {
  readonly endpointId: string;
  readonly tenantId: string;
  readonly entityId: string;
  readonly addressType: ManagementEndpointAddressType;
  readonly address: string;
  readonly state: ManagementEndpointState;
  readonly source: ManagementEndpointSource;
  readonly primary: boolean;
  readonly createdBy: string | null;
  readonly createdAt: string | null;
  readonly updatedBy: string | null;
  readonly updatedAt: string | null;
}

export type ManagementEndpointListResult =
  | { readonly kind: 'ok'; readonly endpoints: readonly ManagementEndpointRecord[] }
  | CoreFailure;

export type ManagementEndpointPrimaryResult =
  | { readonly kind: 'ok'; readonly endpoint: ManagementEndpointRecord }
  | { readonly kind: 'not-found'; readonly failure: CoreFailure }
  | CoreFailure;

/** Address suitable for ICMP/SNMP assignment target autofill; never invent one. */
export type PrimaryAssignmentTarget =
  | { readonly kind: 'ready'; readonly address: string; readonly addressType: ManagementEndpointAddressType; readonly ipVersion: '4' | '6' | null }
  | { readonly kind: 'unavailable' };

export function managementEndpointsPath(tenantId: string, entityId: string): string {
  if (!isUuid(tenantId) || !isUuid(entityId)) {
    throw new Error('tenantId and entityId must be canonical UUIDs');
  }
  return `${tenantRoot(tenantId)}/entities/${encodeURIComponent(entityId)}/management-endpoints`;
}

export function managementEndpointPrimaryPath(tenantId: string, entityId: string): string {
  return `${managementEndpointsPath(tenantId, entityId)}/primary`;
}

export function parseManagementEndpoint(
  raw: unknown,
  expectedTenantId: string,
  expectedEntityId: string,
): ManagementEndpointRecord {
  const r = asRecord(raw, 'management endpoint');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const entityId = reqUuid(r, 'entityId');
  requireSameId(entityId, expectedEntityId, 'entityId');
  const address = reqString(r, 'address');
  if (address.trim().length === 0) {
    malformed('address must be a non-empty string');
  }
  return {
    endpointId: reqUuid(r, 'endpointId'),
    tenantId,
    entityId,
    addressType: reqEnum(r, 'addressType', MANAGEMENT_ENDPOINT_ADDRESS_TYPES),
    address,
    state: reqEnum(r, 'state', MANAGEMENT_ENDPOINT_STATES),
    source: reqEnum(r, 'source', MANAGEMENT_ENDPOINT_SOURCES),
    primary: reqBoolean(r, 'primary'),
    createdBy: optString(r, 'createdBy'),
    createdAt: optString(r, 'createdAt'),
    updatedBy: optString(r, 'updatedBy'),
    updatedAt: optString(r, 'updatedAt'),
  };
}

/**
 * Autofill only from an ACTIVE primary with a recorded address.
 * Inactive / non-primary / blank address → unavailable (caller leaves target blank).
 */
export function primaryAssignmentTarget(endpoint: ManagementEndpointRecord | null | undefined): PrimaryAssignmentTarget {
  if (!endpoint || endpoint.state !== 'ACTIVE' || !endpoint.primary) {
    return { kind: 'unavailable' };
  }
  const address = endpoint.address.trim();
  if (address.length === 0) {
    return { kind: 'unavailable' };
  }
  const ipVersion = endpoint.addressType === 'IPV4' ? '4' : endpoint.addressType === 'IPV6' ? '6' : null;
  return { kind: 'ready', address, addressType: endpoint.addressType, ipVersion };
}

export async function listManagementEndpoints(
  session: CoreApiSession,
  tenantId: string,
  entityId: string,
  signal?: AbortSignal,
): Promise<ManagementEndpointListResult> {
  if (!isUuid(tenantId) || !isUuid(entityId)) {
    return invalidInput(['tenantId and entityId must be canonical UUIDs']);
  }
  const outcome = await readParsed(
    session,
    managementEndpointsPath(tenantId, entityId),
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => {
      if (!Array.isArray(raw)) malformed('management endpoints must be an array');
      return raw.map((item) => parseManagementEndpoint(item, tenantId, entityId));
    },
  );
  return outcome.state === 'ok' ? { kind: 'ok', endpoints: outcome.value } : outcome.failure;
}

export async function getPrimaryManagementEndpoint(
  session: CoreApiSession,
  tenantId: string,
  entityId: string,
  signal?: AbortSignal,
): Promise<ManagementEndpointPrimaryResult> {
  if (!isUuid(tenantId) || !isUuid(entityId)) {
    return invalidInput(['tenantId and entityId must be canonical UUIDs']);
  }
  const outcome = await readParsed(
    session,
    managementEndpointPrimaryPath(tenantId, entityId),
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => parseManagementEndpoint(raw, tenantId, entityId),
  );
  if (outcome.state === 'ok') {
    return { kind: 'ok', endpoint: outcome.value };
  }
  if (outcome.failure.kind === 'not-found') {
    return { kind: 'not-found', failure: outcome.failure };
  }
  return outcome.failure;
}
