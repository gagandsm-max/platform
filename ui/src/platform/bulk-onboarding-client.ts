/**
 * Asynchronous bulk onboarding decide (AsyncBulkOnboardingController).
 * Browser allowlist (composition / Codex backend):
 *   POST …/onboarding/candidates:bulk-decide
 *   GET  …/operations/{id} | …/onboarding/bulk-decisions/{id}
 *   POST …/operations/{id}:cancel | …/onboarding/bulk-decisions/{id}:cancel
 * Wire JSON uses annotated snake_case for Status/Request fields. Submit/cancel may
 * answer 202 Accepted while QUEUED/RUNNING. Executor may be disabled → ASYNC_EXECUTOR_UNAVAILABLE.
 */

import { isUuid } from './metric-observations.js';
import {
  type CoreApiSession,
  type CoreFailure,
  NO_STALE_CODES,
  asRecord,
  getInit,
  idempotencyKeyIssues,
  invalidInput,
  invalidResponse,
  jsonMutationInit,
  malformed,
  parseQuotedRevision,
  quoteRevision,
  readJsonBody,
  readParsed,
  reqInteger,
  reqString,
  responseFailure,
  send,
  failureFromResponse,
  tenantRoot,
  isPositiveSafeInteger,
} from './core-api-http.js';
import { DECISION_REASON_MAX, DISPLAY_NAME_MAX } from './onboarding-client.js';

const STALE_CODES: ReadonlySet<string> = new Set(['STALE_VERSION']);

/** Matches BulkOnboardingService.MAX_ITEMS / PageResult.MAX_LIMIT. */
export const BULK_ONBOARDING_MAX_ITEMS = 200;

export const BULK_ONBOARDING_DECISIONS = ['APPROVE', 'UNMANAGED', 'REJECT', 'EXCLUDE'] as const;
export type BulkOnboardingDecision = (typeof BULK_ONBOARDING_DECISIONS)[number];

export const BULK_OPERATION_STATES = [
  'QUEUED',
  'RUNNING',
  'SUCCEEDED',
  'PARTIAL',
  'FAILED',
  'CANCELLED',
  'TIMED_OUT',
] as const;
export type BulkOperationState = (typeof BULK_OPERATION_STATES)[number];

export const BULK_ITEM_RESULTS = [
  'APPLIED',
  'FAILED',
  'CONFLICT',
  'SKIPPED',
  'CANCELLED_NOT_STARTED',
] as const;
export type BulkItemResult = (typeof BULK_ITEM_RESULTS)[number];

export interface BulkDecideCandidate {
  readonly candidateId: string;
  readonly expectedRevision: number;
}

export interface BulkDecideInput {
  readonly items: readonly BulkDecideCandidate[];
  readonly decision: string;
  readonly reason: string;
  readonly displayName?: string | null;
}

export interface BulkOnboardingItemStatus {
  readonly index: number;
  readonly candidateId: string;
  readonly result: string;
  readonly errorCode: string | null;
  readonly afterRevision: number | null;
}

export interface BulkOnboardingStatus {
  readonly operationId: string;
  readonly version: number;
  readonly state: string;
  readonly correlationId: string;
  readonly statusUrl: string;
  readonly cancelRequested: boolean;
  readonly totalCount: number;
  readonly successCount: number;
  readonly failedCount: number;
  readonly skippedCount: number;
  readonly errorCode: string | null;
  readonly results: readonly BulkOnboardingItemStatus[];
  readonly etagRevision: number | null;
  readonly httpStatus: number;
}

export type BulkOnboardingResult =
  | { readonly kind: 'ok'; readonly status: BulkOnboardingStatus }
  | CoreFailure;

function snakeOrCamel(raw: Record<string, unknown>, snake: string, camel: string): unknown {
  return Object.prototype.hasOwnProperty.call(raw, snake) ? raw[snake] : raw[camel];
}

function reqSnakeString(raw: Record<string, unknown>, snake: string, camel: string): string {
  const value = snakeOrCamel(raw, snake, camel);
  if (typeof value !== 'string' || value.length === 0) {
    malformed(`${snake} must be a non-empty string`);
  }
  return value;
}

function reqSnakeUuid(raw: Record<string, unknown>, snake: string, camel: string): string {
  const value = reqSnakeString(raw, snake, camel);
  if (!isUuid(value)) malformed(`${snake} must be a canonical UUID`);
  return value;
}

function reqSnakeInt(raw: Record<string, unknown>, snake: string, camel: string, min = Number.MIN_SAFE_INTEGER): number {
  const value = snakeOrCamel(raw, snake, camel);
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < min) {
    malformed(`${snake} must be an integer >= ${min}`);
  }
  return value;
}

function reqSnakeBool(raw: Record<string, unknown>, snake: string, camel: string): boolean {
  const value = snakeOrCamel(raw, snake, camel);
  if (typeof value !== 'boolean') malformed(`${snake} must be boolean`);
  return value;
}

function optSnakeString(raw: Record<string, unknown>, snake: string, camel: string): string | null {
  const value = snakeOrCamel(raw, snake, camel);
  if (value == null) return null;
  if (typeof value !== 'string') malformed(`${snake} must be a string or null`);
  return value.length === 0 ? null : value;
}

function optSnakeLong(raw: Record<string, unknown>, snake: string, camel: string): number | null {
  const value = snakeOrCamel(raw, snake, camel);
  if (value == null) return null;
  if (typeof value !== 'number' || !Number.isSafeInteger(value)) {
    malformed(`${snake} must be an integer or null`);
  }
  return value;
}

export function bulkDecidePath(tenantId: string): string {
  if (!isUuid(tenantId)) throw new Error('tenantId must be a canonical UUID');
  return `${tenantRoot(tenantId)}/onboarding/candidates:bulk-decide`;
}

export function bulkOperationPath(tenantId: string, operationId: string): string {
  if (!isUuid(tenantId) || !isUuid(operationId)) throw new Error('tenantId and operationId must be canonical UUIDs');
  return `${tenantRoot(tenantId)}/operations/${operationId}`;
}

export function bulkOperationCancelPath(tenantId: string, operationId: string): string {
  return `${bulkOperationPath(tenantId, operationId)}:cancel`;
}

export function isBulkOperationActive(state: string): boolean {
  return state === 'QUEUED' || state === 'RUNNING';
}

export function validateBulkDecideInput(input: BulkDecideInput): string[] {
  const issues: string[] = [];
  if (!(BULK_ONBOARDING_DECISIONS as readonly string[]).includes(input.decision)) {
    issues.push('decision must be APPROVE, UNMANAGED, REJECT or EXCLUDE');
  }
  if (typeof input.reason !== 'string' || input.reason.trim().length === 0 || input.reason.length > DECISION_REASON_MAX) {
    issues.push(`reason must contain 1..${DECISION_REASON_MAX} characters`);
  }
  if (input.displayName != null) {
    if (typeof input.displayName !== 'string' || input.displayName.trim().length === 0 || input.displayName.length > DISPLAY_NAME_MAX) {
      issues.push(`displayName must contain 1..${DISPLAY_NAME_MAX} characters when provided`);
    }
    if (input.decision !== 'APPROVE') {
      issues.push('displayName is only valid with APPROVE');
    }
  }
  if (!Array.isArray(input.items) || input.items.length === 0) {
    issues.push('items must contain at least one candidate');
  } else if (input.items.length > BULK_ONBOARDING_MAX_ITEMS) {
    issues.push(`items must contain at most ${BULK_ONBOARDING_MAX_ITEMS} candidates`);
  } else {
    const seen = new Set<string>();
    for (const item of input.items) {
      if (!isUuid(item.candidateId)) {
        issues.push('each candidateId must be a canonical UUID');
        break;
      }
      if (!isPositiveSafeInteger(item.expectedRevision)) {
        issues.push('each expectedRevision must be a positive integer');
        break;
      }
      if (seen.has(item.candidateId)) {
        issues.push('candidateId values must be unique within the batch');
        break;
      }
      seen.add(item.candidateId);
    }
  }
  return issues;
}

export function parseBulkOnboardingItemStatus(raw: unknown): BulkOnboardingItemStatus {
  const body = asRecord(raw, 'bulk onboarding item');
  return {
    index: reqInteger(body, 'index', 0),
    candidateId: reqSnakeUuid(body, 'candidate_id', 'candidateId'),
    result: reqString(body, 'result'),
    errorCode: optSnakeString(body, 'error_code', 'errorCode'),
    afterRevision: optSnakeLong(body, 'after_revision', 'afterRevision'),
  };
}

export function parseBulkOnboardingStatus(
  raw: unknown,
  expectedOperationId: string | null,
  response: Response,
): BulkOnboardingStatus {
  const body = asRecord(raw, 'bulk onboarding status');
  const operationId = reqSnakeUuid(body, 'operation_id', 'operationId');
  if (expectedOperationId != null && operationId !== expectedOperationId) {
    malformed('operation_id does not match the requested operation');
  }
  const resultsRaw = snakeOrCamel(body, 'results', 'results');
  if (!Array.isArray(resultsRaw)) malformed('results must be an array');
  const etagRevision = parseQuotedRevision(response.headers.get('etag'));
  const version = reqSnakeInt(body, 'version', 'version', 0);
  if (etagRevision !== null && etagRevision !== version) {
    malformed('ETag revision does not match the operation version');
  }
  return {
    operationId,
    version,
    state: reqString(body, 'state'),
    correlationId: reqSnakeString(body, 'correlation_id', 'correlationId'),
    statusUrl: reqSnakeString(body, 'status_url', 'statusUrl'),
    cancelRequested: reqSnakeBool(body, 'cancel_requested', 'cancelRequested'),
    totalCount: reqSnakeInt(body, 'total_count', 'totalCount', 0),
    successCount: reqSnakeInt(body, 'success_count', 'successCount', 0),
    failedCount: reqSnakeInt(body, 'failed_count', 'failedCount', 0),
    skippedCount: reqSnakeInt(body, 'skipped_count', 'skippedCount', 0),
    errorCode: optSnakeString(body, 'error_code', 'errorCode'),
    results: resultsRaw.map(parseBulkOnboardingItemStatus),
    etagRevision,
    httpStatus: response.status,
  };
}

async function readParsedAccepted<T>(
  session: CoreApiSession,
  path: string,
  init: Parameters<typeof send>[2],
  allowedStatuses: ReadonlySet<number>,
  staleCodes: ReadonlySet<string>,
  parse: (raw: unknown, response: Response) => T,
): Promise<{ readonly state: 'ok'; readonly value: T; readonly response: Response } | { readonly state: 'failed'; readonly failure: CoreFailure }> {
  const sent = await send(session, path, init);
  if (sent.state !== 'ok') return sent;
  const { response } = sent;
  if (!allowedStatuses.has(response.status)) {
    if (response.ok) {
      return { state: 'failed', failure: invalidResponse('UNEXPECTED_STATUS', response) };
    }
    return { state: 'failed', failure: await failureFromResponse(response, staleCodes) };
  }
  const raw = await readJsonBody(response);
  if (raw === undefined) {
    return { state: 'failed', failure: invalidResponse('MALFORMED_RESPONSE', response) };
  }
  try {
    return { state: 'ok', value: parse(raw, response), response };
  } catch (error) {
    return { state: 'failed', failure: responseFailure(error, response) };
  }
}

const SUBMIT_STATUSES: ReadonlySet<number> = new Set([200, 202]);

export async function submitBulkDecide(
  session: CoreApiSession,
  tenantId: string,
  input: BulkDecideInput,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<BulkOnboardingResult> {
  const issues = [...validateBulkDecideInput(input), ...idempotencyKeyIssues(idempotencyKey)];
  if (!isUuid(tenantId)) issues.push('tenantId must be a canonical UUID');
  if (issues.length > 0) return invalidInput(issues);

  const body: Record<string, unknown> = {
    items: input.items.map((item) => ({
      id: item.candidateId,
      expected_revision: item.expectedRevision,
    })),
    decision: input.decision,
    reason: input.reason.trim(),
  };
  if (input.displayName != null && input.displayName.trim().length > 0) {
    body.enrichment = { display_name: input.displayName.trim() };
  }

  const init = jsonMutationInit('POST', JSON.stringify(body), {
    'Idempotency-Key': idempotencyKey,
  }, signal);
  const outcome = await readParsedAccepted(
    session,
    bulkDecidePath(tenantId),
    init,
    SUBMIT_STATUSES,
    STALE_CODES,
    (raw, response) => parseBulkOnboardingStatus(raw, null, response),
  );
  return outcome.state === 'ok' ? { kind: 'ok', status: outcome.value } : outcome.failure;
}

export async function getBulkOnboardingStatus(
  session: CoreApiSession,
  tenantId: string,
  operationId: string,
  signal?: AbortSignal,
): Promise<BulkOnboardingResult> {
  if (!isUuid(tenantId) || !isUuid(operationId)) {
    return invalidInput(['tenantId and operationId must be canonical UUIDs']);
  }
  const outcome = await readParsed(
    session,
    bulkOperationPath(tenantId, operationId),
    getInit(signal),
    200,
    NO_STALE_CODES,
    (raw, response) => parseBulkOnboardingStatus(raw, operationId, response),
  );
  return outcome.state === 'ok' ? { kind: 'ok', status: outcome.value } : outcome.failure;
}

export async function cancelBulkOnboarding(
  session: CoreApiSession,
  tenantId: string,
  operationId: string,
  expectedVersion: number,
  reason: string,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<BulkOnboardingResult> {
  const issues = [...idempotencyKeyIssues(idempotencyKey)];
  if (!isUuid(tenantId) || !isUuid(operationId)) issues.push('tenantId and operationId must be canonical UUIDs');
  if (typeof expectedVersion !== 'number' || !Number.isSafeInteger(expectedVersion) || expectedVersion < 0) {
    issues.push('expectedVersion must be a non-negative integer');
  }
  if (typeof reason !== 'string' || reason.trim().length === 0 || reason.length > DECISION_REASON_MAX) {
    issues.push(`reason must contain 1..${DECISION_REASON_MAX} characters`);
  }
  if (issues.length > 0) return invalidInput(issues);

  const init = jsonMutationInit('POST', JSON.stringify({ reason: reason.trim() }), {
    'Idempotency-Key': idempotencyKey,
    'If-Match': quoteRevision(expectedVersion),
  }, signal);
  const outcome = await readParsedAccepted(
    session,
    bulkOperationCancelPath(tenantId, operationId),
    init,
    SUBMIT_STATUSES,
    STALE_CODES,
    (raw, response) => parseBulkOnboardingStatus(raw, operationId, response),
  );
  return outcome.state === 'ok' ? { kind: 'ok', status: outcome.value } : outcome.failure;
}
