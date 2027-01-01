/**
 * Browser OIDC session for the operator UI.
 * Authorization code with PKCE, public client. Access tokens stay in memory.
 * Core remains the authorization authority. This module never logs tokens.
 */

export interface OidcBrowserConfig {
  readonly issuer: string;
  readonly audience: string;
  readonly clientId: string;
  readonly redirectUri: string;
  readonly postLogoutRedirectUri: string;
  readonly authorizationEndpoint: string;
  readonly tokenEndpoint: string;
  readonly endSessionEndpoint: string;
}

export type SessionView =
  | { readonly kind: 'loading' }
  | { readonly kind: 'unconfigured' }
  | { readonly kind: 'signed-out'; readonly reason: 'none' | 'expired' | 'refused' }
  | { readonly kind: 'signed-in'; readonly expiresAt: number };

interface LoginTransaction {
  readonly state: string;
  readonly nonce: string;
  readonly verifier: string;
  readonly returnPath: string;
}

interface MemorySession {
  accessToken: string;
  idToken: string | null;
  expiresAt: number;
}

const TX_KEY = 'platform.oidc.login';

let memory: MemorySession | null = null;
let signedOutReason: 'none' | 'expired' | 'refused' = 'none';
let expiryTimer: ReturnType<typeof setTimeout> | null = null;
const listeners = new Set<() => void>();

const notify = (): void => {
  for (const listener of listeners) listener();
};

export const subscribeSession = (listener: () => void): (() => void) => {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
};

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const readString = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;

const httpsUrl = (value: string): URL | null => {
  try {
    const url = new URL(value);
    if (url.protocol !== 'https:' || url.username || url.password || url.hash) return null;
    return url;
  } catch {
    return null;
  }
};

const sameHttpsOrigin = (values: readonly string[]): boolean => {
  const urls = values.map(httpsUrl);
  if (urls.some((url) => url === null)) return false;
  const origin = urls[0]?.origin;
  return origin !== undefined && urls.every((url) => url?.origin === origin);
};

export const parseOidcConfig = (payload: unknown): OidcBrowserConfig | null => {
  if (!isRecord(payload)) return null;
  const issuer = readString(payload.issuer);
  const audience = readString(payload.audience);
  const clientId = readString(payload.clientId);
  const redirectUri = readString(payload.redirectUri);
  const postLogoutRedirectUri = readString(payload.postLogoutRedirectUri);
  const authorizationEndpoint = readString(payload.authorizationEndpoint);
  const tokenEndpoint = readString(payload.tokenEndpoint);
  const endSessionEndpoint = readString(payload.endSessionEndpoint);
  if (
    !issuer || !audience || !clientId || !redirectUri || !postLogoutRedirectUri
    || !authorizationEndpoint || !tokenEndpoint || !endSessionEndpoint
  ) {
    return null;
  }
  if (!httpsUrl(issuer) || !httpsUrl(authorizationEndpoint) || !httpsUrl(tokenEndpoint) || !httpsUrl(endSessionEndpoint)) {
    return null;
  }
  if (!sameHttpsOrigin([
    redirectUri,
    postLogoutRedirectUri,
    authorizationEndpoint,
    tokenEndpoint,
    endSessionEndpoint,
  ])) {
    return null;
  }
  return {
    issuer,
    audience,
    clientId,
    redirectUri,
    postLogoutRedirectUri,
    authorizationEndpoint,
    tokenEndpoint,
    endSessionEndpoint,
  };
};

const base64Url = (bytes: Uint8Array): string => {
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
};

const randomUrl = (bytes: number): string => {
  const buffer = new Uint8Array(bytes);
  crypto.getRandomValues(buffer);
  return base64Url(buffer);
};

export const pkceChallenge = async (verifier: string): Promise<string> => {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier));
  return base64Url(new Uint8Array(digest));
};

const decodeJwtPayload = (token: string): Record<string, unknown> | null => {
  const parts = token.split('.');
  if (parts.length !== 3 || !parts[1]) return null;
  try {
    const padded = parts[1].replace(/-/g, '+').replace(/_/g, '/');
    const json = atob(padded.padEnd(Math.ceil(padded.length / 4) * 4, '='));
    const payload = JSON.parse(json) as unknown;
    return isRecord(payload) ? payload : null;
  } catch {
    return null;
  }
};

const audienceMatches = (payload: Record<string, unknown>, audience: string): boolean => {
  if (payload.aud === audience) return true;
  return Array.isArray(payload.aud) && payload.aud.includes(audience);
};

export const clearSessionMemory = (): void => {
  memory = null;
  signedOutReason = 'none';
  if (expiryTimer !== null) {
    clearTimeout(expiryTimer);
    expiryTimer = null;
  }
};

export const currentAccessToken = (now = Date.now()): string | null => {
  if (!memory) return null;
  if (now >= memory.expiresAt) {
    clearSessionMemory();
    signedOutReason = 'expired';
    notify();
    return null;
  }
  return memory.accessToken;
};

export const sessionView = (configured: boolean, now = Date.now()): SessionView => {
  if (!configured) return { kind: 'unconfigured' };
  if (!memory) return { kind: 'signed-out', reason: signedOutReason };
  if (now >= memory.expiresAt) {
    clearSessionMemory();
    signedOutReason = 'expired';
    return { kind: 'signed-out', reason: 'expired' };
  }
  return { kind: 'signed-in', expiresAt: memory.expiresAt };
};

const armExpiry = (expiresAt: number): void => {
  if (expiryTimer !== null) clearTimeout(expiryTimer);
  const delay = Math.max(0, expiresAt - Date.now());
  expiryTimer = setTimeout(() => {
    clearSessionMemory();
    signedOutReason = 'expired';
    notify();
  }, delay);
};

const storeTransaction = (storage: Storage, transaction: LoginTransaction): void => {
  storage.setItem(TX_KEY, JSON.stringify(transaction));
};

export const safeReturnPath = (value: string): string => {
  if (!value.startsWith('/') || value.startsWith('//') || value.includes('\\') || value.includes('://')) {
    return '/';
  }
  return value;
};

const takeTransaction = (storage: Storage): LoginTransaction | null => {
  const raw = storage.getItem(TX_KEY);
  storage.removeItem(TX_KEY);
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as unknown;
    if (!isRecord(parsed)) return null;
    const state = readString(parsed.state);
    const nonce = readString(parsed.nonce);
    const verifier = readString(parsed.verifier);
    const returnPath = readString(parsed.returnPath);
    if (!state || !nonce || !verifier || !returnPath) return null;
    return { state, nonce, verifier, returnPath: safeReturnPath(returnPath) };
  } catch {
    return null;
  }
};

export const beginLogin = async (
  config: OidcBrowserConfig,
  storage: Storage,
  returnPath: string,
): Promise<string> => {
  const verifier = randomUrl(32);
  const transaction: LoginTransaction = {
    state: randomUrl(16),
    nonce: randomUrl(16),
    verifier,
    returnPath: safeReturnPath(returnPath),
  };
  storeTransaction(storage, transaction);
  const challenge = await pkceChallenge(verifier);
  const url = new URL(config.authorizationEndpoint);
  url.searchParams.set('response_type', 'code');
  url.searchParams.set('client_id', config.clientId);
  url.searchParams.set('redirect_uri', config.redirectUri);
  url.searchParams.set('scope', 'openid');
  url.searchParams.set('state', transaction.state);
  url.searchParams.set('nonce', transaction.nonce);
  url.searchParams.set('code_challenge', challenge);
  url.searchParams.set('code_challenge_method', 'S256');
  return url.toString();
};

const acceptTokens = (
  config: OidcBrowserConfig,
  payload: unknown,
  nonce: string,
  now: number,
): MemorySession | null => {
  if (!isRecord(payload)) return null;
  if (payload.token_type !== 'Bearer' && payload.token_type !== 'bearer') return null;
  const accessToken = readString(payload.access_token);
  if (!accessToken) return null;
  const access = decodeJwtPayload(accessToken);
  if (!access || access.iss !== config.issuer || !audienceMatches(access, config.audience)) return null;
  if (typeof access.exp !== 'number' || access.exp * 1000 <= now) return null;
  const idToken = readString(payload.id_token);
  if (!idToken) return null;
  const id = decodeJwtPayload(idToken);
  if (!id || id.iss !== config.issuer || !audienceMatches(id, config.clientId) || id.nonce !== nonce) return null;
  if (Array.isArray(id.aud) && id.aud.length > 1 && id.azp !== config.clientId) return null;
  if (typeof id.exp !== 'number' || id.exp * 1000 <= now) return null;
  return { accessToken, idToken, expiresAt: access.exp * 1000 };
};

export type CallbackResult =
  | { readonly kind: 'signed-in'; readonly returnPath: string }
  | { readonly kind: 'signed-out'; readonly reason: 'expired' | 'refused'; readonly returnPath: string };

export const completeLogin = async (
  config: OidcBrowserConfig,
  storage: Storage,
  search: string,
  fetcher: typeof fetch = fetch,
  now = Date.now(),
): Promise<CallbackResult> => {
  const params = new URLSearchParams(search.startsWith('?') ? search.slice(1) : search);
  const transaction = takeTransaction(storage);
  const returnPath = transaction?.returnPath ?? '/';
  if (params.get('error')) {
    clearSessionMemory();
    return { kind: 'signed-out', reason: 'refused', returnPath };
  }
  const code = params.get('code');
  const state = params.get('state');
  if (!transaction || !code || !state || state !== transaction.state) {
    clearSessionMemory();
    return { kind: 'signed-out', reason: 'refused', returnPath };
  }
  const body = new URLSearchParams();
  body.set('grant_type', 'authorization_code');
  body.set('client_id', config.clientId);
  body.set('code', code);
  body.set('redirect_uri', config.redirectUri);
  body.set('code_verifier', transaction.verifier);
  let response: Response;
  try {
    response = await fetcher(config.tokenEndpoint, {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
      body,
    });
  } catch {
    clearSessionMemory();
    return { kind: 'signed-out', reason: 'refused', returnPath };
  }
  if (!response.ok) {
    clearSessionMemory();
    return { kind: 'signed-out', reason: 'refused', returnPath };
  }
  let payload: unknown;
  try {
    payload = await response.json();
  } catch {
    clearSessionMemory();
    return { kind: 'signed-out', reason: 'refused', returnPath };
  }
  const accepted = acceptTokens(config, payload, transaction.nonce, now);
  if (!accepted) {
    clearSessionMemory();
    const expired = isRecord(payload) && typeof payload.access_token === 'string'
      ? decodeJwtPayload(payload.access_token)
      : null;
    const reason = expired && typeof expired.exp === 'number' && expired.exp * 1000 <= now ? 'expired' : 'refused';
    return { kind: 'signed-out', reason, returnPath };
  }
  memory = accepted;
  signedOutReason = 'none';
  armExpiry(accepted.expiresAt);
  notify();
  return { kind: 'signed-in', returnPath };
};

export const signOut = (config: OidcBrowserConfig | null): string | null => {
  clearSessionMemory();
  notify();
  if (!config) return null;
  const url = new URL(config.endSessionEndpoint);
  url.searchParams.set('client_id', config.clientId);
  url.searchParams.set('post_logout_redirect_uri', config.postLogoutRedirectUri);
  return url.toString();
};

export const loadOidcConfig = async (fetcher: typeof fetch = fetch): Promise<OidcBrowserConfig | null> => {
  try {
    const response = await fetcher('/oidc-config.json', { method: 'GET', headers: { Accept: 'application/json' } });
    if (!response.ok) return null;
    const parsed = parseOidcConfig(await response.json());
    if (!parsed) return null;
    const pageOrigin = globalThis.location?.origin;
    if (pageOrigin && new URL(parsed.redirectUri).origin !== pageOrigin) return null;
    return parsed;
  } catch {
    return null;
  }
};
