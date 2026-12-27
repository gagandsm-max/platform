/**
 * Shared request/response handling for tenant-scoped Core workflow clients.
 * Every call resolves to an explicit outcome; transport failures never reject.
 * Status mapping mirrors ApiExceptionHandler and the security error writers:
 * route-level permission denials are concealed by Core as 404 RESOURCE_NOT_FOUND.
 */

import type { EvidenceClass } from './entity-monitoring.js';
import { isUuid, uuidIdentityEquals } from './metric-observations.js';

export interface CoreRequestInit {
  method?: string;
  signal?: AbortSignal;
  headers?: Record<string, string>;
  body?: string;
}

export interface CoreApiSession {
  transport: (path: string, init: CoreRequestInit) => Promise<Response>;
  evidenceClass: EvidenceClass;
}

export type CoreFailureKind =
  | 'invalid-input'
  | 'unauthenticated'
  | 'forbidden'
  | 'not-found'
  | 'validation'
  | 'stale'
  | 'conflict'
  | 'rejected'
  | 'unavailable'
  | 'invalid-response';

export type ClientResponseCode =
  | 'MALFORMED_RESPONSE'
  | 'CONTEXT_MISMATCH'
  | 'SECRET_FIELD_PRESENT'
  | 'UNEXPECTED_STATUS';

export interface CoreFailure {
  readonly kind: CoreFailureKind;
  readonly code: string | null;
  readonly httpStatus: number | null;
  readonly correlationId: string | null;
  readonly fieldErrors: Readonly<Record<string, string>>;
  readonly issues: readonly string[];
}

export const PAGE_LIMIT_MAX = 200;

export class CoreApiInputError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'CoreApiInputError';
  }
}

export class CoreResponseError extends Error {
  readonly code: ClientResponseCode;

  constructor(code: ClientResponseCode, message: string) {
    super(message);
    this.name = 'CoreResponseError';
    this.code = code;
  }
}

function failure(
  kind: CoreFailureKind,
  code: string | null,
  httpStatus: number | null,
  correlationId: string | null,
  fieldErrors: Readonly<Record<string, string>> = {},
  issues: readonly string[] = [],
): CoreFailure {
  return { kind, code, httpStatus, correlationId, fieldErrors, issues };
}

export function invalidInput(issues: readonly string[]): CoreFailure {
  return failure('invalid-input', null, null, null, {}, issues);
}

export function invalidResponse(code: ClientResponseCode, response: Response | null): CoreFailure {
  return failure('invalid-response', code, response?.status ?? null, response ? correlationOf(response, null) : null);
}

function correlationOf(response: Response, fromBody: string | null): string | null {
  if (fromBody && fromBody.length > 0) {
    return fromBody;
  }
  return response.headers.get('x-correlation-id');
}

export function requireTenantId(tenantId: string): void {
  if (!isUuid(tenantId)) {
    throw new CoreApiInputError('tenantId must be a canonical UUID');
  }
}

export function requireUuid(field: string, value: string): void {
  if (typeof value !== 'string' || !isUuid(value)) {
    throw new CoreApiInputError(`${field} must be a canonical UUID`);
  }
}

export function tenantRoot(tenantId: string): string {
  requireTenantId(tenantId);
  return `/api/v1/tenants/${encodeURIComponent(tenantId)}`;
}

export function pageIssues(page: number, limit: number): string[] {
  const issues: string[] = [];
  if (!Number.isInteger(page) || page < 1) {
    issues.push('page must be an integer >= 1');
  }
  if (!Number.isInteger(limit) || limit < 1 || limit > PAGE_LIMIT_MAX) {
    issues.push(`limit must be an integer from 1 to ${PAGE_LIMIT_MAX}`);
  }
  return issues;
}

export function requirePageWindow(page: number, limit: number): void {
  const issues = pageIssues(page, limit);
  if (issues.length > 0) {
    throw new CoreApiInputError(issues.join('; '));
  }
}

export function isPositiveSafeInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 1;
}

export function quoteRevision(revision: number): string {
  return `"${revision}"`;
}

export function parseQuotedRevision(etag: string | null): number | null {
  if (etag == null) {
    return null;
  }
  const match = /^(?:W\/)?"([1-9][0-9]{0,17})"$/.exec(etag.trim());
  if (!match) {
    return null;
  }
  const value = Number(match[1]);
  return Number.isSafeInteger(value) ? value : null;
}

export function hasNoStore(response: Response): boolean {
  const header = response.headers.get('cache-control') ?? '';
  return header.split(',').some((directive) => directive.trim().toLowerCase() === 'no-store');
}

export async function readJsonBody(response: Response): Promise<unknown> {
  const contentType = response.headers.get('content-type') ?? '';
  if (!contentType.toLowerCase().includes('json')) {
    return undefined;
  }
  try {
    return await response.json();
  } catch {
    return undefined;
  }
}

function readErrorBody(raw: unknown): { code: string | null; correlationId: string | null; fieldErrors: Record<string, string> } {
  if (!isRecord(raw)) {
    return { code: null, correlationId: null, fieldErrors: {} };
  }
  const fieldErrors: Record<string, string> = {};
  if (isRecord(raw.fieldErrors)) {
    for (const [key, value] of Object.entries(raw.fieldErrors)) {
      if (typeof value === 'string') {
        fieldErrors[key] = value;
      }
    }
  }
  return {
    code: typeof raw.code === 'string' && raw.code.length > 0 ? raw.code : null,
    correlationId: typeof raw.correlationId === 'string' && raw.correlationId.length > 0 ? raw.correlationId : null,
    fieldErrors,
  };
}

export async function failureFromResponse(
  response: Response,
  staleCodes: ReadonlySet<string>,
): Promise<CoreFailure> {
  const body = readErrorBody(await readJsonBody(response));
  const status = response.status;
  const correlationId = correlationOf(response, body.correlationId);
  const code = body.code;
  if (status === 401) {
    return failure('unauthenticated', code, status, correlationId);
  }
  if (status === 403) {
    return failure('forbidden', code, status, correlationId);
  }
  if (status === 404) {
    return failure('not-found', code, status, correlationId);
  }
  if (status === 400) {
    return failure('validation', code, status, correlationId, body.fieldErrors);
  }
  if (status === 409) {
    if (code !== null && staleCodes.has(code)) {
      return failure('stale', code, status, correlationId);
    }
    if (code === 'IDEMPOTENCY_CONFLICT') {
      return failure('conflict', code, status, correlationId);
    }
    return failure('rejected', code, status, correlationId);
  }
  if (status === 412) {
    return failure('stale', code, status, correlationId);
  }
  if (status >= 500 || status === 429 || status === 408) {
    return failure('unavailable', code, status, correlationId);
  }
  return failure('rejected', code, status, correlationId);
}

export type SendOutcome =
  | { readonly state: 'ok'; readonly response: Response }
  | { readonly state: 'failed'; readonly failure: CoreFailure };

export async function send(session: CoreApiSession, path: string, init: CoreRequestInit): Promise<SendOutcome> {
  try {
    return { state: 'ok', response: await session.transport(path, init) };
  } catch (cause) {
    const aborted = init.signal?.aborted === true || (cause instanceof Error && cause.name === 'AbortError');
    return { state: 'failed', failure: failure('unavailable', aborted ? 'ABORTED' : 'TRANSPORT_FAILED', null, null) };
  }
}

export function getInit(signal?: AbortSignal): CoreRequestInit {
  return { method: 'GET', signal, headers: { Accept: 'application/json' } };
}

/**
 * Reads the first authorized tenant scope from GET /api/v1/me.
 * Transport/HTTP/JSON failures become CoreFailure; ABORTED is returned when the signal fires.
 * Callers must ignore ABORTED without mutating loading/failure state.
 */
export async function readCurrentTenantId(
  session: CoreApiSession,
  signal?: AbortSignal,
): Promise<{ readonly kind: 'ok'; readonly tenantId: string } | CoreFailure> {
  const sent = await send(session, '/api/v1/me', getInit(signal));
  if (sent.state !== 'ok') {
    return sent.failure;
  }
  const { response } = sent;
  if (!response.ok) {
    return failureFromResponse(response, new Set());
  }
  const raw = await readJsonBody(response);
  if (raw === undefined) {
    return invalidResponse('MALFORMED_RESPONSE', response);
  }
  if (!isRecord(raw) || raw.authenticated !== true || !Array.isArray(raw.tenantScopes)) {
    return invalidResponse('MALFORMED_RESPONSE', response);
  }
  const first = raw.tenantScopes.find((scope) => typeof scope === 'string' && scope.length > 0);
  if (typeof first !== 'string' || !isUuid(first)) {
    return invalidInput(['Your account has no authorized tenant for this workspace.']);
  }
  return { kind: 'ok', tenantId: first };
}

export function isAbortFailure(failure: CoreFailure): boolean {
  return failure.kind === 'unavailable' && failure.code === 'ABORTED';
}

export function jsonMutationInit(
  method: 'POST' | 'PUT',
  body: string | undefined,
  headers: Record<string, string>,
  signal?: AbortSignal,
): CoreRequestInit {
  const all: Record<string, string> = { Accept: 'application/json', ...headers };
  if (body !== undefined) {
    all['Content-Type'] = 'application/json';
  }
  return body === undefined ? { method, signal, headers: all } : { method, signal, headers: all, body };
}

export function idempotencyKeyIssues(key: string): string[] {
  if (typeof key !== 'string' || key.trim().length === 0) {
    return ['Idempotency-Key is required'];
  }
  if (key.length > 128) {
    return ['Idempotency-Key must be at most 128 characters'];
  }
  return [];
}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

export function malformed(message: string): never {
  throw new CoreResponseError('MALFORMED_RESPONSE', message);
}

export function contextMismatch(message: string): never {
  throw new CoreResponseError('CONTEXT_MISMATCH', message);
}

export function asRecord(raw: unknown, label: string): Record<string, unknown> {
  if (!isRecord(raw)) {
    malformed(`${label} is not an object`);
  }
  return raw;
}

export function reqString(raw: Record<string, unknown>, field: string): string {
  const value = raw[field];
  if (typeof value !== 'string' || value.length === 0) {
    malformed(`${field} must be a non-empty string`);
  }
  return value;
}

export function optString(raw: Record<string, unknown>, field: string): string | null {
  const value = raw[field];
  if (value == null) {
    return null;
  }
  if (typeof value !== 'string') {
    malformed(`${field} must be a string or null`);
  }
  return value;
}

export function reqUuid(raw: Record<string, unknown>, field: string): string {
  const value = reqString(raw, field);
  if (!isUuid(value)) {
    malformed(`${field} must be a canonical UUID`);
  }
  return value;
}

export function optUuid(raw: Record<string, unknown>, field: string): string | null {
  const value = optString(raw, field);
  if (value !== null && !isUuid(value)) {
    malformed(`${field} must be a canonical UUID or null`);
  }
  return value;
}

export function reqInteger(raw: Record<string, unknown>, field: string, min = Number.MIN_SAFE_INTEGER): number {
  const value = raw[field];
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < min) {
    malformed(`${field} must be an integer >= ${min}`);
  }
  return value;
}

export function reqBoolean(raw: Record<string, unknown>, field: string): boolean {
  const value = raw[field];
  if (typeof value !== 'boolean') {
    malformed(`${field} must be boolean`);
  }
  return value;
}

export function reqEnum<T extends string>(raw: Record<string, unknown>, field: string, allowed: readonly T[]): T {
  const value = raw[field];
  if (typeof value !== 'string' || !(allowed as readonly string[]).includes(value)) {
    malformed(`${field} is not a recognised value`);
  }
  return value as T;
}

export function stringArray(raw: Record<string, unknown>, field: string): readonly string[] {
  const value = raw[field];
  if (value == null) {
    return [];
  }
  if (!Array.isArray(value) || value.some((item) => typeof item !== 'string')) {
    malformed(`${field} must be an array of strings`);
  }
  return [...value] as string[];
}

export function optRecord(raw: Record<string, unknown>, field: string): Readonly<Record<string, unknown>> {
  const value = raw[field];
  if (value == null) {
    return {};
  }
  if (!isRecord(value)) {
    malformed(`${field} must be an object`);
  }
  return { ...value };
}

export function requireSameTenant(raw: Record<string, unknown>, expectedTenantId: string): string {
  const tenantId = reqUuid(raw, 'tenantId');
  if (!uuidIdentityEquals(tenantId, expectedTenantId)) {
    contextMismatch('record tenant does not match the requested tenant');
  }
  return tenantId;
}

export function requireSameId(actual: string, expected: string, label: string): void {
  if (!uuidIdentityEquals(actual, expected)) {
    contextMismatch(`${label} does not match the requested identity`);
  }
}

export interface Page<T> {
  readonly items: readonly T[];
  readonly page: number;
  readonly limit: number;
  readonly total: number;
  readonly hasMore: boolean;
}

export function parsePage<T>(
  raw: unknown,
  requestedPage: number,
  requestedLimit: number,
  parseItem: (item: unknown) => T,
): Page<T> {
  const body = asRecord(raw, 'page');
  if (!Array.isArray(body.items)) {
    malformed('page is missing items');
  }
  if (body.page !== requestedPage || body.limit !== requestedLimit) {
    contextMismatch('page window does not match the request');
  }
  const total = reqInteger(body, 'total', 0);
  const hasMore = reqBoolean(body, 'hasMore');
  return {
    items: body.items.map(parseItem),
    page: requestedPage,
    limit: requestedLimit,
    total,
    hasMore,
  };
}

export function responseFailure(error: unknown, response: Response): CoreFailure {
  if (error instanceof CoreResponseError) {
    return invalidResponse(error.code, response);
  }
  return invalidResponse('MALFORMED_RESPONSE', response);
}

export async function readParsed<T>(
  session: CoreApiSession,
  path: string,
  init: CoreRequestInit,
  expectedStatus: number,
  staleCodes: ReadonlySet<string>,
  parse: (raw: unknown, response: Response) => T,
): Promise<{ readonly state: 'ok'; readonly value: T; readonly response: Response } | { readonly state: 'failed'; readonly failure: CoreFailure }> {
  const sent = await send(session, path, init);
  if (sent.state !== 'ok') {
    return sent;
  }
  const { response } = sent;
  if (response.status !== expectedStatus) {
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

export const NO_STALE_CODES: ReadonlySet<string> = new Set();
