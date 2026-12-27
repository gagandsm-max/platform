/**
 * Platform_17 OP-ALERT-LIST/GET browser path helpers (CC-API tenant base).
 */

export type AlertListFilters = {
  readonly state?: string;
  readonly severity?: string;
  readonly confidence?: string;
  readonly entity?: string;
  readonly policy?: string;
  readonly assignee?: string;
  readonly overlay?: string;
  readonly cursor?: string;
  readonly limit?: number;
};

export const alertListPath = (tenantId: string, filters: AlertListFilters = {}): string => {
  const params = new URLSearchParams();
  if (filters.state) {
    params.set('state', filters.state);
  }
  if (filters.severity) {
    params.set('severity', filters.severity);
  }
  if (filters.confidence) {
    params.set('confidence', filters.confidence);
  }
  if (filters.entity) {
    params.set('entity', filters.entity);
  }
  if (filters.policy) {
    params.set('policy', filters.policy);
  }
  if (filters.assignee) {
    params.set('assignee', filters.assignee);
  }
  if (filters.overlay) {
    params.set('overlay', filters.overlay);
  }
  if (filters.cursor) {
    params.set('cursor', filters.cursor);
  }
  params.set('limit', String(filters.limit ?? 50));
  const query = params.toString();
  return `/api/v1/tenants/${encodeURIComponent(tenantId)}/alerts?${query}`;
};

export const alertDetailPath = (tenantId: string, alertId: string): string => (
  `/api/v1/tenants/${encodeURIComponent(tenantId)}/alerts/${encodeURIComponent(alertId)}`
);

export type AlertQueryReadiness =
  | { readonly status: 'ready' }
  | { readonly status: 'not-implemented' }
  | { readonly status: 'unauthorized' }
  | { readonly status: 'forbidden' }
  | { readonly status: 'unavailable' };

export async function probeAlertQueryReadiness(
  transport: (path: string, init?: { method?: string }) => Promise<Response>,
  tenantId: string,
): Promise<AlertQueryReadiness> {
  if (!tenantId) {
    return { status: 'unavailable' };
  }
  try {
    const response = await transport(alertListPath(tenantId, { limit: 1 }), { method: 'GET' });
    if (response.status === 401) {
      return { status: 'unauthorized' };
    }
    if (response.status === 403) {
      return { status: 'forbidden' };
    }
    if (response.status === 404 || response.status === 501) {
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
