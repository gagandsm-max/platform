/**
 * Platform_17 OP-DAF-HLT-SUMMARY / OP-DAF-HLT-GRID browser path helpers.
 * Tenant-scoped under `/api/v1/tenants/{tenantId}/query/...` (CC-API base).
 */

export const healthSummaryPath = (tenantId: string): string => (
  `/api/v1/tenants/${tenantId}/query/health:summary`
);

export const healthGridPath = (tenantId: string, domain: 'network' | 'infra', limit = 50): string => (
  `/api/v1/tenants/${tenantId}/query/health:grid?domain=${domain}&limit=${limit}`
);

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
