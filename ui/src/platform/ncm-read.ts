/**
 * Read-only NCM configuration reads for UI-062 and UI-063.
 * Calls only the existing redacted GET routes. Does not trigger backup,
 * push, restore, or compliance. Core remains the authorization authority.
 * A 401 is signed out. Core conceals a refused read as 404. Neither is an empty estate.
 * Responses are never logged.
 */

import { currentAccessToken } from './oidc-session.js';
import { isUuid, loadTenants, type PageSlice, type ReadResult, type TenantChoice } from './entity-read.js';

export type NcmFailureKind = 'signed-out' | 'refused' | 'unavailable' | 'invalid';

export type NcmReadResult<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly kind: NcmFailureKind; readonly message: string };

export const NCM_DEVICE_STATUSES = ['DISABLED', 'FAILING', 'NEVER_BACKED_UP', 'STALE', 'CURRENT'] as const;
export type NcmDeviceStatus = (typeof NCM_DEVICE_STATUSES)[number];

export interface NcmDeviceRow {
  readonly entityId: string;
  readonly displayName: string;
  readonly status: NcmDeviceStatus;
  readonly lastSuccessAt: string | null;
  readonly versionCount: number;
}

export interface NcmVersionRow {
  readonly configVersionId: string;
  readonly entityId: string;
  readonly scope: string;
  readonly sizeBytes: number;
  readonly previousVersionId: string | null;
  readonly capturedAt: string;
}

export interface NcmVersionContent {
  readonly version: NcmVersionRow;
  readonly redactedContent: string;
}

export interface NcmDiff {
  readonly from: string;
  readonly to: string;
  readonly unifiedDiff: string;
}

export const NCM_EMPTY_DEVICES =
  'No configured backup devices. Core returned an authorized empty device page for this tenant. This is a normal state.';

export const NCM_EMPTY_VERSIONS =
  'No configuration versions. Core returned an authorized empty version list for this device. This is a normal state.';

export const NCM_SIGNED_OUT =
  'Core rejected the configuration read because the browser session is not authenticated. Sign in to read configuration backups. No configuration is shown.';

export const NCM_REFUSED =
  'Core refused this configuration read. The account may lack permission, or the resource is concealed. No configuration is shown.';

const PAGE_LIMIT = 50;
const MAX_DEVICE_SCAN_PAGES = 100;
const MAX_CONTENT_CHARS = 4 * 1024 * 1024 + 64;
const MAX_DIFF_CHARS = 8 * 1024 * 1024;
const STATUS_SET = new Set<string>(NCM_DEVICE_STATUSES);

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const readString = (value: unknown): string | null =>
  typeof value === 'string' && value.trim() !== '' ? value : null;

const readUuid = (value: unknown): string | null => {
  const text = readString(value);
  return text && isUuid(text) ? text : null;
};

const readOptionalTime = (value: unknown): string | null | undefined => {
  if (value == null) return null;
  return readString(value) ?? undefined;
};

export const ncmFailureMessage = (kind: NcmFailureKind): string => {
  switch (kind) {
    case 'signed-out':
      return NCM_SIGNED_OUT;
    case 'refused':
      return NCM_REFUSED;
    case 'invalid':
      return 'Core returned a configuration payload that does not match the redacted read contract. No configuration is shown.';
    default:
      return 'The configuration read could not be completed. No configuration is shown.';
  }
};

export const classifyNcmStatus = (status: number): NcmFailureKind | null => {
  if (status === 401) return 'signed-out';
  if (status === 403 || status === 404) return 'refused';
  if (status >= 200 && status < 300) return null;
  return 'unavailable';
};

export const lastBackupLabel = (lastSuccessAt: string | null): string =>
  lastSuccessAt ?? 'No successful backup';

export type NcmOverviewTabPlan =
  | { readonly kind: 'devices' }
  | { readonly kind: 'unavailable'; readonly message: string };

export type NcmDeviceTabPlan =
  | { readonly kind: 'current' }
  | { readonly kind: 'versions' }
  | { readonly kind: 'diff' }
  | { readonly kind: 'unavailable'; readonly message: string };

export const ncmOverviewTabPlan = (tab: string): NcmOverviewTabPlan => {
  if (tab === '' || tab === 'Overview' || tab === 'Devices' || tab === 'Backups') return { kind: 'devices' };
  return {
    kind: 'unavailable',
    message: `The ${tab || 'selected'} view is not part of this read-only backup screen. Backup, compliance, jobs, and approvals are not requested.`,
  };
};

export const ncmDeviceTabPlan = (tab: string): NcmDeviceTabPlan => {
  if (tab === '' || tab === 'Current Configuration') return { kind: 'current' };
  if (tab === 'Versions') return { kind: 'versions' };
  if (tab === 'Diff') return { kind: 'diff' };
  return {
    kind: 'unavailable',
    message: `The ${tab || 'selected'} view is not part of this read-only configuration screen. Compliance, history jobs, and changes are not requested.`,
  };
};

export const ncmDevicesPath = (tenantId: string, page: number): string =>
  `/api/v1/tenants/${tenantId}/ncm/devices?page=${page}&limit=${PAGE_LIMIT}`;

export const ncmVersionsPath = (tenantId: string, entityId: string): string =>
  `/api/v1/tenants/${tenantId}/entities/${entityId}/configs`;

export const ncmVersionPath = (tenantId: string, entityId: string, versionId: string): string =>
  `/api/v1/tenants/${tenantId}/entities/${entityId}/configs/${versionId}`;

export const ncmDiffPath = (tenantId: string, from: string, to: string): string =>
  `/api/v1/tenants/${tenantId}/ncm/diffs?from=${from}&to=${to}`;

const parseDevice = (item: unknown): NcmDeviceRow | null => {
  if (!isRecord(item)) return null;
  const entityId = readUuid(item.entityId);
  const displayName = readString(item.displayName);
  const status = readString(item.status);
  const lastSuccessAt = readOptionalTime(item.lastSuccessAt);
  if (!entityId || !displayName || !status || !STATUS_SET.has(status) || lastSuccessAt === undefined) return null;
  if (typeof item.versionCount !== 'number' || !Number.isInteger(item.versionCount) || item.versionCount < 0) return null;
  return {
    entityId,
    displayName,
    status: status as NcmDeviceStatus,
    lastSuccessAt,
    versionCount: item.versionCount,
  };
};

export const parseNcmDevicePage = (payload: unknown): PageSlice<NcmDeviceRow> | null => {
  if (!isRecord(payload) || !Array.isArray(payload.items)) return null;
  if (typeof payload.page !== 'number' || typeof payload.limit !== 'number') return null;
  if (typeof payload.total !== 'number' || typeof payload.hasMore !== 'boolean') return null;
  const items: NcmDeviceRow[] = [];
  for (const item of payload.items) {
    const parsed = parseDevice(item);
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

const parseVersion = (item: unknown): NcmVersionRow | null => {
  if (!isRecord(item)) return null;
  const configVersionId = readUuid(item.configVersionId);
  const entityId = readUuid(item.entityId);
  const scope = readString(item.scope);
  const capturedAt = readString(item.capturedAt);
  if (!configVersionId || !entityId || !scope || !capturedAt) return null;
  if (typeof item.sizeBytes !== 'number' || !Number.isInteger(item.sizeBytes) || item.sizeBytes < 0) return null;
  const previousVersionId = item.previousVersionId == null ? null : readUuid(item.previousVersionId);
  if (item.previousVersionId != null && previousVersionId == null) return null;
  return { configVersionId, entityId, scope, sizeBytes: item.sizeBytes, previousVersionId, capturedAt };
};

export const parseNcmVersions = (payload: unknown, entityId: string): readonly NcmVersionRow[] | null => {
  if (!Array.isArray(payload)) return null;
  const items: NcmVersionRow[] = [];
  for (const item of payload) {
    const parsed = parseVersion(item);
    if (!parsed || parsed.entityId !== entityId) return null;
    items.push(parsed);
  }
  return items;
};

const carriesUnredactedField = (payload: Record<string, unknown>): boolean =>
  'content' in payload || 'rawContent' in payload || 'configuration' in payload || 'secret' in payload;

export const parseNcmVersionContent = (
  payload: unknown,
  entityId: string,
  versionId: string,
): NcmVersionContent | null => {
  if (!isRecord(payload) || carriesUnredactedField(payload)) return null;
  if (typeof payload.redactedContent !== 'string' || payload.redactedContent.length > MAX_CONTENT_CHARS) return null;
  const version = parseVersion(payload.version);
  if (!version || version.entityId !== entityId || version.configVersionId !== versionId) return null;
  if (isRecord(payload.version) && carriesUnredactedField(payload.version)) return null;
  return { version, redactedContent: payload.redactedContent };
};

export const parseNcmDiff = (payload: unknown, from: string, to: string): NcmDiff | null => {
  if (!isRecord(payload) || carriesUnredactedField(payload)) return null;
  const responseFrom = readUuid(payload.from);
  const responseTo = readUuid(payload.to);
  if (responseFrom !== from || responseTo !== to) return null;
  if (typeof payload.unifiedDiff !== 'string' || payload.unifiedDiff.length > MAX_DIFF_CHARS) return null;
  return { from, to, unifiedDiff: payload.unifiedDiff };
};

const readJson = async (response: Response): Promise<unknown> => {
  const text = await response.text();
  if (!text) return null;
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return null;
  }
};

const ncmGet = async (
  path: string,
  signal: AbortSignal,
  fetcher: typeof fetch,
): Promise<NcmReadResult<unknown>> => {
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
    return { ok: false, kind: 'unavailable', message: ncmFailureMessage('unavailable') };
  }
  const failure = classifyNcmStatus(response.status);
  if (failure) return { ok: false, kind: failure, message: ncmFailureMessage(failure) };
  const contentType = response.headers.get('content-type') ?? '';
  if (!contentType.toLowerCase().includes('application/json')) {
    return { ok: false, kind: 'unavailable', message: ncmFailureMessage('unavailable') };
  }
  let payload: unknown;
  try {
    payload = await readJson(response);
  } catch {
    return { ok: false, kind: 'unavailable', message: ncmFailureMessage('unavailable') };
  }
  if (payload == null) return { ok: false, kind: 'invalid', message: ncmFailureMessage('invalid') };
  return { ok: true, value: payload };
};

const invalid = <T>(): NcmReadResult<T> => ({ ok: false, kind: 'invalid', message: ncmFailureMessage('invalid') });

export const loadNcmDevices = async (
  tenantId: string,
  page: number,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NcmReadResult<PageSlice<NcmDeviceRow>>> => {
  if (!isUuid(tenantId) || !Number.isInteger(page) || page < 1) return invalid();
  const result = await ncmGet(ncmDevicesPath(tenantId, page), signal, fetcher);
  if (result.ok !== true) return result;
  const parsed = parseNcmDevicePage(result.value);
  if (!parsed || parsed.page !== page) return invalid();
  return { ok: true, value: parsed };
};

export const loadNcmVersions = async (
  tenantId: string,
  entityId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NcmReadResult<readonly NcmVersionRow[]>> => {
  if (!isUuid(tenantId) || !isUuid(entityId)) return invalid();
  const result = await ncmGet(ncmVersionsPath(tenantId, entityId), signal, fetcher);
  if (result.ok !== true) return result;
  const parsed = parseNcmVersions(result.value, entityId);
  if (!parsed) return invalid();
  return { ok: true, value: parsed };
};

export const loadNcmVersionContent = async (
  tenantId: string,
  entityId: string,
  versionId: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NcmReadResult<NcmVersionContent>> => {
  if (!isUuid(tenantId) || !isUuid(entityId) || !isUuid(versionId)) return invalid();
  const result = await ncmGet(ncmVersionPath(tenantId, entityId, versionId), signal, fetcher);
  if (result.ok !== true) return result;
  const parsed = parseNcmVersionContent(result.value, entityId, versionId);
  if (!parsed) return invalid();
  return { ok: true, value: parsed };
};

export const loadNcmDiff = async (
  tenantId: string,
  from: string,
  to: string,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NcmReadResult<NcmDiff>> => {
  if (!isUuid(tenantId) || !isUuid(from) || !isUuid(to) || from === to) return invalid();
  const result = await ncmGet(ncmDiffPath(tenantId, from, to), signal, fetcher);
  if (result.ok !== true) return result;
  const parsed = parseNcmDiff(result.value, from, to);
  if (!parsed) return invalid();
  return { ok: true, value: parsed };
};

export const loadNcmTenants = async (
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NcmReadResult<PageSlice<TenantChoice>>> => {
  const result: ReadResult<PageSlice<TenantChoice>> = await loadTenants(signal, fetcher);
  if (result.ok === true) return result;
  if (result.kind === 'unauthorized') return { ok: false, kind: 'signed-out', message: NCM_SIGNED_OUT };
  if (result.kind === 'not-found') return { ok: false, kind: 'refused', message: NCM_REFUSED };
  if (result.kind === 'invalid') return { ok: false, kind: 'invalid', message: ncmFailureMessage('invalid') };
  return { ok: false, kind: 'unavailable', message: ncmFailureMessage('unavailable') };
};

interface RememberedDevice {
  readonly tenantId: string;
  readonly entityId: string;
}

let rememberedDevice: RememberedDevice | null = null;

export const rememberNcmDevice = (tenantId: string, entityId: string): void => {
  if (!isUuid(tenantId) || !isUuid(entityId)) return;
  rememberedDevice = { tenantId, entityId };
};

export const recalledNcmDevice = (): RememberedDevice | null => rememberedDevice;

export const clearRememberedNcmDevice = (): void => {
  rememberedDevice = null;
};

export interface NcmDeviceScreenParams {
  readonly tenantId: string;
  readonly entityId: string;
  readonly devicePage: number;
  readonly viewVersionId: string;
  readonly fromVersionId: string;
  readonly toVersionId: string;
  readonly tabPlan: NcmDeviceTabPlan;
}

export type NcmDeviceScreenState =
  | {
      readonly kind: 'failed';
      readonly failure: NcmFailureKind;
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly devices: readonly NcmDeviceRow[];
      readonly devicePage: number;
      readonly devicesHasMore: boolean;
      readonly entityId: string;
    }
  | { readonly kind: 'unavailable-tab'; readonly message: string }
  | {
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly devices: readonly NcmDeviceRow[];
      readonly devicePage: number;
      readonly deviceTotal: number;
      readonly devicesHasMore: boolean;
      readonly entityId: string;
      readonly versions: readonly NcmVersionRow[];
      readonly displayedVersion: NcmVersionRow | null;
      readonly redactedContent: string | null;
      readonly unifiedDiff: string | null;
      readonly fromVersionId: string;
      readonly toVersionId: string;
      readonly tenantReadEmpty: boolean;
      readonly deviceReadEmpty: boolean;
    };

const failedDeviceScreen = (
  failure: NcmFailureKind,
  message: string,
  tenants: readonly TenantChoice[] = [],
  tenantId = '',
  devices: readonly NcmDeviceRow[] = [],
  devicePage = 1,
  devicesHasMore = false,
  entityId = '',
): NcmDeviceScreenState => ({
  kind: 'failed',
  failure,
  message,
  tenants,
  tenantId,
  devices,
  devicePage,
  devicesHasMore,
  entityId,
});

export const resolveNcmDeviceConfiguration = async (
  params: NcmDeviceScreenParams,
  signal: AbortSignal,
  fetcher: typeof fetch = fetch,
): Promise<NcmDeviceScreenState> => {
  if (params.tabPlan.kind === 'unavailable') {
    return { kind: 'unavailable-tab', message: params.tabPlan.message };
  }
  const tenants = await loadNcmTenants(signal, fetcher);
  if (tenants.ok !== true) {
    return failedDeviceScreen(tenants.kind, tenants.message);
  }
  if (signal.aborted) {
    return failedDeviceScreen('unavailable', ncmFailureMessage('unavailable'));
  }
  if (tenants.value.items.length === 0) {
    return {
      kind: 'ready',
      tenants: [],
      tenantId: '',
      devices: [],
      devicePage: 1,
      deviceTotal: 0,
      devicesHasMore: false,
      entityId: '',
      versions: [],
      displayedVersion: null,
      redactedContent: null,
      unifiedDiff: null,
      fromVersionId: '',
      toVersionId: '',
      tenantReadEmpty: true,
      deviceReadEmpty: false,
    };
  }
  const matchedTenant = tenants.value.items.some((tenant) => tenant.tenantId === params.tenantId);
  const selectedTenant = matchedTenant
    ? params.tenantId
    : tenants.value.items[0].tenantId;
  const requestedPage = Number.isInteger(params.devicePage) && params.devicePage >= 1 ? params.devicePage : 1;
  const requestedEntity =
    (params.tenantId === '' || matchedTenant) && params.entityId ? params.entityId : '';

  const firstPage = await loadNcmDevices(selectedTenant, requestedPage, signal, fetcher);
  if (firstPage.ok !== true) {
    return failedDeviceScreen(firstPage.kind, firstPage.message, tenants.value.items, selectedTenant);
  }
  if (signal.aborted) {
    return failedDeviceScreen('unavailable', ncmFailureMessage('unavailable'), tenants.value.items, selectedTenant);
  }

  let activePage = firstPage.value;
  let selectedEntity = '';
  let scannedAllPages = !activePage.hasMore && activePage.page === 1;

  if (requestedEntity === '') {
    if (activePage.items.length === 0 && activePage.total === 0 && requestedPage === 1) {
      return {
        kind: 'ready',
        tenants: tenants.value.items,
        tenantId: selectedTenant,
        devices: [],
        devicePage: 1,
        deviceTotal: 0,
        devicesHasMore: false,
        entityId: '',
        versions: [],
        displayedVersion: null,
        redactedContent: null,
        unifiedDiff: null,
        fromVersionId: '',
        toVersionId: '',
        tenantReadEmpty: false,
        deviceReadEmpty: true,
      };
    }
    selectedEntity = activePage.items[0]?.entityId ?? '';
  } else if (activePage.items.some((device) => device.entityId === requestedEntity)) {
    selectedEntity = requestedEntity;
  } else {
    let found = false;
    let reachedEnd = false;
    for (let page = 1; page <= MAX_DEVICE_SCAN_PAGES; page++) {
      if (signal.aborted) break;
      let candidate = activePage;
      if (page !== requestedPage) {
        const res = await loadNcmDevices(selectedTenant, page, signal, fetcher);
        if (res.ok !== true) {
          return failedDeviceScreen(
            res.kind,
            res.message,
            tenants.value.items,
            selectedTenant,
            activePage.items,
            activePage.page,
            activePage.hasMore,
            requestedEntity,
          );
        }
        candidate = res.value;
      }
      if (candidate.items.some((device) => device.entityId === requestedEntity)) {
        activePage = candidate;
        found = true;
        break;
      }
      if (!candidate.hasMore) {
        reachedEnd = true;
        break;
      }
    }
    scannedAllPages = !found && reachedEnd;
    // Never substitute devices[0] when a specific entity was requested.
    selectedEntity = requestedEntity;
  }

  if (selectedEntity === '') {
    return {
      kind: 'ready',
      tenants: tenants.value.items,
      tenantId: selectedTenant,
      devices: activePage.items,
      devicePage: activePage.page,
      deviceTotal: activePage.total,
      devicesHasMore: activePage.hasMore,
      entityId: '',
      versions: [],
      displayedVersion: null,
      redactedContent: null,
      unifiedDiff: null,
      fromVersionId: '',
      toVersionId: '',
      tenantReadEmpty: false,
      deviceReadEmpty: activePage.total === 0,
    };
  }

  const versions = await loadNcmVersions(selectedTenant, selectedEntity, signal, fetcher);
  if (versions.ok !== true) {
    return failedDeviceScreen(
      versions.kind,
      versions.message,
      tenants.value.items,
      selectedTenant,
      activePage.items,
      activePage.page,
      activePage.hasMore,
      selectedEntity,
    );
  }
  if (signal.aborted) {
    return failedDeviceScreen('unavailable', ncmFailureMessage('unavailable'), tenants.value.items, selectedTenant);
  }

  const notInDevicesList =
    requestedEntity !== '' &&
    scannedAllPages &&
    !activePage.items.some((device) => device.entityId === selectedEntity);
  if (notInDevicesList && versions.value.length === 0) {
    return failedDeviceScreen(
      'refused',
      NCM_REFUSED,
      tenants.value.items,
      selectedTenant,
      activePage.items,
      activePage.page,
      activePage.hasMore,
      selectedEntity,
    );
  }

  const newest = versions.value[0]?.configVersionId ?? '';
  const previous = versions.value[1]?.configVersionId ?? '';
  const selectedView = versions.value.some((version) => version.configVersionId === params.viewVersionId)
    ? params.viewVersionId
    : newest;
  // Current Configuration always reads the newest version, never an older version left selected on Versions.
  const targetContentVersion = params.tabPlan.kind === 'current' ? newest : selectedView;
  const selectedTo = versions.value.some((version) => version.configVersionId === params.toVersionId)
    ? params.toVersionId
    : newest;
  const selectedFrom = versions.value.some((version) => version.configVersionId === params.fromVersionId)
    ? params.fromVersionId
    : previous;

  let displayedVersion: NcmVersionRow | null = null;
  let redactedContent: string | null = null;
  let unifiedDiff: string | null = null;

  if ((params.tabPlan.kind === 'current' || params.tabPlan.kind === 'versions') && targetContentVersion) {
    const content = await loadNcmVersionContent(
      selectedTenant,
      selectedEntity,
      targetContentVersion,
      signal,
      fetcher,
    );
    if (content.ok !== true) {
      return failedDeviceScreen(
        content.kind,
        content.message,
        tenants.value.items,
        selectedTenant,
        activePage.items,
        activePage.page,
        activePage.hasMore,
        selectedEntity,
      );
    }
    if (signal.aborted) {
      return failedDeviceScreen('unavailable', ncmFailureMessage('unavailable'), tenants.value.items, selectedTenant);
    }
    displayedVersion = content.value.version;
    redactedContent = content.value.redactedContent;
  }

  if (params.tabPlan.kind === 'diff' && selectedFrom && selectedTo && selectedFrom !== selectedTo) {
    const diff = await loadNcmDiff(selectedTenant, selectedFrom, selectedTo, signal, fetcher);
    if (diff.ok !== true) {
      return failedDeviceScreen(
        diff.kind,
        diff.message,
        tenants.value.items,
        selectedTenant,
        activePage.items,
        activePage.page,
        activePage.hasMore,
        selectedEntity,
      );
    }
    if (signal.aborted) {
      return failedDeviceScreen('unavailable', ncmFailureMessage('unavailable'), tenants.value.items, selectedTenant);
    }
    unifiedDiff = diff.value.unifiedDiff;
  }

  return {
    kind: 'ready',
    tenants: tenants.value.items,
    tenantId: selectedTenant,
    devices: activePage.items,
    devicePage: activePage.page,
    deviceTotal: activePage.total,
    devicesHasMore: activePage.hasMore,
    entityId: selectedEntity,
    versions: versions.value,
    displayedVersion,
    redactedContent,
    unifiedDiff,
    fromVersionId: selectedFrom,
    toVersionId: selectedTo,
    tenantReadEmpty: false,
    deviceReadEmpty: false,
  };
};
