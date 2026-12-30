/**
 * Bounded Core inventory reads for the Stage 1 device list.
 * Uses same-origin /api. Does not invent rows, tenant ids, or health.
 * Core remains the authorization authority. A 401/404 is not an empty estate.
 */

import { currentAccessToken } from './oidc-session.js';

export type ReadFailureKind = 'unauthorized' | 'not-found' | 'unavailable' | 'invalid';

export interface TenantChoice {
  readonly tenantId: string;
  readonly name: string;
}

export interface DeviceRow {
  readonly entityId: string;
  readonly displayName: string;
  readonly entityType: string;
  readonly lifecycleState: string;
  readonly criticality: string | null;
  readonly lastSeenAt: string | null;
}

export interface PageSlice<T> {
  readonly items: readonly T[];
  readonly page: number;
  readonly limit: number;
  readonly total: number;
  readonly hasMore: boolean;
}

export type ReadResult<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly kind: ReadFailureKind; readonly message: string };

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export const isUuid = (value: string): boolean => UUID_RE.test(value);
const PAGE_LIMIT = 50;

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const readString = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;

const readUuid = (value: unknown): string | null => {
  const text = readString(value);
  return text && UUID_RE.test(text) ? text : null;
};

export const classifyStatus = (status: number): ReadFailureKind | null => {
  if (status === 401) return 'unauthorized';
  if (status === 403 || status === 404) return 'not-found';
  if (status >= 200 && status < 300) return null;
  return 'unavailable';
};

export const failureMessage = (kind: ReadFailureKind): string => {
  switch (kind) {
    case 'unauthorized':
      return 'Core rejected the device-list read because the browser session is not authenticated.';
    case 'not-found':
      return 'Core did not return this inventory. The tenant may be outside the authorized scope.';
    case 'invalid':
      return 'Core returned an inventory payload that does not match the entity read contract.';
    default:
      return 'The device list could not be read from Core. No device rows are shown.';
  }
};

const parsePage = <T>(
  payload: unknown,
  parseItem: (item: unknown) => T | null,
): PageSlice<T> | null => {
  if (!isRecord(payload) || !Array.isArray(payload.items)) return null;
  if (typeof payload.page !== 'number' || typeof payload.limit !== 'number') return null;
  if (typeof payload.total !== 'number' || typeof payload.hasMore !== 'boolean') return null;
  const items: T[] = [];
  for (const item of payload.items) {
    const parsed = parseItem(item);
    if (!parsed) return null;
    items.push(parsed);
  }
  return {
    items,
    page: payload.page,
    limit: payload.limit,
    total: payload.total,
    hasMore: payload.hasMore,
  };
};

export const parseTenantPage = (payload: unknown): PageSlice<TenantChoice> | null =>
  parsePage(payload, (item) => {
    if (!isRecord(item)) return null;
    const tenantId = readUuid(item.tenantId);
    const name = readString(item.name);
    if (!tenantId || !name) return null;
    return { tenantId, name };
  });

export const tenantOptionLabel = (
  tenants: readonly TenantChoice[],
  tenant: TenantChoice,
): string => {
  const duplicate = tenants.some(
    (other) => other.tenantId !== tenant.tenantId && other.name === tenant.name,
  );
  return duplicate ? `${tenant.name} (${tenant.tenantId.slice(0, 8)})` : tenant.name;
};

export const parseEntityPage = (payload: unknown): PageSlice<DeviceRow> | null =>
  parsePage(payload, (item) => {
    if (!isRecord(item)) return null;
    const entityId = readUuid(item.entityId);
    const displayName = readString(item.displayName);
    const entityType = readString(item.entityType);
    const lifecycleState = readString(item.lifecycleState);
    if (!entityId || !displayName || !entityType || !lifecycleState) return null;
    const criticality = item.criticality == null ? null : readString(item.criticality);
    if (item.criticality != null && criticality == null) return null;
    const lastSeenAt = item.lastSeenAt == null ? null : readString(item.lastSeenAt);
    if (item.lastSeenAt != null && lastSeenAt == null) return null;
    return { entityId, displayName, entityType, lifecycleState, criticality, lastSeenAt };
  });

const readJson = async (response: Response): Promise<unknown> => {
  const text = await response.text();
  if (!text) return null;
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return null;
  }
};

const failureResult = <T>(result: ReadResult<unknown>): ReadResult<T> => {
  if (result.ok === false) {
    return { ok: false, kind: result.kind, message: result.message };
  }
  return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
};

const successValue = (result: ReadResult<unknown>): unknown =>
  result.ok === true ? result.value : null;

export const getJson = async (
  path: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<unknown>> => {
  let response: Response;
  const token = currentAccessToken();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  try {
    response = await fetcher(path, {
      method: 'GET',
      credentials: 'same-origin',
      headers,
      signal,
    });
  } catch {
    if (signal.aborted) {
      return { ok: false, kind: 'unavailable', message: 'Device-list read was cancelled.' };
    }
    return { ok: false, kind: 'unavailable', message: failureMessage('unavailable') };
  }
  const failure = classifyStatus(response.status);
  if (failure) {
    return { ok: false, kind: failure, message: failureMessage(failure) };
  }
  const contentType = response.headers.get('content-type') ?? '';
  if (!contentType.toLowerCase().includes('application/json')) {
    return { ok: false, kind: 'unavailable', message: failureMessage('unavailable') };
  }
  let payload: unknown;
  try {
    payload = await readJson(response);
  } catch {
    if (signal.aborted) {
      return { ok: false, kind: 'unavailable', message: 'Device-list read was cancelled.' };
    }
    return { ok: false, kind: 'unavailable', message: failureMessage('unavailable') };
  }
  if (payload == null) {
    return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  }
  return { ok: true, value: payload };
};

export const loadTenants = async (
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<PageSlice<TenantChoice>>> => {
  const result = await getJson(`/api/v1/tenants?page=1&limit=${PAGE_LIMIT}`, signal, fetcher);
  if (result.ok !== true) {
    const failed = failureResult<PageSlice<TenantChoice>>(result);
    // The scoped tenant list is a collection route. A 404 means Core or the UI proxy
    // did not serve it. An authorized empty scope is a 200 page, not a missing route.
    if (failed.ok === false && failed.kind === 'not-found') {
      return { ok: false, kind: 'unavailable', message: failureMessage('unavailable') };
    }
    return failed;
  }
  const page = parseTenantPage(successValue(result));
  if (!page) return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  return { ok: true, value: page };
};

export const deviceListPath = (tenantId: string, page: number): string =>
  `/api/v1/tenants/${tenantId}/entities?page=${page}&limit=${PAGE_LIMIT}`;

export const loadDevices = async (
  tenantId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
  page = 1,
): Promise<ReadResult<PageSlice<DeviceRow>>> => {
  if (!UUID_RE.test(tenantId) || !Number.isInteger(page) || page < 1) {
    return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  }
  const result = await getJson(
    deviceListPath(tenantId, page),
    signal,
    fetcher,
  );
  if (result.ok !== true) return failureResult(result);
  const parsed = parseEntityPage(successValue(result));
  if (!parsed) return { ok: false, kind: 'invalid', message: failureMessage('invalid') };
  return { ok: true, value: parsed };
};
