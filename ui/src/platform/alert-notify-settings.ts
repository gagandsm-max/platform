/**
 * Tenant alert notification settings for Administration.
 * The mail login can be sent on save and is never read back.
 * Core remains the authorization authority. A 401 or 404 is not an empty form.
 */

import { currentAccessToken } from './oidc-session.js';
import { isUuid, loadTenants, type ReadResult, type TenantChoice } from './entity-read.js';

export type NotifyFailureKind = 'signed-out' | 'refused' | 'unavailable' | 'invalid' | 'limited';

export type NotifyResult<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly kind: NotifyFailureKind; readonly message: string };

export type MailSecurity = 'NONE' | 'STARTTLS' | 'TLS';
export type MailAuth = 'PASSWORD' | 'MICROSOFT365' | 'GOOGLE';

const mailSecurity = (value: unknown, startTls: boolean): MailSecurity =>
  value === 'NONE' || value === 'STARTTLS' || value === 'TLS' ? value : startTls ? 'STARTTLS' : 'NONE';

const mailAuth = (value: unknown): MailAuth =>
  value === 'MICROSOFT365' || value === 'GOOGLE' ? value : 'PASSWORD';

export interface NotifySettings {
  readonly emailEnabled: boolean;
  readonly smtpHost: string;
  readonly smtpPort: string;
  readonly smtpStartTls: boolean;
  readonly smtpUsername: string;
  readonly mailLoginSet: boolean;
  readonly mailFrom: string;
  readonly mailTo: string;
  readonly webhookEnabled: boolean;
  readonly webhookUrl: string;
  readonly smtpSecurity: MailSecurity;
  readonly smtpAuth: MailAuth;
  readonly oauthTenant: string;
  readonly oauthClientId: string;
  readonly smtpCaCertificate: string;
}

export interface NotifySave {
  readonly emailEnabled: boolean;
  readonly smtpHost: string;
  readonly smtpPort: string;
  readonly smtpStartTls: boolean;
  readonly smtpUsername: string;
  readonly smtpPassword: string;
  readonly mailFrom: string;
  readonly mailTo: string;
  readonly webhookEnabled: boolean;
  readonly webhookUrl: string;
  readonly smtpSecurity?: MailSecurity;
  readonly smtpAuth?: MailAuth;
  readonly oauthTenant?: string;
  readonly oauthClientId?: string;
  readonly smtpCaCertificate?: string;
}

export interface NotifyTestResult {
  readonly ok: boolean;
  readonly message: string;
}

export const NOTIFY_SIGNED_OUT = 'Sign in to change notification settings.';
export const NOTIFY_REFUSED = 'You do not have permission to change notification settings.';
export const NOTIFY_UNAVAILABLE = 'Notification settings could not be loaded.';
export const NOTIFY_LIMITED = 'Wait before sending another test.';

export const notifySettingsPath = (tenantId: string): string =>
  `/api/v1/tenants/${tenantId}/alert-notifications`;

export const notifyTestPath = (tenantId: string): string =>
  `/api/v1/tenants/${tenantId}/alert-notifications/test`;

export const emptyNotifySettings = (): NotifySettings => ({
  emailEnabled: false,
  smtpHost: '',
  smtpPort: '',
  smtpStartTls: true,
  smtpUsername: '',
  mailLoginSet: false,
  mailFrom: '',
  mailTo: '',
  webhookEnabled: false,
  webhookUrl: '',
  smtpSecurity: 'STARTTLS',
  smtpAuth: 'PASSWORD',
  oauthTenant: '',
  oauthClientId: '',
  smtpCaCertificate: '',
});

const carriesLogin = (payload: unknown): boolean => {
  if (!payload || typeof payload !== 'object') return false;
  const record = payload as Record<string, unknown>;
  return 'smtpPassword' in record || 'password' in record || 'mailLogin' in record;
};

export const parseNotifySettings = (payload: unknown): NotifySettings | null => {
  if (!payload || typeof payload !== 'object' || carriesLogin(payload)) return null;
  const record = payload as Record<string, unknown>;
  if (typeof record.emailEnabled !== 'boolean' || typeof record.webhookEnabled !== 'boolean') return null;
  if (typeof record.smtpStartTls !== 'boolean' || typeof record.mailLoginSet !== 'boolean') return null;
  const port = record.smtpPort;
  if (port != null && (typeof port !== 'number' || !Number.isInteger(port))) return null;
  return {
    emailEnabled: record.emailEnabled,
    smtpHost: text(record.smtpHost),
    smtpPort: port == null ? '' : String(port),
    smtpStartTls: record.smtpStartTls,
    smtpUsername: text(record.smtpUsername),
    mailLoginSet: record.mailLoginSet,
    mailFrom: text(record.mailFrom),
    mailTo: text(record.mailTo),
    webhookEnabled: record.webhookEnabled,
    webhookUrl: text(record.webhookUrl),
    smtpSecurity: mailSecurity(record.smtpSecurity, record.smtpStartTls),
    smtpAuth: mailAuth(record.smtpAuth),
    oauthTenant: text(record.oauthTenant),
    oauthClientId: text(record.oauthClientId),
    smtpCaCertificate: text(record.smtpCaCertificate),
  };
};

export const parseNotifyTest = (payload: unknown): NotifyTestResult | null => {
  if (!payload || typeof payload !== 'object' || carriesLogin(payload)) return null;
  const record = payload as Record<string, unknown>;
  if (typeof record.ok !== 'boolean' || typeof record.message !== 'string') return null;
  if (record.message.length === 0 || record.message.length > 200) return null;
  return { ok: record.ok, message: record.message };
};

export const loadNotifyTenants = async (
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<ReadResult<{ readonly items: readonly TenantChoice[] }>> => {
  const tenants = await loadTenants(signal, fetcher);
  if (tenants.ok !== true) return tenants;
  return { ok: true, value: { items: tenants.value.items } };
};

export const loadNotifySettings = async (
  tenantId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NotifyResult<NotifySettings>> => {
  if (!isUuid(tenantId)) return { ok: false, kind: 'invalid', message: NOTIFY_UNAVAILABLE };
  const result = await notifyRequest(notifySettingsPath(tenantId), 'GET', signal, fetcher);
  if (result.ok !== true) return result;
  const parsed = parseNotifySettings(result.value);
  if (!parsed) return { ok: false, kind: 'invalid', message: NOTIFY_UNAVAILABLE };
  return { ok: true, value: parsed };
};

export const saveNotifySettings = async (
  tenantId: string,
  draft: NotifySave,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NotifyResult<NotifySettings>> => {
  if (!isUuid(tenantId)) return { ok: false, kind: 'invalid', message: 'Notification settings could not be saved.' };
  const port = draft.smtpPort.trim();
  const security = draft.smtpSecurity ?? (draft.smtpStartTls ? 'STARTTLS' : 'NONE');
  const body = {
    emailEnabled: draft.emailEnabled,
    smtpHost: draft.smtpHost.trim() || null,
    smtpPort: port === '' ? null : Number(port),
    smtpStartTls: security === 'STARTTLS',
    smtpSecurity: security,
    smtpAuth: draft.smtpAuth ?? 'PASSWORD',
    oauthTenant: draft.oauthTenant?.trim() || null,
    oauthClientId: draft.oauthClientId?.trim() || null,
    smtpCaCertificate: draft.smtpCaCertificate?.trim() || null,
    smtpUsername: draft.smtpUsername.trim() || null,
    smtpPassword: draft.smtpPassword === '' ? null : draft.smtpPassword,
    mailFrom: draft.mailFrom.trim() || null,
    mailTo: draft.mailTo.trim() || null,
    webhookEnabled: draft.webhookEnabled,
    webhookUrl: draft.webhookUrl.trim() || null,
  };
  const result = await notifyRequest(notifySettingsPath(tenantId), 'PUT', signal, fetcher, body);
  if (result.ok !== true) {
    return result.kind === 'unavailable'
      ? { ok: false, kind: 'unavailable', message: safeSaveMessage(result.message) }
      : result;
  }
  const parsed = parseNotifySettings(result.value);
  if (!parsed) return { ok: false, kind: 'invalid', message: 'Notification settings could not be saved.' };
  return { ok: true, value: parsed };
};

export const sendNotifyTest = async (
  tenantId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NotifyResult<NotifyTestResult>> => {
  if (!isUuid(tenantId)) return { ok: false, kind: 'invalid', message: NOTIFY_UNAVAILABLE };
  const result = await notifyRequest(notifyTestPath(tenantId), 'POST', signal, fetcher);
  if (result.ok !== true) return result;
  const parsed = parseNotifyTest(result.value);
  if (!parsed) return { ok: false, kind: 'invalid', message: 'The test result could not be read.' };
  return { ok: true, value: parsed };
};

const text = (value: unknown): string => (typeof value === 'string' ? value : '');

const safeSaveMessage = (message: string): string =>
  message === NOTIFY_UNAVAILABLE ? 'Notification settings could not be saved.' : message;

const notifyRequest = async (
  path: string,
  method: 'GET' | 'PUT' | 'POST',
  signal: AbortSignal,
  fetcher: typeof fetch,
  body?: unknown,
): Promise<NotifyResult<unknown>> => {
  const token = currentAccessToken();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  let response: Response;
  try {
    response = await fetcher(path, {
      method,
      credentials: 'same-origin',
      headers,
      signal,
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    return { ok: false, kind: 'unavailable', message: NOTIFY_UNAVAILABLE };
  }
  if (response.status === 401) return { ok: false, kind: 'signed-out', message: NOTIFY_SIGNED_OUT };
  if (response.status === 404) return { ok: false, kind: 'refused', message: NOTIFY_REFUSED };
  if (response.status === 429) return { ok: false, kind: 'limited', message: NOTIFY_LIMITED };
  if (response.status === 400) {
    const problem = await readMessage(response);
    return { ok: false, kind: 'invalid', message: problem ?? 'Check the notification settings and try again.' };
  }
  if (response.status === 503) {
    const unavailableCode = await readCode(response);
    if (unavailableCode === 'NCM_SECRET_KEY_UNAVAILABLE') {
      return {
        ok: false,
        kind: 'unavailable',
        message: 'A secret key is not configured on Core, so mail logins cannot be saved yet.',
      };
    }
  }
  if (!response.ok) return { ok: false, kind: 'unavailable', message: NOTIFY_UNAVAILABLE };
  const payload = await readJson(response);
  if (carriesLogin(payload)) return { ok: false, kind: 'invalid', message: NOTIFY_UNAVAILABLE };
  return { ok: true, value: payload };
};

const readJson = async (response: Response): Promise<unknown> => {
  const textBody = await response.text();
  if (!textBody) return null;
  try {
    return JSON.parse(textBody) as unknown;
  } catch {
    return null;
  }
};

const readCode = async (response: Response): Promise<string | null> => {
  const payload = await readJson(response);
  if (!payload || typeof payload !== 'object' || carriesLogin(payload)) return null;
  const code = (payload as Record<string, unknown>).code;
  return typeof code === 'string' && code.length > 0 && code.length <= 80 ? code : null;
};

const readMessage = async (response: Response): Promise<string | null> => {
  const payload = await readJson(response);
  if (!payload || typeof payload !== 'object' || carriesLogin(payload)) return null;
  const message = (payload as Record<string, unknown>).message;
  if (typeof message !== 'string' || message.length === 0 || message.length > 200) return null;
  return message;
};
