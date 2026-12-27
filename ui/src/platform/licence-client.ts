/**
 * Tenant licence lifecycle (LicenceController / EntitlementAdmissionService.LicenceView).
 * Browser allowlist (composition / Codex backend): GET/POST …/licence, POST …/licence:reconcile.
 * Version precondition is a quoted 64-hex artifact digest — not an integer revision.
 * Never displays signed artifact bytes; never invents usage forecasts.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  asRecord,
  getInit,
  invalidInput,
  jsonMutationInit,
  malformed,
  readParsed,
  reqBoolean,
  reqInteger,
  reqString,
  requireSameTenant,
  tenantRoot,
} from './core-api-http.js';

const STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

export interface LicenceMeterUsage {
  readonly meterKey: string;
  readonly unit: string;
  readonly licensed: number | null;
  readonly unlimited: boolean;
  readonly used: number;
}

export interface LicenceView {
  readonly tenantId: string;
  readonly state: string;
  readonly version: string;
  readonly expiryAt: string | null;
  readonly graceUntil: string | null;
  readonly withinActivationValidity: boolean;
  readonly withinPollingValidity: boolean;
  readonly meters: readonly LicenceMeterUsage[];
  readonly unreconciledEntities: number;
  readonly authorityCode: string | null;
  readonly etag: string | null;
}

export type LicenceResult<T> = { readonly kind: 'ok'; readonly value: T } | CoreFailure;

export function isLicenceFailure<T>(result: LicenceResult<T>): result is CoreFailure {
  return (result as { kind: string }).kind !== 'ok';
}

export function licencePath(tenantId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  return `${tenantRoot(tenantId)}/licence`;
}

export function licenceReconcilePath(tenantId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  return `${tenantRoot(tenantId)}/licence:reconcile`;
}

/** Core requires If-Match: "<64-hex>"; rejects *, weak tags, and integer revisions. */
export function quoteLicenceVersion(version: string): string {
  const normalized = version.trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(normalized)) {
    throw new Error('licence version must be a 64-hex digest');
  }
  return `"${normalized}"`;
}

function parseLicenceVersion(etag: string | null, bodyVersion: string): string {
  if (/^[0-9a-f]{64}$/i.test(bodyVersion)) {
    return bodyVersion.toLowerCase();
  }
  if (etag) {
    const m = etag.trim().match(/^"([0-9a-f]{64})"$/i);
    if (m) return m[1].toLowerCase();
  }
  malformed('licence version must be a 64-hex digest');
}

function parseMeter(raw: unknown): LicenceMeterUsage {
  const body = asRecord(raw, 'licence meter');
  const licensedRaw = body.licensed;
  let licensed: number | null = null;
  if (licensedRaw !== null && licensedRaw !== undefined) {
    licensed = reqInteger(body, 'licensed', 0);
  }
  return {
    meterKey: reqString(body, 'meterKey'),
    unit: reqString(body, 'unit'),
    licensed,
    unlimited: reqBoolean(body, 'unlimited'),
    used: reqInteger(body, 'used', 0),
  };
}

export function parseLicenceView(raw: unknown, expectedTenantId: string, etag: string | null): LicenceView {
  const body = asRecord(raw, 'licence view');
  const tenantId = requireSameTenant(body, expectedTenantId);
  const version = parseLicenceVersion(etag, reqString(body, 'version'));
  const metersRaw = body.meters;
  if (!Array.isArray(metersRaw)) malformed('meters must be an array');
  const authority = body.authorityCode;
  return {
    tenantId,
    state: reqString(body, 'state'),
    version,
    expiryAt: body.expiryAt == null || body.expiryAt === '' ? null : reqString(body, 'expiryAt'),
    graceUntil: body.graceUntil == null || body.graceUntil === '' ? null : reqString(body, 'graceUntil'),
    withinActivationValidity: reqBoolean(body, 'withinActivationValidity'),
    withinPollingValidity: reqBoolean(body, 'withinPollingValidity'),
    meters: metersRaw.map(parseMeter),
    unreconciledEntities: reqInteger(body, 'unreconciledEntities', 0),
    authorityCode: authority == null || authority === '' ? null : reqString(body, 'authorityCode'),
    etag: etag && etag.length > 0 ? etag : quoteLicenceVersion(version),
  };
}

export async function getLicence(
  session: CoreApiSession,
  tenantId: string,
  signal?: AbortSignal,
): Promise<LicenceResult<LicenceView>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const outcome = await readParsed(
    session,
    licencePath(tenantId),
    getInit(signal),
    200,
    STALE_CODES,
    (raw, response) => parseLicenceView(raw, tenantId, response.headers.get('etag')),
  );
  if (outcome.state !== 'ok') return outcome.failure;
  return { kind: 'ok', value: outcome.value };
}

export async function loadLicenceArtifact(
  session: CoreApiSession,
  tenantId: string,
  artifact: string,
  expectedVersion: string,
  signal?: AbortSignal,
): Promise<LicenceResult<LicenceView>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const trimmed = artifact.trim();
  if (trimmed.length === 0) return invalidInput(['Signed licence artifact is required']);
  let ifMatch: string;
  try {
    ifMatch = quoteLicenceVersion(expectedVersion);
  } catch {
    return invalidInput(['expectedVersion must be a 64-hex licence digest']);
  }
  const outcome = await readParsed(
    session,
    licencePath(tenantId),
    jsonMutationInit('POST', JSON.stringify({ artifact: trimmed }), { 'If-Match': ifMatch }, signal),
    200,
    STALE_CODES,
    (raw, response) => parseLicenceView(raw, tenantId, response.headers.get('etag')),
  );
  if (outcome.state !== 'ok') return outcome.failure;
  return { kind: 'ok', value: outcome.value };
}

export async function reconcileLicenceAssignment(
  session: CoreApiSession,
  tenantId: string,
  entityId: string,
  reason: string,
  expectedVersion: string,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<LicenceResult<LicenceView>> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  if (!isUuid(entityId)) return invalidInput(['entityId must be a canonical UUID']);
  const trimmedReason = reason.trim();
  if (trimmedReason.length === 0) return invalidInput(['A reason is required to reconcile licence usage']);
  const key = idempotencyKey.trim();
  if (key.length === 0) return invalidInput(['Idempotency-Key is required']);
  let ifMatch: string;
  try {
    ifMatch = quoteLicenceVersion(expectedVersion);
  } catch {
    return invalidInput(['expectedVersion must be a 64-hex licence digest']);
  }
  const outcome = await readParsed(
    session,
    licenceReconcilePath(tenantId),
    jsonMutationInit(
      'POST',
      JSON.stringify({ entityId, reason: trimmedReason }),
      { 'If-Match': ifMatch, 'Idempotency-Key': key },
      signal,
    ),
    200,
    STALE_CODES,
    (raw, response) => parseLicenceView(raw, tenantId, response.headers.get('etag')),
  );
  if (outcome.state !== 'ok') return outcome.failure;
  return { kind: 'ok', value: outcome.value };
}
