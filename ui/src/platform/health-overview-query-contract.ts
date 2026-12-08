/**
 * Platform_17 OP-DAF-HLT-SUMMARY / OP-DAF-HLT-GRID browser path helpers.
 * Tenant-scoped under `/api/v1/tenants/{tenantId}/query/...` (CC-API base).
 *
 * H9 (OI Inc5 / HealthQueryService): at most one of site_id, group_id, service_id.
 * region_id is rejected by Core with VALIDATION_FAILED until region inventory is modeled —
 * this helper never emits region_id.
 */

export type HealthQueryDomain = 'network' | 'infra';

export type HealthQueryScope =
  | { readonly kind: 'tenant' }
  | { readonly kind: 'site'; readonly siteId: string }
  | { readonly kind: 'group'; readonly groupId: string }
  | { readonly kind: 'service'; readonly serviceId: string };

const UUID_RE = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

/** Query keys that participate in H9 health scope (region_id is rejected, never written). */
export const HEALTH_QUERY_SCOPE_PARAM_KEYS = ['site_id', 'group_id', 'service_id', 'region_id'] as const;

function requireUuid(value: string, field: string): string {
  if (!UUID_RE.test(value)) {
    throw new Error(`${field} must be a canonical UUID`);
  }
  return value;
}

export function stripHealthQueryScopeParams(params: URLSearchParams): void {
  for (const key of HEALTH_QUERY_SCOPE_PARAM_KEYS) {
    params.delete(key);
  }
}

/** Replace exclusive H9 scope params; preserves unrelated query keys (tabs, etc.). Never emits region_id. */
export function applyHealthQueryScopeToSearchParams(
  params: URLSearchParams,
  scope: HealthQueryScope = { kind: 'tenant' },
): void {
  stripHealthQueryScopeParams(params);
  appendHealthQueryScope(params, scope);
}

/** Build a pathname + search href for workspace navigation with an exclusive health scope. */
export function pathnameWithHealthQueryScope(
  pathname: string,
  scope: HealthQueryScope = { kind: 'tenant' },
  existingSearch: string = '',
): string {
  const raw = existingSearch.startsWith('?') ? existingSearch.slice(1) : existingSearch;
  const params = new URLSearchParams(raw);
  applyHealthQueryScopeToSearchParams(params, scope);
  const query = params.toString();
  return query ? `${pathname}?${query}` : pathname;
}

export function appendHealthQueryScope(params: URLSearchParams, scope: HealthQueryScope = { kind: 'tenant' }): void {
  switch (scope.kind) {
    case 'tenant':
      return;
    case 'site':
      params.set('site_id', requireUuid(scope.siteId, 'site_id'));
      return;
    case 'group':
      params.set('group_id', requireUuid(scope.groupId, 'group_id'));
      return;
    case 'service':
      params.set('service_id', requireUuid(scope.serviceId, 'service_id'));
      return;
    default: {
      const _exhaustive: never = scope;
      throw new Error(`unsupported health query scope: ${JSON.stringify(_exhaustive)}`);
    }
  }
}

export const healthSummaryPath = (
  tenantId: string,
  scope: HealthQueryScope = { kind: 'tenant' },
): string => {
  const params = new URLSearchParams();
  appendHealthQueryScope(params, scope);
  const query = params.toString();
  return `/api/v1/tenants/${tenantId}/query/health:summary${query ? `?${query}` : ''}`;
};

export const healthGridPath = (
  tenantId: string,
  domain: HealthQueryDomain,
  limit = 50,
  scope: HealthQueryScope = { kind: 'tenant' },
): string => {
  if (domain !== 'network' && domain !== 'infra') {
    throw new Error('domain must be network or infra');
  }
  if (!Number.isInteger(limit) || limit < 1 || limit > 200) {
    throw new Error('limit must be 1..200');
  }
  const params = new URLSearchParams();
  params.set('domain', domain);
  params.set('limit', String(limit));
  appendHealthQueryScope(params, scope);
  return `/api/v1/tenants/${tenantId}/query/health:grid?${params.toString()}`;
};

export type HealthQueryReadiness =
  | { readonly status: 'ready' }
  | { readonly status: 'not-implemented' }
  | { readonly status: 'unauthorized' }
  | { readonly status: 'forbidden' }
  | { readonly status: 'unavailable' };

export async function probeHealthQueryReadiness(
  transport: (path: string, init?: { method?: string }) => Promise<Response>,
  tenantId: string,
): Promise<HealthQueryReadiness> {
  if (!tenantId) {
    return { status: 'unavailable' };
  }
  try {
    const response = await transport(healthSummaryPath(tenantId), { method: 'GET' });
    if (response.status === 401) {
      return { status: 'unauthorized' };
    }
    if (response.status === 403 || response.status === 404) {
      // 404 may be concealment for missing health.read — treat as forbidden for binding.
      return response.status === 404 ? { status: 'not-implemented' } : { status: 'forbidden' };
    }
    if (response.status === 501) {
      return { status: 'not-implemented' };
    }
    if (!response.ok) {
      return { status: 'unavailable' };
    }
    return { status: 'ready' };
  } catch {
    return { status: 'unavailable' };
  }
}

/**
 * Parse exclusive H9 scope from browser/search params.
 * - At most one of site_id | group_id | service_id.
 * - region_id is never accepted (Core VALIDATION_FAILED).
 * - Multiple exclusive params → throw (fail closed; do not guess).
 */
export function parseHealthQueryScope(
  params: URLSearchParams | Record<string, string | null | undefined>,
): HealthQueryScope {
  const get = (key: string): string | null => {
    if (params instanceof URLSearchParams) {
      const value = params.get(key);
      return value && value.trim() ? value.trim() : null;
    }
    const value = params[key];
    return typeof value === 'string' && value.trim() ? value.trim() : null;
  };

  if (get('region_id')) {
    throw new Error('region_id is not a supported health query scope');
  }

  const siteId = get('site_id');
  const groupId = get('group_id');
  const serviceId = get('service_id');
  const present = [siteId, groupId, serviceId].filter((v) => v != null);
  if (present.length > 1) {
    throw new Error('health query scope must be exclusive: site_id | group_id | service_id');
  }
  if (siteId) {
    return { kind: 'site', siteId: requireUuid(siteId, 'site_id') };
  }
  if (groupId) {
    return { kind: 'group', groupId: requireUuid(groupId, 'group_id') };
  }
  if (serviceId) {
    return { kind: 'service', serviceId: requireUuid(serviceId, 'service_id') };
  }
  return { kind: 'tenant' };
}
