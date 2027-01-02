/**
 * Agentless SSH server monitoring: reads and writes over existing Core APIs.
 * A secret is only ever sent. Parsed records keep named fields, so nothing else in a response is kept.
 * Every monitor saved from here pins a host key the operator has confirmed.
 */

import { isUuid, parseEntityPage, type DeviceRow } from './entity-read.js';
import { currentAccessToken } from './oidc-session.js';

export type SshFailureKind = 'signed-out' | 'refused' | 'invalid' | 'unavailable';
export type SshResult<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly kind: SshFailureKind; readonly message: string; readonly status?: number };

export type HostKeyPolicy = 'STRICT' | 'ACCEPT_NEW';
export type SshAuthKind = 'PASSWORD' | 'PRIVATE_KEY';

export interface SshMonitor {
  readonly entityId: string;
  readonly address: string;
  readonly sshPort: number;
  readonly credentialProfileId: string;
  readonly sensorId: string;
  readonly intervalSeconds: number;
  readonly hostKeyPolicy: HostKeyPolicy;
  readonly hostKeySha256: string | null;
  readonly services: readonly string[];
  readonly enabled: boolean;
  readonly lastStatus: string | null;
  readonly lastErrorCode: string | null;
  readonly lastRunAt: string | null;
}

export interface SshSettings {
  readonly sshPort: number;
  readonly credentialProfileId: string;
  readonly sensorId: string;
  readonly intervalSeconds: number;
  readonly hostKeyPolicy: HostKeyPolicy;
  readonly hostKeySha256: string | null;
  readonly services: readonly string[];
  readonly enabled: boolean;
}

export interface SshCredential {
  readonly profileId: string;
  readonly displayName: string;
  readonly username: string;
  readonly authKind: SshAuthKind;
}

export interface SshSensor {
  readonly sensorId: string;
  readonly role: string;
}

export interface SshDraft {
  readonly sshPort: string;
  readonly credentialProfileId: string;
  readonly sensorId: string;
  readonly intervalSeconds: string;
  readonly hostKeySha256: string;
  readonly services: string;
}

export const MAX_SERVICES = 32;
const MAX_SERVICES_LENGTH = 2000;
const MAX_SECRET_BYTES = 16 * 1024;
const INVENTORY_PAGE = 200;
const INVENTORY_PAGES = 10;
const SSH_ROLES = ['NETWORK', 'INFRASTRUCTURE', 'COMBINED'];
const FINGERPRINT = /^SHA256:[A-Za-z0-9+/]{43}$/;
const SERVICE = /^[A-Za-z0-9][A-Za-z0-9@_.:-]{0,127}$/;

const UNEXPECTED = 'Received unexpected SSH monitoring data.';
const UNAVAILABLE = 'SSH monitoring is unavailable right now. Try again.';

const fail = <T>(kind: SshFailureKind, message: string, status?: number): SshResult<T> =>
  ({ ok: false, kind, message, status });

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);
const text = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;
const uuid = (value: unknown): string | null => {
  const id = text(value);
  return id && isUuid(id) ? id : null;
};
const int = (value: unknown): value is number => typeof value === 'number' && Number.isInteger(value);
const optional = (value: unknown): string | null | undefined =>
  value == null ? null : text(value) ?? undefined;

export const parseMonitor = (item: unknown): SshMonitor | null => {
  if (!isRecord(item)) return null;
  const entityId = uuid(item.entityId);
  const address = text(item.address);
  const credentialProfileId = uuid(item.credentialProfileId);
  const sensorId = text(item.sensorId);
  const { sshPort, intervalSeconds, hostKeyPolicy, services, enabled } = item;
  const hostKeySha256 = optional(item.hostKeySha256);
  const lastStatus = optional(item.lastStatus);
  const lastErrorCode = optional(item.lastErrorCode);
  const lastRunAt = optional(item.lastRunAt);
  if (!entityId || !address || !credentialProfileId || !sensorId || !int(sshPort) || !int(intervalSeconds)) return null;
  if (hostKeyPolicy !== 'STRICT' && hostKeyPolicy !== 'ACCEPT_NEW') return null;
  if (hostKeySha256 === undefined || lastStatus === undefined || lastErrorCode === undefined || lastRunAt === undefined) return null;
  if (hostKeySha256 !== null && !FINGERPRINT.test(hostKeySha256)) return null;
  if (typeof enabled !== 'boolean' || !Array.isArray(services) || !services.every((s) => typeof s === 'string')) return null;
  return {
    entityId, address, sshPort, credentialProfileId, sensorId, intervalSeconds, hostKeyPolicy,
    hostKeySha256, services: services as string[], enabled, lastStatus, lastErrorCode, lastRunAt,
  };
};

export const parseCredential = (item: unknown): SshCredential | null => {
  if (!isRecord(item)) return null;
  const profileId = uuid(item.profileId);
  const displayName = text(item.displayName);
  const username = text(item.username);
  const { authKind } = item;
  if (!profileId || !displayName || !username || (authKind !== 'PASSWORD' && authKind !== 'PRIVATE_KEY')) return null;
  return { profileId, displayName, username, authKind };
};

const parseAll = <T>(payload: unknown, parse: (item: unknown) => T | null): SshResult<readonly T[]> => {
  if (!Array.isArray(payload)) return fail('invalid', UNEXPECTED);
  const items: T[] = [];
  for (const raw of payload) {
    const item = parse(raw);
    if (!item) return fail('invalid', UNEXPECTED);
    items.push(item);
  }
  return { ok: true, value: items };
};

const parseOne = <T>(payload: unknown, parse: (item: unknown) => T | null): SshResult<T> => {
  const item = parse(payload);
  return item ? { ok: true, value: item } : fail('invalid', UNEXPECTED);
};

const request = async (
  method: 'GET' | 'POST' | 'PUT',
  path: string,
  signal: AbortSignal | undefined,
  fetcher: typeof fetch,
  body?: unknown,
): Promise<SshResult<unknown>> => {
  const token = currentAccessToken();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  let status: number;
  let payload: unknown = null;
  try {
    const response = await fetcher(path, {
      method, credentials: 'same-origin', headers, signal,
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    status = response.status;
    const raw = await response.text();
    try { payload = raw ? JSON.parse(raw) : null; } catch { payload = null; }
  } catch {
    return fail('unavailable', UNAVAILABLE);
  }
  if (status >= 200 && status < 300) return { ok: true, value: payload };
  const code = isRecord(payload) ? text(payload.code) : null;
  if (status === 401) return fail('signed-out', 'Sign in to manage SSH monitoring.', status);
  if (code === 'CREDENTIAL_PROFILE_NOT_FOUND') return fail('invalid', 'That SSH credential no longer exists.', status);
  if (status === 403 || status === 404) {
    return fail('refused', 'You do not have permission for this, or the item was not found.', status);
  }
  if (code === 'NCM_SECRET_KEY_UNAVAILABLE') {
    return fail('unavailable', 'Credentials cannot be stored until an encryption key is configured on the server.', status);
  }
  if (status === 400 || status === 409 || status === 422) {
    const message = isRecord(payload) ? text(payload.message) : null;
    return fail('invalid', message && message.length <= 200 ? message : 'Check the values and try again.', status);
  }
  return fail('unavailable', UNAVAILABLE, status);
};

const base = (tenantId: string) => `/api/v1/tenants/${tenantId}`;

const then = <T>(result: SshResult<unknown>, parse: (payload: unknown) => SshResult<T>): SshResult<T> =>
  result.ok === true ? parse(result.value) : result;

export const loadMonitors = async (tenantId: string, signal?: AbortSignal, fetcher: typeof fetch = fetch) =>
  then(await request('GET', `${base(tenantId)}/ssh-monitors`, signal, fetcher), (p) => parseAll(p, parseMonitor));

export const loadCredentials = async (tenantId: string, signal?: AbortSignal, fetcher: typeof fetch = fetch) =>
  then(await request('GET', `${base(tenantId)}/credential-profiles`, signal, fetcher), (p) => parseAll(p, parseCredential));

export const loadSshSensors = async (
  tenantId: string, signal?: AbortSignal, fetcher: typeof fetch = fetch,
): Promise<SshResult<readonly SshSensor[]>> =>
  then(await request('GET', `${base(tenantId)}/sensors`, signal, fetcher), (payload) => {
    if (!Array.isArray(payload)) return fail('invalid', UNEXPECTED);
    const sensors: SshSensor[] = [];
    for (const item of payload) {
      const sensorId = isRecord(item) ? text(item.sensorId) : null;
      const role = isRecord(item) ? text(item.role) : null;
      if (!isRecord(item) || !sensorId || !role) return fail('invalid', UNEXPECTED);
      if (item.status === 'ACTIVE' && SSH_ROLES.includes(role)) sensors.push({ sensorId, role });
    }
    return { ok: true, value: sensors };
  });

export interface SshInventory {
  readonly devices: readonly DeviceRow[];
  readonly truncated: boolean;
}

export const loadInventory = async (
  tenantId: string, signal?: AbortSignal, fetcher: typeof fetch = fetch,
): Promise<SshResult<SshInventory>> => {
  const devices: DeviceRow[] = [];
  for (let page = 1; page <= INVENTORY_PAGES; page += 1) {
    const result = await request('GET', `${base(tenantId)}/entities?page=${page}&limit=${INVENTORY_PAGE}`, signal, fetcher);
    if (result.ok !== true) return result;
    const parsed = parseEntityPage(result.value);
    if (!parsed) return fail('invalid', UNEXPECTED);
    devices.push(...parsed.items);
    if (!parsed.hasMore) return { ok: true, value: { devices, truncated: false } };
  }
  return { ok: true, value: { devices, truncated: true } };
};

const addressOf = (payload: unknown): string | null => (isRecord(payload) ? text(payload.address) : null);

/** The device's primary address, or null when it has none. */
export const loadPrimaryAddress = async (
  tenantId: string, entityId: string, signal?: AbortSignal, fetcher: typeof fetch = fetch,
): Promise<SshResult<string | null>> => {
  const result = await request('GET', `${base(tenantId)}/entities/${entityId}/management-endpoints/primary`, signal, fetcher);
  if (result.ok !== true) return result.status === 404 ? { ok: true, value: null } : result;
  return parseOne(result.value, addressOf);
};

export interface SshAddress {
  readonly addressType: 'IPV4' | 'IPV6' | 'FQDN';
  readonly address: string;
}

/** Mirrors Core's address rules closely enough to refuse a bad address before a device is created. */
export const parseAddress = (raw: string): SshAddress | null => {
  const value = raw.trim();
  if (!value || value.length > 253) return null;
  if (/^(\d{1,3}\.){3}\d{1,3}$/.test(value)) {
    const octets = value.split('.').map(Number);
    return octets.every((o) => o <= 255) ? { addressType: 'IPV4', address: octets.join('.') } : null;
  }
  if (value.includes(':')) {
    const bare = value.replace(/^\[(.*)\]$/, '$1').toLowerCase();
    if (!/^[0-9a-f:]+$/.test(bare)) return null;
    try { new URL(`http://[${bare}]/`); } catch { return null; }
    return { addressType: 'IPV6', address: bare };
  }
  const fqdn = value.toLowerCase().replace(/\.$/, '');
  const labels = fqdn.split('.');
  return labels.length >= 2 && labels.every((l) => /^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/.test(l))
    ? { addressType: 'FQDN', address: fqdn } : null;
};

/** Accepts a bare fingerprint or a line of `ssh-keygen -l` output. */
export const normalizeFingerprint = (raw: string): string | null => {
  const value = raw.trim();
  if (FINGERPRINT.test(value)) return value;
  const match = /^\d+\s+(SHA256:[A-Za-z0-9+/]{43})(\s|$)/.exec(value);
  return match ? match[1] : null;
};

export const emptyDraft = (sensorId = ''): SshDraft => ({
  sshPort: '22', credentialProfileId: '', sensorId, intervalSeconds: '60', hostKeySha256: '', services: '',
});

export const draftFrom = (monitor: SshMonitor): SshDraft => ({
  sshPort: String(monitor.sshPort),
  credentialProfileId: monitor.credentialProfileId,
  sensorId: monitor.sensorId,
  intervalSeconds: String(monitor.intervalSeconds),
  hostKeySha256: monitor.hostKeySha256 ?? '',
  services: monitor.services.join(', '),
});

const bounded = (raw: string, min: number, max: number): number | null => {
  if (!/^\d{1,5}$/.test(raw.trim())) return null;
  const value = Number(raw.trim());
  return value >= min && value <= max ? value : null;
};

export const settingsFrom = (draft: SshDraft, enabled: boolean): SshResult<SshSettings> => {
  const sshPort = bounded(draft.sshPort, 1, 65535);
  if (sshPort === null) return fail('invalid', 'SSH port must be between 1 and 65535.');
  const intervalSeconds = bounded(draft.intervalSeconds, 60, 3600);
  if (intervalSeconds === null) return fail('invalid', 'Interval must be between 60 and 3600 seconds.');
  if (!draft.sensorId) return fail('invalid', 'Choose a Sensor.');
  if (!draft.credentialProfileId) return fail('invalid', 'Choose an SSH credential.');
  const hostKeySha256 = normalizeFingerprint(draft.hostKeySha256);
  if (!hostKeySha256) return fail('invalid', 'Enter the host key fingerprint in the form SHA256: followed by 43 characters.');
  const services = Array.from(new Set(draft.services.split(/[\s,]+/).filter(Boolean)));
  if (services.length > MAX_SERVICES || services.join(',').length > MAX_SERVICES_LENGTH) {
    return fail('invalid', `Enter at most ${MAX_SERVICES} services.`);
  }
  const bad = services.find((s) => !SERVICE.test(s));
  if (bad) return fail('invalid', `"${bad.slice(0, 60)}" is not a valid systemd service name.`);
  return {
    ok: true,
    value: {
      sshPort, credentialProfileId: draft.credentialProfileId, sensorId: draft.sensorId, intervalSeconds,
      hostKeyPolicy: 'STRICT', hostKeySha256, services, enabled,
    },
  };
};

/** Stopping a monitor keeps its settings exactly as stored. */
export const disabledSettings = (m: SshMonitor): SshSettings => ({
  sshPort: m.sshPort, credentialProfileId: m.credentialProfileId, sensorId: m.sensorId,
  intervalSeconds: m.intervalSeconds, hostKeyPolicy: m.hostKeyPolicy, hostKeySha256: m.hostKeySha256,
  services: m.services, enabled: false,
});

export const saveMonitor = async (
  tenantId: string, entityId: string, settings: SshSettings, fetcher: typeof fetch = fetch,
): Promise<SshResult<SshMonitor>> =>
  then(await request('PUT', `${base(tenantId)}/entities/${entityId}/ssh-monitor`, undefined, fetcher, settings),
    (p) => parseOne(p, parseMonitor));

export interface CredentialInput {
  readonly displayName: string;
  readonly username: string;
  readonly authKind: SshAuthKind;
  readonly secret: string;
}

export const credentialProblem = (input: CredentialInput): string | null => {
  if (!input.displayName.trim() || !input.username.trim()) return 'Enter a name and a username.';
  if (!input.secret) return input.authKind === 'PASSWORD' ? 'Enter the password.' : 'Enter the private key.';
  if (new TextEncoder().encode(input.secret).length > MAX_SECRET_BYTES) return 'The secret must be at most 16 KiB.';
  if (input.authKind === 'PRIVATE_KEY' && !/-----BEGIN [A-Z ]*PRIVATE KEY-----/.test(input.secret)) {
    return 'Paste a private key, including its BEGIN and END lines.';
  }
  return null;
};

export const createCredential = async (
  tenantId: string, input: CredentialInput, fetcher: typeof fetch = fetch,
): Promise<SshResult<SshCredential>> => {
  const problem = credentialProblem(input);
  if (problem) return fail('invalid', problem);
  const result = await request('POST', `${base(tenantId)}/credential-profiles`, undefined, fetcher, {
    displayName: input.displayName.trim(), username: input.username.trim(), authKind: input.authKind, secret: input.secret,
  });
  // A refusal that echoes the secret is never shown.
  if (result.ok !== true && input.secret.length >= 4 && result.message.includes(input.secret)) {
    return fail(result.kind, 'The credential could not be saved.', result.status);
  }
  return then(result, (p) => parseOne(p, parseCredential));
};

export interface SshTarget {
  /** Null until a new server has been created. */
  readonly entityId: string | null;
  readonly name: string;
  readonly address: string;
  /** Set when this address still has to be stored on the device. */
  readonly newAddress: SshAddress | null;
}

export interface SshSaveOutcome {
  /** What exists now, so that a retry does not create the server again. */
  readonly target: SshTarget;
  readonly result: SshResult<SshMonitor>;
}

export const ADDRESS_MOVED = 'The address of this server changed while you were reviewing. Review it again.';

export const saveTarget = async (
  tenantId: string, start: SshTarget, settings: SshSettings, fetcher: typeof fetch = fetch,
): Promise<SshSaveOutcome> => {
  let target = start;
  if (target.entityId === null) {
    const created = then(await request('POST', `${base(tenantId)}/entities`, undefined, fetcher, {
      entityType: 'server', displayName: target.name, lifecycleState: 'ACTIVE',
    }), (p) => parseOne(p, (v) => (isRecord(v) ? uuid(v.entityId) : null)));
    if (created.ok !== true) return { target, result: created };
    target = { ...target, entityId: created.value };
  }
  const entityId = target.entityId as string;
  if (target.newAddress) {
    const stored = then(await request('POST', `${base(tenantId)}/entities/${entityId}/management-endpoints`, undefined, fetcher, {
      ...target.newAddress, primary: true,
    }), (p) => parseOne(p, addressOf));
    if (stored.ok !== true) return { target, result: stored };
    target = { ...target, address: stored.value, newAddress: null };
  } else {
    const current = await loadPrimaryAddress(tenantId, entityId, undefined, fetcher);
    if (current.ok !== true) return { target, result: current };
    if (current.value !== target.address) {
      return { target: { ...target, address: current.value ?? '' }, result: fail('invalid', ADDRESS_MOVED) };
    }
  }
  return { target, result: await saveMonitor(tenantId, entityId, settings, fetcher) };
};

const ERRORS: Record<string, string> = {
  SSHMON_CONNECT_FAILED: 'Could not connect',
  SSHMON_TIMEOUT: 'Timed out',
  SSHMON_AUTH_FAILED: 'Login refused',
  SSHMON_HOST_KEY_MISMATCH: 'Host key does not match',
  SSHMON_ADDRESS_CHANGED: 'Address changed, review needed',
  SSHMON_NO_ENDPOINT: 'No management address',
  SSHMON_SENSOR_NOT_ALLOWED: 'Sensor may not monitor this server',
  SSHMON_CREDENTIAL_UNAVAILABLE: 'Credential unavailable',
  SSHMON_OUTPUT_INCOMPLETE: 'Incomplete output from server',
  SSHMON_INVALID_REQUEST: 'Invalid request or private key',
};

export const monitorStatus = (m: SshMonitor): string => {
  if (!m.enabled) return 'Disabled';
  if (m.lastStatus === 'OK') return 'Collecting';
  if (m.lastStatus === 'FAILED') {
    const code = m.lastErrorCode ?? '';
    return Object.prototype.hasOwnProperty.call(ERRORS, code) ? ERRORS[code] : `Failed${code ? ` (${code})` : ''}`;
  }
  return m.hostKeySha256 ? 'Waiting for first reading' : 'Waiting to read host key';
};

export const hostKeyState = (m: SshMonitor): string => {
  if (!m.hostKeySha256) return 'Not recorded';
  return m.hostKeyPolicy === 'STRICT' ? 'Pinned' : 'Accepted on first use';
};

export const endpointLabel = (address: string, port: number): string =>
  `${address.includes(':') ? `[${address}]` : address}:${port}`;
