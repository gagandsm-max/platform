/**
 * Tenant site inventory reads (selection / display only).
 * Matches SiteController + SiteResponse at Codex 62e93ac.
 * BrowserApiPaths allowlists GET …/sites and GET …/sites/{siteId}.
 * Create/update remain Core-side; this module does not invent write routes.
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
  optString,
  optUuid,
  parsePage,
  readParsed,
  reqString,
  reqUuid,
  requireSameId,
  requireSameTenant,
  tenantRoot,
} from './core-api-http.js';

export interface SiteRecord {
  readonly siteId: string;
  readonly tenantId: string;
  readonly parentSiteId: string | null;
  readonly name: string;
  readonly description: string | null;
  readonly timezone: string | null;
  readonly createdAt: string | null;
  readonly updatedAt: string | null;
}

export type SiteListResult = { readonly kind: 'ok'; readonly page: Page<SiteRecord> } | CoreFailure;
export type SiteGetResult = { readonly kind: 'ok'; readonly site: SiteRecord } | CoreFailure;

export function sitesPath(tenantId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  return `${tenantRoot(tenantId)}/sites`;
}

export function sitePath(tenantId: string, siteId: string): string {
  if (!isUuid(tenantId) || !isUuid(siteId)) throw new Error('tenantId and siteId must be canonical UUIDs');
  return `${sitesPath(tenantId)}/${encodeURIComponent(siteId)}`;
}

export function listSitesQuery(page: number, limit: number): string {
  if (!Number.isInteger(page) || page < 1) throw new Error('page must be >= 1');
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    throw new Error(`limit must be 1..${PAGE_LIMIT_MAX}`);
  }
  return `page=${page}&limit=${limit}`;
}

function parseSite(raw: unknown, tenantId: string): SiteRecord {
  const body = asRecord(raw, 'site');
  return {
    siteId: reqUuid(body, 'siteId'),
    tenantId: requireSameTenant(body, tenantId),
    parentSiteId: optUuid(body, 'parentSiteId'),
    name: reqString(body, 'name'),
    description: optString(body, 'description'),
    timezone: optString(body, 'timezone'),
    createdAt: optString(body, 'createdAt'),
    updatedAt: optString(body, 'updatedAt'),
  };
}

export async function listSites(
  session: CoreApiSession,
  tenantId: string,
  query: { readonly page?: number; readonly limit?: number } = {},
  signal?: AbortSignal,
): Promise<SiteListResult> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const page = query.page ?? 1;
  const limit = query.limit ?? 50;
  if (!Number.isInteger(page) || page < 1) return invalidInput(['page must be >= 1']);
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    return invalidInput([`limit must be 1..${PAGE_LIMIT_MAX}`]);
  }
  const path = `${sitesPath(tenantId)}?${listSitesQuery(page, limit)}`;
  const outcome = await readParsed(
    session,
    path,
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => parsePage(raw, page, limit, (item) => parseSite(item, tenantId)),
  );
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}

export async function getSite(
  session: CoreApiSession,
  tenantId: string,
  siteId: string,
  signal?: AbortSignal,
): Promise<SiteGetResult> {
  if (!isUuid(tenantId) || !isUuid(siteId)) {
    return invalidInput(['tenantId and siteId must be canonical UUIDs']);
  }
  const outcome = await readParsed(
    session,
    sitePath(tenantId, siteId),
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => {
      const site = parseSite(raw, tenantId);
      requireSameId(site.siteId, siteId, 'site');
      return site;
    },
  );
  return outcome.state === 'ok' ? { kind: 'ok', site: outcome.value } : outcome.failure;
}
