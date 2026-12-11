/**
 * Inventory and entity-detail client over an injected transport.
 * No credentials, cookies or tenant grants are created here.
 */

import { MetricObservationClientError, MetricObservationClientErrorCode } from './metric-observations.js';
import {
  EntityListFilters,
  EntityRecord,
  InventoryPage,
  MonitoringSession,
  TenantRecord,
  buildEntityDetailPath,
  buildEntityListPath,
  buildTenantListPath,
  parseEntityPage,
  parseEntityRecord,
  parseTenantPage,
} from './entity-monitoring.js';

export interface InventoryFetchResult<T> {
  path: string;
  page: InventoryPage<T>;
}

function correlationFrom(response: Response): string | null {
  return response.headers.get('x-correlation-id') ?? response.headers.get('X-Correlation-Id');
}

export function mapInventoryStatus(status: number, correlationId: string | null): MetricObservationClientError {
  let code: MetricObservationClientErrorCode;
  let message: string;
  switch (status) {
    case 401:
      code = 'UNAUTHORIZED';
      message = 'Authentication required. This is not an empty inventory.';
      break;
    case 403:
      code = 'FORBIDDEN';
      message = 'Not authorized for this tenant or entity. This is not an empty inventory.';
      break;
    case 404:
      code = 'NOT_FOUND';
      message = 'The requested record was not available (not found or unauthorized).';
      break;
    case 400:
      code = 'VALIDATION';
      message = 'Inventory request failed validation';
      break;
    case 408:
    case 504:
      code = 'TIMEOUT';
      message = 'Inventory request timed out';
      break;
    case 429:
      code = 'QUERY_LIMIT';
      message = 'Inventory request exceeded query limits';
      break;
    default:
      code = 'SERVER_ERROR';
      message = status >= 500
        ? 'Inventory service error'
        : `Unexpected inventory HTTP status ${status}`;
  }
  return new MetricObservationClientError(code, message, { httpStatus: status, correlationId });
}

async function readExactErrorCode(response: Response): Promise<string | null> {
  try {
    const raw: unknown = await response.json();
    if (
      typeof raw === 'object'
      && raw !== null
      && !Array.isArray(raw)
      && typeof (raw as { code?: unknown }).code === 'string'
    ) {
      return (raw as { code: string }).code;
    }
  } catch {
    // Non-JSON bodies keep the status mapping.
  }
  return null;
}

async function mapInventoryError(response: Response, correlationId: string | null): Promise<MetricObservationClientError> {
  if (response.status === 400) {
    const knownCode = await readExactErrorCode(response);
    if (knownCode === 'QUERY_LIMIT_EXCEEDED') {
      return new MetricObservationClientError(
        'QUERY_LIMIT',
        'Inventory request exceeded query limits',
        { httpStatus: 400, correlationId },
      );
    }
  }
  return mapInventoryStatus(response.status, correlationId);
}

async function getJson(
  session: MonitoringSession,
  path: string,
  signal?: AbortSignal,
): Promise<{ raw: unknown; correlationId: string | null }> {
  let response: Response;
  try {
    response = await session.transport(path, {
      method: 'GET',
      signal,
      headers: { Accept: 'application/json' },
    });
  } catch (cause) {
    const aborted = signal?.aborted || (cause instanceof Error && cause.name === 'AbortError');
    if (aborted) {
      throw new MetricObservationClientError('ABORTED', 'Inventory request was cancelled', { cause });
    }
    throw new MetricObservationClientError('NETWORK', 'Inventory transport failed', { cause });
  }
  const correlationId = correlationFrom(response);
  if (!response.ok) {
    throw await mapInventoryError(response, correlationId);
  }
  try {
    return { raw: await response.json(), correlationId };
  } catch (cause) {
    throw new MetricObservationClientError('MALFORMED_RESPONSE', 'Inventory response is not valid JSON', {
      httpStatus: response.status,
      correlationId,
      cause,
    });
  }
}

export async function fetchTenantPage(
  session: MonitoringSession,
  page: number,
  limit: number,
  signal?: AbortSignal,
): Promise<InventoryFetchResult<TenantRecord>> {
  const path = buildTenantListPath(page, limit);
  const { raw } = await getJson(session, path, signal);
  return { path, page: parseTenantPage(raw, page, limit) };
}

export async function fetchEntityPage(
  session: MonitoringSession,
  tenantId: string,
  page: number,
  limit: number,
  signal?: AbortSignal,
  filters: EntityListFilters = {},
): Promise<InventoryFetchResult<EntityRecord>> {
  const path = buildEntityListPath(tenantId, page, limit, filters);
  const { raw } = await getJson(session, path, signal);
  return { path, page: parseEntityPage(raw, tenantId, page, limit) };
}

export async function fetchEntityDetail(
  session: MonitoringSession,
  tenantId: string,
  entityId: string,
  signal?: AbortSignal,
): Promise<{ path: string; entity: EntityRecord }> {
  const path = buildEntityDetailPath(tenantId, entityId);
  const { raw } = await getJson(session, path, signal);
  return { path, entity: parseEntityRecord(raw, tenantId) };
}
