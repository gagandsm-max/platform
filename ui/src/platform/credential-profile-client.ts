/**
 * Credential profile metadata and write-only SNMP material over the browser-allowlisted routes.
 * Material is serialized only inside the request call and is never returned, stored or logged.
 * Responses are parsed through an explicit metadata allowlist: any field outside it, including
 * secret-like fields, rejects the whole response instead of surfacing it.
 * Material rules mirror SnmpCredentialMaterial.validate and CredentialProfileService.validate.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  CoreResponseError,
  asRecord,
  contextMismatch,
  getInit,
  hasNoStore,
  invalidInput,
  isPositiveSafeInteger,
  isRecord,
  jsonMutationInit,
  malformed,
  parseQuotedRevision,
  quoteRevision,
  readParsed,
  reqEnum,
  reqInteger,
  reqString,
  reqUuid,
  requireSameId,
  requireSameTenant,
  requireUuid,
  tenantRoot,
} from './core-api-http.js';

export const CREDENTIAL_LIST_LIMIT_MAX = 100;
export const CREDENTIAL_LIST_OFFSET_MAX = 100_000;
export const CREDENTIAL_PROFILE_STATUSES = ['ACTIVE', 'REVOKED'] as const;
export const SNMP_VERSIONS = ['1', '2c', '3'] as const;
export const SNMP_SECURITY_LEVELS = ['NO_AUTH_NO_PRIV', 'AUTH_NO_PRIV', 'AUTH_PRIV'] as const;
export const SNMP_AUTH_PROTOCOLS = ['MD5', 'SHA1', 'SHA224', 'SHA256', 'SHA384', 'SHA512'] as const;
export const SNMP_PRIVACY_PROTOCOLS = ['DES', 'AES', 'AES192', 'AES256', 'AES192C', 'AES256C'] as const;
export const SNMP_WEAK_AUTH_PROTOCOLS = ['MD5', 'SHA1'] as const;
export const SNMP_WEAK_PRIVACY_PROTOCOLS = ['DES'] as const;
export const SNMP_SECRET_MIN_LENGTH = 8;
export const SNMP_MATERIAL_TEXT_MAX = 1024;
export const SNMP_USERNAME_MAX = 64;
export const CREDENTIAL_DISPLAY_NAME_MAX = 255;
export const CREDENTIAL_SENSOR_SCOPE_MAX = 256;
export const CREDENTIAL_SENSOR_ID_MAX = 128;

const STALE_CODES: ReadonlySet<string> = new Set(['CREDENTIAL_REVISION_CONFLICT']);

const PROFILE_FIELDS: ReadonlySet<string> = new Set([
  'profileId', 'tenantId', 'type', 'displayName', 'status', 'revision',
  'allowedSensorIds', 'nonsecretParameters', 'createdBy', 'updatedAt',
]);

const PUBLIC_PARAMETER_FIELDS: ReadonlySet<string> = new Set([
  'version', 'legacyAcknowledged', 'username', 'securityLevel', 'authProtocol', 'privacyProtocol', 'contextName',
]);

export type SnmpMaterialField =
  | 'community'
  | 'username'
  | 'securityLevel'
  | 'authProtocol'
  | 'authSecret'
  | 'privacyProtocol'
  | 'privacySecret'
  | 'contextName';

export interface SnmpCredentialMaterialInput {
  readonly version: string;
  readonly community?: string | null;
  readonly username?: string | null;
  readonly securityLevel?: string | null;
  readonly authProtocol?: string | null;
  readonly authSecret?: string | null;
  readonly privacyProtocol?: string | null;
  readonly privacySecret?: string | null;
  readonly contextName?: string | null;
  readonly legacyAcknowledged?: boolean;
}

export interface CredentialWriteInput {
  readonly displayName: string;
  readonly allowedSensorIds: readonly string[];
  readonly material: SnmpCredentialMaterialInput;
}

export interface CredentialPublicParameters {
  readonly version: string | null;
  readonly legacyAcknowledged: boolean | null;
  readonly username: string | null;
  readonly securityLevel: string | null;
  readonly authProtocol: string | null;
  readonly privacyProtocol: string | null;
  readonly contextName: string | null;
}

export interface CredentialProfileRecord {
  readonly profileId: string;
  readonly tenantId: string;
  readonly type: string;
  readonly displayName: string;
  readonly status: (typeof CREDENTIAL_PROFILE_STATUSES)[number];
  readonly revision: number;
  readonly allowedSensorIds: readonly string[];
  readonly nonsecretParameters: CredentialPublicParameters;
  readonly createdBy: string | null;
  readonly updatedAt: string | null;
}

export interface SnmpMaterialRequirements {
  readonly required: readonly SnmpMaterialField[];
  readonly optional: readonly SnmpMaterialField[];
  readonly forbidden: readonly SnmpMaterialField[];
  readonly legacyAcknowledgedRequired: boolean | 'when-weak-algorithm';
}

export type CredentialListResult =
  | { readonly kind: 'ok'; readonly profiles: readonly CredentialProfileRecord[]; readonly noStore: boolean }
  | CoreFailure;
export type CredentialGetResult =
  | { readonly kind: 'ok'; readonly profile: CredentialProfileRecord; readonly etagRevision: number | null; readonly noStore: boolean }
  | CoreFailure;
export type CredentialMutationResult<K extends 'created' | 'rotated' | 'revoked'> =
  | { readonly kind: K; readonly profile: CredentialProfileRecord; readonly etagRevision: number | null }
  | CoreFailure;

export function credentialProfilesPath(tenantId: string): string {
  return `${tenantRoot(tenantId)}/credential-profiles`;
}

function listWindowIssues(limit: number, offset: number): string[] {
  const issues: string[] = [];
  if (!Number.isInteger(limit) || limit < 1 || limit > CREDENTIAL_LIST_LIMIT_MAX) {
    issues.push(`limit must be an integer from 1 to ${CREDENTIAL_LIST_LIMIT_MAX}`);
  }
  if (!Number.isInteger(offset) || offset < 0 || offset > CREDENTIAL_LIST_OFFSET_MAX) {
    issues.push(`offset must be an integer from 0 to ${CREDENTIAL_LIST_OFFSET_MAX}`);
  }
  return issues;
}

export function credentialProfileListPath(tenantId: string, limit: number, offset: number): string {
  const issues = listWindowIssues(limit, offset);
  if (issues.length > 0) {
    throw new Error(issues.join('; '));
  }
  return `${credentialProfilesPath(tenantId)}?limit=${limit}&offset=${offset}`;
}

export function credentialProfilePath(tenantId: string, profileId: string): string {
  requireUuid('profileId', profileId);
  return `${credentialProfilesPath(tenantId)}/${encodeURIComponent(profileId)}`;
}

export function credentialProfileRotatePath(tenantId: string, profileId: string): string {
  return `${credentialProfilePath(tenantId, profileId)}:rotate`;
}

export function credentialProfileRevokePath(tenantId: string, profileId: string): string {
  return `${credentialProfilePath(tenantId, profileId)}:revoke`;
}

const ALL_FIELDS: readonly SnmpMaterialField[] = [
  'community', 'username', 'securityLevel', 'authProtocol', 'authSecret', 'privacyProtocol', 'privacySecret', 'contextName',
];

function requirements(
  required: readonly SnmpMaterialField[],
  optional: readonly SnmpMaterialField[],
  legacyAcknowledgedRequired: boolean | 'when-weak-algorithm',
): SnmpMaterialRequirements {
  const forbidden = ALL_FIELDS.filter((f) => !required.includes(f) && !optional.includes(f));
  return { required, optional, forbidden, legacyAcknowledgedRequired };
}

export function snmpMaterialRequirements(version: string, securityLevel?: string | null): SnmpMaterialRequirements {
  if (version === '1' || version === '2c') {
    return requirements(['community'], [], true);
  }
  if (version !== '3') {
    return requirements([], [], true);
  }
  switch (securityLevel) {
    case 'AUTH_PRIV':
      return requirements(
        ['username', 'securityLevel', 'authProtocol', 'authSecret', 'privacyProtocol', 'privacySecret'],
        ['contextName'],
        'when-weak-algorithm',
      );
    case 'AUTH_NO_PRIV':
      return requirements(['username', 'securityLevel', 'authProtocol', 'authSecret'], ['privacyProtocol', 'contextName'], true);
    case 'NO_AUTH_NO_PRIV':
      return requirements(['username', 'securityLevel'], ['authProtocol', 'privacyProtocol', 'contextName'], true);
    default:
      return requirements(['username', 'securityLevel'], [], true);
  }
}

export function legacyAcknowledgementRequired(material: Pick<SnmpCredentialMaterialInput, 'version' | 'securityLevel' | 'authProtocol' | 'privacyProtocol'>): boolean {
  if (material.version !== '3') {
    return true;
  }
  if (material.securityLevel !== 'AUTH_PRIV') {
    return true;
  }
  return (SNMP_WEAK_AUTH_PROTOCOLS as readonly string[]).includes(material.authProtocol ?? '')
    || (SNMP_WEAK_PRIVACY_PROTOCOLS as readonly string[]).includes(material.privacyProtocol ?? '');
}

function badText(value: string | null | undefined): boolean {
  return value != null
    && (value.length > SNMP_MATERIAL_TEXT_MAX || /[\u0000\r\n]/.test(value));
}

export function validateSnmpMaterial(material: SnmpCredentialMaterialInput | null | undefined): string[] {
  if (!material || typeof material !== 'object') {
    return ['material is required'];
  }
  const issues: string[] = [];
  const m = material;
  if (!(SNMP_VERSIONS as readonly string[]).includes(m.version)) {
    return ['material.version must be 1, 2c or 3'];
  }
  for (const field of ['community', 'username', 'authSecret', 'privacySecret', 'contextName'] as const) {
    if (badText(m[field])) issues.push(`material.${field} must be at most ${SNMP_MATERIAL_TEXT_MAX} characters without line breaks`);
  }
  const ack = m.legacyAcknowledged === true;
  if (m.version !== '3') {
    if (m.community == null || m.community.length === 0) issues.push('material.community is required for SNMP v1/v2c');
    for (const field of ['username', 'authSecret', 'privacySecret', 'securityLevel', 'authProtocol', 'privacyProtocol', 'contextName'] as const) {
      if (m[field] != null) issues.push(`material.${field} is not accepted for SNMP v1/v2c`);
    }
    if (!ack) issues.push('legacy SNMP v1/v2c requires legacyAcknowledged');
    return issues;
  }
  if (m.community != null) issues.push('material.community is not accepted for SNMPv3');
  if (m.username == null || m.username.trim().length === 0 || m.username.length > SNMP_USERNAME_MAX) {
    issues.push(`material.username must contain 1..${SNMP_USERNAME_MAX} characters`);
  }
  if (!(SNMP_SECURITY_LEVELS as readonly string[]).includes(m.securityLevel ?? '')) {
    issues.push('material.securityLevel must be NO_AUTH_NO_PRIV, AUTH_NO_PRIV or AUTH_PRIV');
    return issues;
  }
  const auth = m.securityLevel !== 'NO_AUTH_NO_PRIV';
  const privacy = m.securityLevel === 'AUTH_PRIV';
  if (auth) {
    if (!(SNMP_AUTH_PROTOCOLS as readonly string[]).includes(m.authProtocol ?? '')) issues.push('material.authProtocol is not supported');
    if (m.authSecret == null || m.authSecret.length < SNMP_SECRET_MIN_LENGTH) {
      issues.push(`material.authSecret must be at least ${SNMP_SECRET_MIN_LENGTH} characters`);
    }
  } else if (m.authSecret != null || (m.authProtocol != null && m.authProtocol !== 'NONE')) {
    issues.push('authentication fields are not accepted for NO_AUTH_NO_PRIV');
  }
  if (privacy) {
    if (!(SNMP_PRIVACY_PROTOCOLS as readonly string[]).includes(m.privacyProtocol ?? '')) issues.push('material.privacyProtocol is not supported');
    if (m.privacySecret == null || m.privacySecret.length < SNMP_SECRET_MIN_LENGTH) {
      issues.push(`material.privacySecret must be at least ${SNMP_SECRET_MIN_LENGTH} characters`);
    }
  } else if (m.privacySecret != null || (m.privacyProtocol != null && m.privacyProtocol !== 'NONE')) {
    issues.push('privacy fields are only accepted for AUTH_PRIV');
  }
  if (legacyAcknowledgementRequired(m) && !ack) {
    issues.push('this security level or algorithm is legacy and requires legacyAcknowledged');
  }
  return issues;
}

export function validateCredentialWrite(input: CredentialWriteInput): string[] {
  const issues: string[] = [];
  const name = input?.displayName;
  if (typeof name !== 'string' || name.trim().length === 0 || name.length > CREDENTIAL_DISPLAY_NAME_MAX
    || [...name].some((c) => c.charCodeAt(0) < 32)) {
    issues.push(`displayName must contain 1..${CREDENTIAL_DISPLAY_NAME_MAX} printable characters`);
  }
  const sensors = input?.allowedSensorIds;
  if (!Array.isArray(sensors) || sensors.length === 0 || sensors.length > CREDENTIAL_SENSOR_SCOPE_MAX) {
    issues.push(`allowedSensorIds must list 1..${CREDENTIAL_SENSOR_SCOPE_MAX} Sensors`);
  } else if (sensors.some((s) => typeof s !== 'string' || s.trim().length === 0 || s.length > CREDENTIAL_SENSOR_ID_MAX)) {
    issues.push(`allowedSensorIds entries must be non-blank and at most ${CREDENTIAL_SENSOR_ID_MAX} characters`);
  }
  issues.push(...validateSnmpMaterial(input?.material));
  return issues;
}

function serializeWrite(input: CredentialWriteInput): string {
  const m = input.material;
  const material: Record<string, unknown> = { version: m.version, legacyAcknowledged: m.legacyAcknowledged === true };
  for (const field of ALL_FIELDS) {
    const value = m[field];
    if (value != null) material[field] = value;
  }
  return JSON.stringify({ displayName: input.displayName, allowedSensorIds: [...input.allowedSensorIds], material });
}

function rejectNonAllowlisted(raw: Record<string, unknown>, allowed: ReadonlySet<string>): void {
  for (const key of Object.keys(raw)) {
    if (!allowed.has(key)) {
      throw new CoreResponseError('SECRET_FIELD_PRESENT', 'credential response contains a field outside the metadata allowlist');
    }
  }
}

function optParam(raw: Record<string, unknown>, field: string): string | null {
  const value = raw[field];
  if (value == null) return null;
  if (typeof value !== 'string') malformed(`nonsecretParameters.${field} must be a string`);
  return value;
}

function parsePublicParameters(raw: unknown): CredentialPublicParameters {
  if (raw == null) {
    return { version: null, legacyAcknowledged: null, username: null, securityLevel: null, authProtocol: null, privacyProtocol: null, contextName: null };
  }
  if (!isRecord(raw)) malformed('nonsecretParameters must be an object');
  rejectNonAllowlisted(raw, PUBLIC_PARAMETER_FIELDS);
  const ack = raw.legacyAcknowledged;
  if (ack != null && typeof ack !== 'boolean') malformed('nonsecretParameters.legacyAcknowledged must be boolean');
  return {
    version: optParam(raw, 'version'),
    legacyAcknowledged: typeof ack === 'boolean' ? ack : null,
    username: optParam(raw, 'username'),
    securityLevel: optParam(raw, 'securityLevel'),
    authProtocol: optParam(raw, 'authProtocol'),
    privacyProtocol: optParam(raw, 'privacyProtocol'),
    contextName: optParam(raw, 'contextName'),
  };
}

export function parseCredentialProfile(raw: unknown, expectedTenantId: string): CredentialProfileRecord {
  const r = asRecord(raw, 'credential profile');
  rejectNonAllowlisted(r, PROFILE_FIELDS);
  const nonsecretParameters = parsePublicParameters(r.nonsecretParameters);
  const profileId = reqUuid(r, 'profileId');
  const tenantId = requireSameTenant(r, expectedTenantId);
  const sensors = r.allowedSensorIds;
  if (!Array.isArray(sensors) || sensors.some((s) => typeof s !== 'string')) {
    malformed('allowedSensorIds must be an array of strings');
  }
  const createdBy = r.createdBy;
  const updatedAt = r.updatedAt;
  if (createdBy != null && typeof createdBy !== 'string') malformed('createdBy must be a string');
  if (updatedAt != null && typeof updatedAt !== 'string') malformed('updatedAt must be a string');
  return {
    profileId,
    tenantId,
    type: reqString(r, 'type'),
    displayName: reqString(r, 'displayName'),
    status: reqEnum(r, 'status', CREDENTIAL_PROFILE_STATUSES),
    revision: reqInteger(r, 'revision', 1),
    allowedSensorIds: [...sensors] as string[],
    nonsecretParameters,
    createdBy: (createdBy as string | null | undefined) ?? null,
    updatedAt: (updatedAt as string | null | undefined) ?? null,
  };
}

function parseWithEtag(raw: unknown, response: Response, tenantId: string, profileId: string | null): { profile: CredentialProfileRecord; etagRevision: number | null } {
  const profile = parseCredentialProfile(raw, tenantId);
  if (profileId !== null) requireSameId(profile.profileId, profileId, 'credential profile');
  const etag = response.headers.get('etag');
  const etagRevision = parseQuotedRevision(etag);
  if (etag !== null && etagRevision !== profile.revision) {
    contextMismatch('ETag revision does not match the profile revision');
  }
  return { profile, etagRevision };
}

export async function listCredentialProfiles(
  session: CoreApiSession,
  tenantId: string,
  window: { readonly limit: number; readonly offset: number },
  signal?: AbortSignal,
): Promise<CredentialListResult> {
  const issues = listWindowIssues(window.limit, window.offset);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, credentialProfileListPath(tenantId, window.limit, window.offset), getInit(signal), 200,
    STALE_CODES, (raw) => {
      if (!Array.isArray(raw)) malformed('credential profile list must be a JSON array');
      if (raw.length > window.limit) contextMismatch('credential profile list exceeds the requested limit');
      return raw.map((item) => parseCredentialProfile(item, tenantId));
    });
  return outcome.state === 'ok' ? { kind: 'ok', profiles: outcome.value, noStore: hasNoStore(outcome.response) } : outcome.failure;
}

export async function getCredentialProfile(
  session: CoreApiSession,
  tenantId: string,
  profileId: string,
  signal?: AbortSignal,
): Promise<CredentialGetResult> {
  if (!isUuid(tenantId) || !isUuid(profileId)) return invalidInput(['tenantId and profileId must be canonical UUIDs']);
  const outcome = await readParsed(session, credentialProfilePath(tenantId, profileId), getInit(signal), 200, STALE_CODES,
    (raw, response) => parseWithEtag(raw, response, tenantId, profileId));
  return outcome.state === 'ok'
    ? { kind: 'ok', profile: outcome.value.profile, etagRevision: outcome.value.etagRevision, noStore: hasNoStore(outcome.response) }
    : outcome.failure;
}

export async function createCredentialProfile(
  session: CoreApiSession,
  tenantId: string,
  input: CredentialWriteInput,
  signal?: AbortSignal,
): Promise<CredentialMutationResult<'created'>> {
  const issues = validateCredentialWrite(input);
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);
  const outcome = await readParsed(session, credentialProfilesPath(tenantId), jsonMutationInit('POST', serializeWrite(input), {}, signal),
    201, STALE_CODES, (raw, response) => parseWithEtag(raw, response, tenantId, null));
  return outcome.state === 'ok' ? { kind: 'created', profile: outcome.value.profile, etagRevision: outcome.value.etagRevision } : outcome.failure;
}

export async function rotateCredentialProfile(
  session: CoreApiSession,
  tenantId: string,
  profileId: string,
  expectedRevision: number,
  input: CredentialWriteInput,
  signal?: AbortSignal,
): Promise<CredentialMutationResult<'rotated'>> {
  const issues = validateCredentialWrite(input);
  if (!isUuid(tenantId) || !isUuid(profileId)) issues.push('tenantId and profileId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedRevision)) issues.push('expectedRevision must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const init = jsonMutationInit('POST', serializeWrite(input), { 'If-Match': quoteRevision(expectedRevision) }, signal);
  const outcome = await readParsed(session, credentialProfileRotatePath(tenantId, profileId), init, 200, STALE_CODES,
    (raw, response) => parseWithEtag(raw, response, tenantId, profileId));
  return outcome.state === 'ok' ? { kind: 'rotated', profile: outcome.value.profile, etagRevision: outcome.value.etagRevision } : outcome.failure;
}

export async function revokeCredentialProfile(
  session: CoreApiSession,
  tenantId: string,
  profileId: string,
  expectedRevision: number,
  signal?: AbortSignal,
): Promise<CredentialMutationResult<'revoked'>> {
  const issues: string[] = [];
  if (!isUuid(tenantId) || !isUuid(profileId)) issues.push('tenantId and profileId must be canonical UUIDs');
  if (!isPositiveSafeInteger(expectedRevision)) issues.push('expectedRevision must be a positive integer');
  if (issues.length > 0) return invalidInput(issues);
  const init = jsonMutationInit('POST', undefined, { 'If-Match': quoteRevision(expectedRevision) }, signal);
  const outcome = await readParsed(session, credentialProfileRevokePath(tenantId, profileId), init, 200, STALE_CODES,
    (raw, response) => parseWithEtag(raw, response, tenantId, profileId));
  return outcome.state === 'ok' ? { kind: 'revoked', profile: outcome.value.profile, etagRevision: outcome.value.etagRevision } : outcome.failure;
}

export function isProfileUsable(profile: CredentialProfileRecord): boolean {
  return profile.status === 'ACTIVE';
}
