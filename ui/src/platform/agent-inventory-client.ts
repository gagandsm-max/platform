/**
 * Tenant Agent inventory list + detail (control-plane registration only).
 * Matches AgentInventoryController + AgentInventoryRecord on Codex c732afb7 /
 * composition 62da2252 / a2e43aac. BrowserApiPaths allowlist GET …/agents and
 * GET …/agents/{agentId} for path-safe IDs only.
 *
 * Enrolled agentId is opaque trimmed 1..128. Path-safe regex is only a convenience
 * for /agents/{agentId}; opaque identities use exact ?agentId= list filter.
 *
 * Never invent OS/version/CPU/buffer/capability/health. controlStatus is control
 * lifecycle, not host online state. lastHeartbeatAt is an observation only.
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
  malformed,
  optString,
  optUuid,
  parsePage,
  readParsed,
  reqEnum,
  reqString,
  requireSameTenant,
  tenantRoot,
} from './core-api-http.js';

/** Path-convenience Agent IDs accepted by GET …/agents/{agentId}. */
export const AGENT_PATH_SAFE_ID_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$/;

/** @deprecated Use AGENT_PATH_SAFE_ID_PATTERN — kept for existing imports. */
export const AGENT_ID_PATTERN = AGENT_PATH_SAFE_ID_PATTERN;

export const AGENT_CONTROL_STATUSES = ['ACTIVE', 'DISABLED', 'REVOKED'] as const;
export type AgentControlStatus = (typeof AGENT_CONTROL_STATUSES)[number];

export const AGENT_PAGE_DEFAULT_LIMIT = 50;

export interface AgentInventoryRecord {
  readonly agentId: string;
  readonly tenantId: string;
  readonly siteId: string | null;
  readonly controlStatus: AgentControlStatus;
  readonly entityId: string | null;
  readonly bindingState: string | null;
  readonly systemName: string | null;
  readonly firstEnrolledAt: string | null;
  readonly lastHeartbeatAt: string | null;
  readonly sensorId: string | null;
  readonly assignmentGeneration: number | null;
  readonly assignmentStatus: string | null;
}

export type AgentInventoryListResult =
  | { readonly kind: 'ok'; readonly page: Page<AgentInventoryRecord> }
  | CoreFailure;

export type AgentInventoryGetResult =
  | { readonly kind: 'ok'; readonly agent: AgentInventoryRecord }
  | CoreFailure;

export function isPathSafeAgentId(agentId: string): boolean {
  return AGENT_PATH_SAFE_ID_PATTERN.test(agentId);
}

/** Core opaque enrolled identity: trimmed non-empty, length 1..128. */
export function isOpaqueAgentId(agentId: string): boolean {
  return agentId.length >= 1 && agentId.length <= 128 && agentId.trim() === agentId && agentId.trim().length >= 1;
}

export function agentsPath(tenantId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  return `${tenantRoot(tenantId)}/agents`;
}

export function agentDetailPath(tenantId: string, agentId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  if (!isPathSafeAgentId(agentId)) throw new Error('agentId is not path-safe');
  return `${agentsPath(tenantId)}/${encodeURIComponent(agentId)}`;
}

export function listAgentsQuery(page: number, limit: number, agentId?: string): string {
  if (!Number.isInteger(page) || page < 1) throw new Error('page must be >= 1');
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    throw new Error(`limit must be 1..${PAGE_LIMIT_MAX}`);
  }
  const base = `page=${page}&limit=${limit}`;
  if (agentId === undefined) return base;
  if (!isOpaqueAgentId(agentId)) throw new Error('agentId must be trimmed opaque 1..128');
  return `${base}&agentId=${encodeURIComponent(agentId)}`;
}

function optSafeInteger(raw: Record<string, unknown>, field: string): number | null {
  const value = raw[field];
  if (value == null) return null;
  if (typeof value !== 'number' || !Number.isSafeInteger(value)) {
    malformed(`${field} must be a safe integer or null`);
  }
  return value;
}

function parseAgentInventory(raw: unknown, tenantId: string): AgentInventoryRecord {
  const body = asRecord(raw, 'agent');
  const agentId = reqString(body, 'agentId');
  if (!isOpaqueAgentId(agentId)) {
    malformed('agentId must be a trimmed opaque identity of 1..128 characters');
  }
  const sensorId = optString(body, 'sensorId');
  if (sensorId !== null && sensorId.trim().length === 0) {
    malformed('sensorId must be non-empty when present');
  }
  return {
    agentId,
    tenantId: requireSameTenant(body, tenantId),
    siteId: optUuid(body, 'siteId'),
    controlStatus: reqEnum(body, 'controlStatus', AGENT_CONTROL_STATUSES),
    entityId: optUuid(body, 'entityId'),
    bindingState: optString(body, 'bindingState'),
    systemName: optString(body, 'systemName'),
    firstEnrolledAt: optString(body, 'firstEnrolledAt'),
    lastHeartbeatAt: optString(body, 'lastHeartbeatAt'),
    sensorId,
    assignmentGeneration: optSafeInteger(body, 'assignmentGeneration'),
    assignmentStatus: optString(body, 'assignmentStatus'),
  };
}

export function agentLabel(agent: AgentInventoryRecord): string {
  const name = agent.systemName?.trim() || agent.agentId;
  return `${name} · ${agent.controlStatus} (control inventory)`;
}

export async function listAgents(
  session: CoreApiSession,
  tenantId: string,
  query: { readonly page?: number; readonly limit?: number; readonly agentId?: string } = {},
  signal?: AbortSignal,
): Promise<AgentInventoryListResult> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const page = query.page ?? 1;
  const limit = query.limit ?? AGENT_PAGE_DEFAULT_LIMIT;
  if (!Number.isInteger(page) || page < 1) return invalidInput(['page must be >= 1']);
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    return invalidInput([`limit must be 1..${PAGE_LIMIT_MAX}`]);
  }
  if (query.agentId !== undefined) {
    const trimmed = query.agentId.trim();
    if (!isOpaqueAgentId(trimmed)) {
      return invalidInput(['agentId must be trimmed opaque 1..128 characters']);
    }
  }
  let queryString: string;
  try {
    queryString = listAgentsQuery(
      page,
      limit,
      query.agentId === undefined ? undefined : query.agentId.trim(),
    );
  } catch {
    return invalidInput(['invalid agent list query']);
  }
  const path = `${agentsPath(tenantId)}?${queryString}`;
  const outcome = await readParsed(
    session,
    path,
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw) => parsePage(raw, page, limit, (item) => parseAgentInventory(item, tenantId)),
  );
  return outcome.state === 'ok' ? { kind: 'ok', page: outcome.value } : outcome.failure;
}

/**
 * Detail read: path-safe IDs use GET …/agents/{id}; opaque IDs use exact list filter
 * (?agentId=) so browser path percent/traversal restrictions stay intact.
 */
export async function getAgent(
  session: CoreApiSession,
  tenantId: string,
  agentId: string,
  signal?: AbortSignal,
): Promise<AgentInventoryGetResult> {
  if (!isUuid(tenantId)) return invalidInput(['tenantId must be a canonical UUID']);
  const trimmed = agentId.trim();
  if (!isOpaqueAgentId(trimmed)) {
    return invalidInput(['agentId must be trimmed opaque 1..128 characters']);
  }
  if (isPathSafeAgentId(trimmed)) {
    const outcome = await readParsed(
      session,
      agentDetailPath(tenantId, trimmed),
      getInit(signal),
      200,
      NO_STALE_CODES,
      (raw) => parseAgentInventory(raw, tenantId),
    );
    if (outcome.state !== 'ok') return outcome.failure;
    if (outcome.value.agentId !== trimmed) {
      return {
        kind: 'invalid-response',
        code: 'CONTEXT_MISMATCH',
        httpStatus: 200,
        correlationId: null,
        fieldErrors: {},
        issues: ['path detail returned a different agentId'],
      };
    }
    return { kind: 'ok', agent: outcome.value };
  }
  const listed = await listAgents(session, tenantId, { page: 1, limit: 1, agentId: trimmed }, signal);
  if (listed.kind !== 'ok') return listed;
  if (listed.page.items.length === 0) {
    return {
      kind: 'not-found',
      code: 'RESOURCE_NOT_FOUND',
      httpStatus: 404,
      correlationId: null,
      fieldErrors: {},
      issues: [],
    };
  }
  const agent = listed.page.items[0];
  if (agent.agentId !== trimmed) {
    return {
      kind: 'invalid-response',
      code: 'CONTEXT_MISMATCH',
      httpStatus: 200,
      correlationId: null,
      fieldErrors: {},
      issues: ['exact agentId filter returned a different identity'],
    };
  }
  return { kind: 'ok', agent };
}
