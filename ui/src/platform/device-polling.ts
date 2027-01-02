/**
 * Tenant-authorized SNMP credential profile and polling device lifecycle client.
 * Secrets are write-only on submit and never echoed back or stored in client persistence.
 */

import { isUuid } from './entity-read.js';
import { currentAccessToken } from './oidc-session.js';

export type SnmpProfileType = 'SNMP_V1' | 'SNMP_V2C' | 'SNMP_V3';
export type SnmpAuthKind = 'COMMUNITY' | 'V3_NO_AUTH_NO_PRIV' | 'V3_AUTH_NO_PRIV' | 'V3_AUTH_PRIV';
export type SnmpAuthProtocol = 'SHA256' | 'SHA512' | 'SHA1' | 'MD5';
export type SnmpPrivProtocol = 'AES128' | 'AES256' | 'DES';
export type PollProtocol = 'SNMP' | 'ICMP';

export interface SnmpCredentialRecord {
  readonly profileId: string;
  readonly tenantId: string;
  readonly displayName: string;
  readonly profileType: SnmpProfileType;
  readonly authKind: SnmpAuthKind;
  readonly username: string;
  readonly authProtocol: string | null;
  readonly privProtocol: string | null;
  readonly secretConfigured: boolean;
  readonly createdBy: string;
  readonly createdAt: string;
}

export interface TenantSensorRecord {
  readonly sensorId: string;
  readonly siteId: string | null;
  readonly role: string;
  readonly status: string;
}

export interface PollDeviceRecord {
  readonly entityId: string;
  readonly tenantId: string;
  readonly displayName: string;
  readonly entityType: string;
  readonly endpointId: string;
  readonly addressType: 'IPV4' | 'IPV6' | 'FQDN';
  readonly address: string;
  readonly sensorId: string;
  readonly protocol: PollProtocol;
  readonly snmpPort: number;
  readonly intervalSeconds: number;
  readonly icmpEnabled: boolean;
  readonly credentialProfileId: string | null;
  readonly credentialDisplayName: string | null;
  readonly credentialType: string | null;
  readonly enabled: boolean;
  readonly activeGrantId: string | null;
  readonly activeIcmpGrantId: string | null;
  readonly assignmentGeneration: number | null;
  readonly updatedAt: string;
}

export interface SnmpCredentialDraft {
  readonly displayName: string;
  readonly profileType: SnmpProfileType;
  readonly authKind: SnmpAuthKind;
  readonly username: string;
  readonly authProtocol: SnmpAuthProtocol;
  readonly privProtocol: SnmpPrivProtocol;
  readonly secret: string;
  readonly privSecret: string;
}

export interface PollDeviceDraft {
  readonly displayName: string;
  readonly entityType: string;
  readonly address: string;
  readonly sensorId: string;
  readonly protocol: PollProtocol;
  readonly snmpPort: string;
  readonly intervalSeconds: string;
  readonly icmpEnabled: boolean;
  readonly credentialProfileId: string;
}

export type ClientResult<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly message: string };

const MIN_INTERVAL_SECONDS = 10;
const MAX_INTERVAL_SECONDS = 86_400;

export const emptySnmpCredentialDraft = (): SnmpCredentialDraft => ({
  displayName: '',
  profileType: 'SNMP_V2C',
  authKind: 'COMMUNITY',
  username: '',
  authProtocol: 'SHA256',
  privProtocol: 'AES128',
  secret: '',
  privSecret: '',
});

export const emptyPollDeviceDraft = (
  sensorId: string = '',
  credentialProfileId: string = '',
): PollDeviceDraft => ({
  displayName: '',
  entityType: 'NETWORK_DEVICE',
  address: '',
  sensorId,
  protocol: 'SNMP',
  snmpPort: '161',
  intervalSeconds: '30',
  icmpEnabled: true,
  credentialProfileId,
});

export const draftFromPollDevice = (device: PollDeviceRecord): PollDeviceDraft => ({
  displayName: device.displayName,
  entityType: device.entityType,
  address: device.address,
  sensorId: device.sensorId,
  protocol: device.protocol,
  snmpPort: String(device.snmpPort),
  intervalSeconds: String(device.intervalSeconds),
  icmpEnabled: device.icmpEnabled ?? true,
  credentialProfileId: device.credentialProfileId ?? '',
});

export const validateSnmpCredentialDraft = (
  draft: SnmpCredentialDraft,
): ClientResult<Record<string, unknown>> => {
  const displayName = draft.displayName.trim();
  if (displayName.length === 0 || displayName.length > 128) {
    return { ok: false, message: 'Enter a credential profile name (1 to 128 characters).' };
  }
  if (draft.profileType === 'SNMP_V1' || draft.profileType === 'SNMP_V2C') {
    if (draft.secret.length === 0 || draft.secret.length > 1024) {
      return {
        ok: false,
        message: `Enter an ${draft.profileType === 'SNMP_V1' ? 'SNMPv1' : 'SNMPv2c'} community string.`,
      };
    }
    return {
      ok: true,
      value: {
        displayName,
        profileType: draft.profileType,
        authKind: 'COMMUNITY',
        secret: draft.secret,
      },
    };
  }
  const username = draft.username.trim();
  if (username.length === 0 || username.length > 128) {
    return { ok: false, message: 'Enter an SNMPv3 username.' };
  }
  if (draft.authKind === 'V3_AUTH_NO_PRIV' && draft.secret.length === 0) {
    return { ok: false, message: 'Enter the SNMPv3 authentication passphrase.' };
  }
  if (draft.authKind === 'V3_AUTH_PRIV') {
    if (draft.secret.length === 0 || draft.privSecret.length === 0) {
      return { ok: false, message: 'Enter both SNMPv3 authentication and privacy passphrases.' };
    }
  }
  return {
    ok: true,
    value: {
      displayName,
      profileType: 'SNMP_V3',
      authKind: draft.authKind === 'COMMUNITY' ? 'V3_AUTH_PRIV' : draft.authKind,
      username,
      authProtocol: draft.authKind === 'V3_NO_AUTH_NO_PRIV' ? null : draft.authProtocol,
      privProtocol: draft.authKind === 'V3_AUTH_PRIV' ? draft.privProtocol : null,
      secret: draft.authKind === 'V3_NO_AUTH_NO_PRIV' ? null : draft.secret,
      privSecret: draft.authKind === 'V3_AUTH_PRIV' ? draft.privSecret : null,
    },
  };
};

export const validatePollDeviceDraft = (
  draft: PollDeviceDraft,
): ClientResult<Record<string, unknown>> => {
  const displayName = draft.displayName.trim();
  if (displayName.length === 0 || displayName.length > 200) {
    return { ok: false, message: 'Enter a device name (1 to 200 characters).' };
  }
  const address = draft.address.trim();
  if (address.length === 0 || address.length > 255) {
    return { ok: false, message: 'Enter the device IPv4/IPv6 address or FQDN.' };
  }
  const sensorId = draft.sensorId.trim();
  if (sensorId.length === 0) {
    return { ok: false, message: 'Select an enrolled Sensor to run polling.' };
  }
  const interval = Number(draft.intervalSeconds.trim());
  if (!Number.isInteger(interval) || interval < MIN_INTERVAL_SECONDS || interval > MAX_INTERVAL_SECONDS) {
    return {
      ok: false,
      message: `Polling interval must be an integer between ${MIN_INTERVAL_SECONDS} and ${MAX_INTERVAL_SECONDS} seconds.`,
    };
  }
  const snmpPort = draft.protocol === 'ICMP' ? 161 : Number(draft.snmpPort.trim());
  if (draft.protocol === 'SNMP' && (!Number.isInteger(snmpPort) || snmpPort < 1 || snmpPort > 65_535)) {
    return { ok: false, message: 'SNMP port must be an integer between 1 and 65535.' };
  }
  if (draft.protocol === 'SNMP' && !isUuid(draft.credentialProfileId)) {
    return { ok: false, message: 'Select an SNMP credential profile.' };
  }
  return {
    ok: true,
    value: {
      displayName,
      entityType: draft.entityType.trim() || 'NETWORK_DEVICE',
      address,
      sensorId,
      protocol: draft.protocol,
      snmpPort,
      intervalSeconds: interval,
      icmpEnabled: draft.protocol === 'ICMP' ? true : draft.icmpEnabled,
      credentialProfileId: draft.protocol === 'SNMP' ? draft.credentialProfileId : null,
      enabled: true,
    },
  };
};

/** Only an active network-capable Sensor runs device polling. */
export const defaultPollSensorId = (sensors: readonly TenantSensorRecord[]): string =>
  sensors.find((s) => s.status === 'ACTIVE' && (s.role === 'NETWORK' || s.role === 'COMBINED'))?.sensorId ?? '';

export const pollDeviceStatus = (device: PollDeviceRecord): string => {
  if (!device.enabled) return 'Disabled';
  const missing = !device.activeGrantId || (device.protocol === 'SNMP' && device.icmpEnabled && !device.activeIcmpGrantId);
  return missing ? 'Enabled, not polling (no active assignment)' : 'Enabled';
};

/** A secret typed for one SNMP version is never carried over to another. */
export const withSnmpProfileType = (draft: SnmpCredentialDraft, profileType: SnmpProfileType): SnmpCredentialDraft => ({
  ...draft,
  profileType,
  authKind: profileType === 'SNMP_V3' ? 'V3_AUTH_PRIV' : 'COMMUNITY',
  secret: '',
  privSecret: '',
});

const authHeaders = (json: boolean = false): Record<string, string> => {
  const headers: Record<string, string> = {};
  const token = currentAccessToken();
  if (token) headers.Authorization = `Bearer ${token}`;
  if (json) headers['Content-Type'] = 'application/json';
  return headers;
};

const readErrorMessage = async (response: Response, fallback: string): Promise<string> => {
  try {
    const parsed = (await response.json()) as { readonly message?: unknown };
    if (typeof parsed.message === 'string' && parsed.message.trim().length > 0) {
      return parsed.message.trim();
    }
  } catch {
    // Use fallback when body is unreadable.
  }
  return fallback;
};

const fetchJson = async <T>(
  url: string,
  init: RequestInit,
  fallbackError: string,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<T>> => {
  let response: Response;
  try {
    response = await fetchFn(url, init);
  } catch {
    return { ok: false, message: 'Network error communicating with monitoring API.' };
  }
  if (!response.ok) {
    return { ok: false, message: await readErrorMessage(response, fallbackError) };
  }
  if (response.status === 204) {
    return { ok: true, value: undefined as unknown as T };
  }
  try {
    return { ok: true, value: (await response.json()) as T };
  } catch {
    return { ok: false, message: 'Unexpected response format from monitoring API.' };
  }
};

export const loadSnmpCredentials = (
  tenantId: string,
  signal?: AbortSignal,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<readonly SnmpCredentialRecord[]>> =>
  !isUuid(tenantId)
    ? Promise.resolve({ ok: false, message: 'Valid tenant selection is required.' })
    : fetchJson(
        `/api/v1/tenants/${tenantId}/snmp-credentials`,
        { method: 'GET', headers: authHeaders(), signal },
        'Unable to load SNMP credential profiles.',
        fetchFn,
      );

export const createSnmpCredential = (
  tenantId: string,
  draft: SnmpCredentialDraft,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<SnmpCredentialRecord>> => {
  if (!isUuid(tenantId)) return Promise.resolve({ ok: false, message: 'Valid tenant selection is required.' });
  const validated = validateSnmpCredentialDraft(draft);
  if (!validated.ok) return Promise.resolve({ ok: false, message: (validated as { readonly message: string }).message });
  return fetchJson(
    `/api/v1/tenants/${tenantId}/snmp-credentials`,
    { method: 'POST', headers: authHeaders(true), body: JSON.stringify(validated.value) },
    'Unable to save SNMP credential profile.',
    fetchFn,
  );
};

export const deleteSnmpCredential = (
  tenantId: string,
  profileId: string,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<void>> =>
  !isUuid(tenantId) || !isUuid(profileId)
    ? Promise.resolve({ ok: false, message: 'Valid tenant and credential selection are required.' })
    : fetchJson(
        `/api/v1/tenants/${tenantId}/snmp-credentials/${profileId}`,
        { method: 'DELETE', headers: authHeaders() },
        'Unable to delete SNMP credential profile.',
        fetchFn,
      );

export const loadTenantSensors = (
  tenantId: string,
  signal?: AbortSignal,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<readonly TenantSensorRecord[]>> =>
  !isUuid(tenantId)
    ? Promise.resolve({ ok: false, message: 'Valid tenant selection is required.' })
    : fetchJson(
        `/api/v1/tenants/${tenantId}/sensors`,
        { method: 'GET', headers: authHeaders(), signal },
        'Unable to load Sensors for this tenant.',
        fetchFn,
      );

export const loadPollDevices = (
  tenantId: string,
  signal?: AbortSignal,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<readonly PollDeviceRecord[]>> =>
  !isUuid(tenantId)
    ? Promise.resolve({ ok: false, message: 'Valid tenant selection is required.' })
    : fetchJson(
        `/api/v1/tenants/${tenantId}/poll-devices`,
        { method: 'GET', headers: authHeaders(), signal },
        'Unable to load polled device configurations.',
        fetchFn,
      );

export const createPollDevice = (
  tenantId: string,
  draft: PollDeviceDraft,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<PollDeviceRecord>> => {
  if (!isUuid(tenantId)) return Promise.resolve({ ok: false, message: 'Valid tenant selection is required.' });
  const validated = validatePollDeviceDraft(draft);
  if (!validated.ok) return Promise.resolve({ ok: false, message: (validated as { readonly message: string }).message });
  return fetchJson(
    `/api/v1/tenants/${tenantId}/poll-devices`,
    { method: 'POST', headers: authHeaders(true), body: JSON.stringify(validated.value) },
    'Unable to add device for polling.',
    fetchFn,
  );
};

export const updatePollDevice = (
  tenantId: string,
  entityId: string,
  draft: PollDeviceDraft,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<PollDeviceRecord>> => {
  if (!isUuid(tenantId) || !isUuid(entityId)) {
    return Promise.resolve({ ok: false, message: 'Valid tenant and device are required.' });
  }
  const validated = validatePollDeviceDraft(draft);
  if (!validated.ok) return Promise.resolve({ ok: false, message: (validated as { readonly message: string }).message });
  // Omitting `enabled` keeps the stored state, so an edit never resumes a paused device.
  const { enabled: _enabled, ...changes } = validated.value;
  return fetchJson(
    `/api/v1/tenants/${tenantId}/poll-devices/${entityId}`,
    { method: 'PUT', headers: authHeaders(true), body: JSON.stringify(changes) },
    'Unable to update device polling settings.',
    fetchFn,
  );
};

export const setPollDeviceEnabled = (
  tenantId: string,
  entityId: string,
  enabled: boolean,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<PollDeviceRecord>> =>
  !isUuid(tenantId) || !isUuid(entityId)
    ? Promise.resolve({ ok: false, message: 'Valid tenant and device are required.' })
    : fetchJson(
        `/api/v1/tenants/${tenantId}/poll-devices/${entityId}/${enabled ? 'enable' : 'disable'}`,
        { method: 'POST', headers: authHeaders() },
        `Unable to ${enabled ? 'enable' : 'disable'} device polling.`,
        fetchFn,
      );

export interface DeviceDependency {
  readonly entityId: string;
  readonly upstreamEntityId: string;
}

export const loadDeviceDependencies = (
  tenantId: string,
  signal?: AbortSignal,
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<readonly DeviceDependency[]>> =>
  !isUuid(tenantId)
    ? Promise.resolve({ ok: false, message: 'Valid tenant selection is required.' })
    : fetchJson(
        `/api/v1/tenants/${tenantId}/entities/upstreams`,
        { method: 'GET', headers: authHeaders(), signal },
        'Unable to load device dependencies.',
        fetchFn,
      );

export const setDeviceUpstreams = (
  tenantId: string,
  entityId: string,
  upstreamEntityIds: readonly string[],
  fetchFn: typeof fetch = fetch,
): Promise<ClientResult<unknown>> =>
  !isUuid(tenantId) || !isUuid(entityId) || !upstreamEntityIds.every(isUuid)
    ? Promise.resolve({ ok: false, message: 'Valid tenant and devices are required.' })
    : fetchJson(
        `/api/v1/tenants/${tenantId}/entities/${entityId}/upstream`,
        { method: 'PUT', headers: authHeaders(true), body: JSON.stringify({ upstreamEntityIds }) },
        'Unable to save the upstream device.',
        fetchFn,
      );

/** The device's upstreams after one of its two choices changes; an empty choice removes it. */
export const chosenUpstreams = (current: readonly string[], slot: 0 | 1, chosen: string): readonly string[] => {
  const next = [current[0] ?? '', current[1] ?? ''];
  next[slot] = chosen;
  return [...new Set(next.filter((id) => id !== ''))];
};

/** Most devices one upstream list offers at once; searching narrows to the rest. */
export const UPSTREAM_CHOICE_LIMIT = 50;

/** Ids offered for one slot: the current choice first, then matches that are not the device or the other slot. */
export const upstreamChoices = (
  devices: readonly PollDeviceRecord[],
  entityId: string,
  draft: readonly string[],
  slot: 0 | 1,
  search: string,
): readonly string[] => {
  const chosen = draft[slot];
  const other = draft[slot === 0 ? 1 : 0];
  const wanted = search.trim().toLowerCase();
  const ids: string[] = chosen ? [chosen] : [];
  for (const device of devices) {
    if (ids.length >= UPSTREAM_CHOICE_LIMIT) break;
    const id = device.entityId;
    if (id !== entityId && id !== chosen && id !== other && device.displayName.toLowerCase().includes(wanted)) {
      ids.push(id);
    }
  }
  return ids;
};
