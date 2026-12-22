/**
 * Same-origin browser session transport.
 * Access and refresh tokens are never stored in the browser.
 * FOUNDATION_ACCESS is not consulted.
 */

import { EvidenceClass, MonitoringSession } from './entity-monitoring.js';

export type BrowserSessionState =
  | { readonly status: 'unavailable' }
  | { readonly status: 'anonymous' }
  | { readonly status: 'authenticated'; readonly subjectId: string };

/** Authenticated self-read from Core `/api/v1/me` via the browser BFF. */
export type CurrentPrincipalState =
  | { readonly status: 'unavailable' }
  | { readonly status: 'anonymous' }
  | {
      readonly status: 'authenticated';
      readonly subjectId: string;
      readonly tenantScopes: readonly string[];
    };

const LOGIN_PATH = '/browser/login';
const LOGOUT_PATH = '/browser/logout';
const SESSION_PATH = '/browser/session';
const ME_PATH = '/browser/api/v1/me';

export async function loadBrowserSession(): Promise<BrowserSessionState> {
  let response: Response;
  try {
    response = await fetch(SESSION_PATH, {
      method: 'GET',
      credentials: 'include',
      headers: { accept: 'application/json' },
    });
  } catch {
    return { status: 'unavailable' };
  }
  if (response.status === 401) {
    return { status: 'anonymous' };
  }
  if (!response.ok) {
    return { status: 'unavailable' };
  }
  const contentType = response.headers.get('content-type') ?? '';
  if (!contentType.includes('application/json')) {
    return { status: 'unavailable' };
  }
  const body = await response.json() as { authenticated?: unknown; subjectId?: unknown };
  if (body.authenticated === true && typeof body.subjectId === 'string' && body.subjectId.length > 0) {
    return { status: 'authenticated', subjectId: body.subjectId };
  }
  return { status: 'unavailable' };
}

/**
 * Loads authenticated subject + explicit tenant scopes.
 * Tokens, role names and permission-grant detail are never accepted from the body.
 */
export async function loadCurrentPrincipal(): Promise<CurrentPrincipalState> {
  let response: Response;
  try {
    response = await fetch(ME_PATH, {
      method: 'GET',
      credentials: 'include',
      headers: { accept: 'application/json' },
    });
  } catch {
    return { status: 'unavailable' };
  }
  if (response.status === 401) {
    return { status: 'anonymous' };
  }
  if (!response.ok) {
    return { status: 'unavailable' };
  }
  const contentType = response.headers.get('content-type') ?? '';
  if (!contentType.includes('application/json')) {
    return { status: 'unavailable' };
  }
  const body = await response.json() as {
    authenticated?: unknown;
    subjectId?: unknown;
    tenantScopes?: unknown;
  };
  if (body.authenticated !== true || typeof body.subjectId !== 'string' || body.subjectId.length === 0) {
    return { status: 'unavailable' };
  }
  if (!Array.isArray(body.tenantScopes)) {
    return { status: 'unavailable' };
  }
  const tenantScopes: string[] = [];
  for (const scope of body.tenantScopes) {
    if (typeof scope !== 'string' || scope.length === 0) {
      return { status: 'unavailable' };
    }
    tenantScopes.push(scope);
  }
  return { status: 'authenticated', subjectId: body.subjectId, tenantScopes };
}

export function beginBrowserLogin(): void {
  window.location.assign(LOGIN_PATH);
}

export type EndSessionResult = { readonly status: 'signed-out' } | { readonly status: 'failed' };

export interface EndSessionDeps {
  readonly fetchImpl?: typeof fetch;
  readonly navigate?: (url: string) => void;
}

/** Navigates away only after the server confirms logout; otherwise the session may still be live. */
export async function endBrowserSession(deps: EndSessionDeps = {}): Promise<EndSessionResult> {
  const fetchImpl = deps.fetchImpl ?? fetch;
  const navigate = deps.navigate ?? ((url: string) => window.location.assign(url));
  const headers: Record<string, string> = {};
  const csrf = readCsrfCookie();
  if (csrf) {
    headers['X-XSRF-TOKEN'] = csrf;
  }
  let response: Response;
  try {
    response = await fetchImpl(LOGOUT_PATH, { method: 'POST', credentials: 'include', headers });
  } catch {
    return { status: 'failed' };
  }
  if (!response.ok) {
    return { status: 'failed' };
  }
  navigate('/');
  return { status: 'signed-out' };
}

export function createBrowserMonitoringTransport(
  onUnauthenticated: () => void,
): MonitoringSession {
  const evidenceClass: EvidenceClass = 'LIVE_AUTHORIZED_CORE';
  return {
    evidenceClass,
    transport: async (path, init = {}) => {
      if (!path.startsWith('/api/') || path.startsWith('/browser/')) {
        throw new Error('Browser monitoring transport only accepts Core API paths');
      }
      const headers: Record<string, string> = { ...(init.headers ?? {}) };
      const method = (init.method ?? 'GET').toUpperCase();
      const isRead = method === 'GET' || method === 'HEAD';
      if (isRead && init.body !== undefined) {
        throw new Error('Read requests must not carry a body');
      }
      if (!isRead) {
        const csrf = readCsrfCookie();
        if (!csrf) {
          throw new Error('CSRF token missing; sign in again before making changes');
        }
        headers['X-XSRF-TOKEN'] = csrf;
      }
      const response = await fetch(`/browser${path}`, {
        method,
        headers,
        ...(init.body !== undefined ? { body: init.body } : {}),
        signal: init.signal,
        credentials: 'include',
      });
      if (response.status === 401) {
        onUnauthenticated();
      }
      return response;
    },
  };
}

function readCsrfCookie(): string {
  if (typeof document === 'undefined') {
    return '';
  }
  const parts = document.cookie.split('; ');
  const match = parts.find((part) => part.startsWith('XSRF-TOKEN='));
  if (!match) {
    return '';
  }
  return decodeURIComponent(match.slice('XSRF-TOKEN='.length));
}
