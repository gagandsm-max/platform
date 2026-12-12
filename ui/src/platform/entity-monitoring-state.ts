/**
 * Operator workflow state for authorized tenant selection, paged entities,
 * entity detail and one metric-observation query.
 * Late responses from an older generation are discarded.
 */

import { fetchMetricObservations } from './metric-observation-client.js';
import { MetricObservationClientError, MetricObservationItem, MetricObservationResponse, isAllowlistedMetricSelector, isExactCounter64Decimal, isUuid } from './metric-observations.js';
import {
  DEFAULT_METRIC_DRAFT,
  ENTITY_INVENTORY_DEFAULT_LIMIT,
  EntityListFilters,
  EntityRecord,
  EvidenceClass,
  InventoryPage,
  MetricQueryDraft,
  MonitoringSession,
  TenantRecord,
  UNSUPPORTED_MONITORING_CAPABILITIES,
  evidenceLabel,
} from './entity-monitoring.js';
import { fetchEntityDetail, fetchEntityPage, fetchTenantPage } from './entity-monitoring-client.js';

export const ENTITY_MONITORING_MAX_RETRIES = 3;

export type ObservationDisplayKind = 'counter64' | 'numeric' | 'missing';

export interface ObservationDisplayRow {
  timestamp: string;
  displayValue: string;
  valueKind: ObservationDisplayKind;
  quality: number;
  sensorId: string | null;
  sequenceId: string | null;
  sourceProtocol: string | null;
  unit: string | null;
}

export interface EntityMonitoringView {
  phase: 'unbound' | 'loading' | 'ready' | 'empty' | 'error';
  evidenceClass: EvidenceClass | null;
  evidenceLabel: string;
  liveIntegration: 'NOT_EXECUTED' | 'EXECUTED';
  tenants: InventoryPage<TenantRecord> | null;
  selectedTenantId: string | null;
  entities: InventoryPage<EntityRecord> | null;
  entityPage: number;
  entityFilters: EntityListFilters;
  selectedEntityId: string | null;
  entityDetail: EntityRecord | null;
  draft: MetricQueryDraft;
  observation: MetricObservationResponse | null;
  observationRows: readonly ObservationDisplayRow[];
  observationState: string | null;
  freshness: string | null;
  dataFreshnessState: 'unknown' | 'fresh' | 'stale' | 'missing' | 'partial';
  truncated: boolean;
  qualityNote: string | null;
  errorCode: string | null;
  errorMessage: string | null;
  loadingTarget: 'tenants' | 'entities' | 'entity' | 'observations' | null;
  retryAvailable: boolean;
  generation: number;
  lastRequestPath: string | null;
  unsupported: readonly string[];
}

function freshnessStateFrom(value: string | null, truncated: boolean): EntityMonitoringView['dataFreshnessState'] {
  if (truncated) {
    return 'partial';
  }
  if (value == null || value.length === 0) {
    return 'unknown';
  }
  const normalized = value.trim().toLowerCase();
  if (normalized === 'fresh' || normalized === 'current') {
    return 'fresh';
  }
  if (normalized === 'stale') {
    return 'stale';
  }
  if (normalized === 'missing' || normalized === 'none') {
    return 'missing';
  }
  if (normalized === 'partial') {
    return 'partial';
  }
  return 'unknown';
}

export function formatObservationRow(item: MetricObservationItem): ObservationDisplayRow {
  const unit = item.unit == null || item.unit.trim() === '' ? null : item.unit.trim();
  if (item.counterValue != null) {
    if (!isExactCounter64Decimal(item.counterValue)) {
      throw new MetricObservationClientError('MALFORMED_RESPONSE', 'Counter64 value is not an exact decimal string');
    }
    return {
      timestamp: item.timestamp,
      displayValue: unit == null ? item.counterValue : `${item.counterValue} ${unit}`,
      valueKind: 'counter64',
      quality: item.quality,
      sensorId: item.sensorId,
      sequenceId: item.sequenceId,
      sourceProtocol: item.sourceProtocol,
      unit,
    };
  }
  if (item.value != null) {
    if (typeof item.value !== 'number' || !Number.isFinite(item.value)) {
      throw new MetricObservationClientError('MALFORMED_RESPONSE', 'numeric observation is not a finite number');
    }
    const numericText = String(item.value);
    return {
      timestamp: item.timestamp,
      displayValue: unit == null ? numericText : `${numericText} ${unit}`,
      valueKind: 'numeric',
      quality: item.quality,
      sensorId: item.sensorId,
      sequenceId: item.sequenceId,
      sourceProtocol: item.sourceProtocol,
      unit,
    };
  }
  return {
    timestamp: item.timestamp,
    displayValue: '—',
    valueKind: 'missing',
    quality: item.quality,
    sensorId: item.sensorId,
    sequenceId: item.sequenceId,
    sourceProtocol: item.sourceProtocol,
    unit,
  };
}

function unboundView(): EntityMonitoringView {
  return {
    phase: 'unbound',
    evidenceClass: null,
    evidenceLabel: 'Authenticated transport is not installed. No inventory or telemetry is requested.',
    liveIntegration: 'NOT_EXECUTED',
    tenants: null,
    selectedTenantId: null,
    entities: null,
    entityPage: 1,
    entityFilters: {},
    selectedEntityId: null,
    entityDetail: null,
    draft: { ...DEFAULT_METRIC_DRAFT },
    observation: null,
    observationRows: [],
    observationState: null,
    freshness: null,
    dataFreshnessState: 'unknown',
    truncated: false,
    qualityNote: null,
    errorCode: 'SOURCE_UNAVAILABLE',
    errorMessage: 'No authenticated monitoring transport is available. FOUNDATION_ACCESS is not authorization.',
    loadingTarget: null,
    retryAvailable: false,
    generation: 0,
    lastRequestPath: null,
    unsupported: UNSUPPORTED_MONITORING_CAPABILITIES,
  };
}

function retryable(code: string, httpStatus: number | null = null): boolean {
  if (code === 'NETWORK' || code === 'TIMEOUT' || code === 'SERVER_ERROR') {
    return true;
  }
  // Store-unavailable (HTTP 503 DATABASE_UNAVAILABLE → SOURCE_UNAVAILABLE) is retryable.
  // Unbound SOURCE_UNAVAILABLE sets retryAvailable=false explicitly and never reaches guard.
  return code === 'SOURCE_UNAVAILABLE' && httpStatus === 503;
}

export class EntityMonitoringController {
  private listeners = new Set<(view: EntityMonitoringView) => void>();
  private view: EntityMonitoringView = unboundView();
  private session: MonitoringSession | null = null;
  private generation = 0;
  private abort: AbortController | null = null;
  private retryCount = 0;
  private retryAction: (() => Promise<void>) | null = null;

  subscribe(listener: (view: EntityMonitoringView) => void): () => void {
    this.listeners.add(listener);
    listener(this.view);
    return () => {
      this.listeners.delete(listener);
    };
  }

  getView(): EntityMonitoringView {
    return this.view;
  }

  dispose(): void {
    this.abort?.abort();
    this.listeners.clear();
  }

  setSession(session: MonitoringSession | null): void {
    if (
      session
      && this.session
      && session.transport === this.session.transport
      && session.evidenceClass === this.session.evidenceClass
    ) {
      return;
    }
    if (!session && !this.session) {
      return;
    }
    this.session = session;
    this.retryAction = null;
    this.retryCount = 0;
    if (!session) {
      this.cancel();
      this.generation += 1;
      this.publish(unboundView());
      return;
    }
    void this.loadTenants();
  }

  selectTenant(tenantId: string): void {
    if (!isUuid(tenantId)) {
      this.publishValidation('tenantId must be a canonical UUID');
      return;
    }
    void this.loadEntities(tenantId, 1);
  }

  setEntityPage(page: number): void {
    if (!this.view.selectedTenantId) {
      this.publishValidation('Select a tenant before changing entity page');
      return;
    }
    void this.loadEntities(this.view.selectedTenantId, page, this.view.selectedEntityId);
  }

  setEntityFilters(filters: EntityListFilters): void {
    if (!this.view.selectedTenantId) {
      this.publishValidation('Select a tenant before filtering entities');
      return;
    }
    this.publish({
      ...this.view,
      entityFilters: {
        q: filters.q,
        lifecycleState: filters.lifecycleState,
        siteId: filters.siteId,
      },
    });
    void this.loadEntities(this.view.selectedTenantId, 1, null);
  }

  selectEntity(entityId: string): void {
    if (!this.view.selectedTenantId || !isUuid(entityId)) {
      this.publishValidation('Select a tenant and a canonical entity id');
      return;
    }
    void this.loadEntity(this.view.selectedTenantId, entityId);
  }

  setDraft(draft: Partial<MetricQueryDraft>): void {
    this.publish({
      ...this.view,
      draft: { ...this.view.draft, ...draft },
    });
  }

  executeQuery(): void {
    void this.loadObservations(false);
  }

  retry(): void {
    if (!this.view.retryAvailable || !this.retryAction || this.retryCount >= ENTITY_MONITORING_MAX_RETRIES) {
      return;
    }
    this.retryCount += 1;
    void this.retryAction();
  }

  private async loadTenants(): Promise<void> {
    const session = this.session;
    if (!session) {
      return;
    }
    const { generation, signal } = this.begin();
    const preservedDraft = this.view.draft;
    this.publish({
      ...unboundView(),
      phase: 'loading',
      evidenceClass: session.evidenceClass,
      evidenceLabel: evidenceLabel(session.evidenceClass),
      liveIntegration: 'NOT_EXECUTED',
      draft: preservedDraft,
      errorCode: null,
      errorMessage: null,
      loadingTarget: 'tenants',
      generation,
      unsupported: UNSUPPORTED_MONITORING_CAPABILITIES,
    });
    const run = async () => {
      const result = await fetchTenantPage(session, 1, ENTITY_INVENTORY_DEFAULT_LIMIT, signal);
      if (generation !== this.generation) {
        return;
      }
      const empty = result.page.items.length === 0;
      this.publish({
        ...this.view,
        phase: empty ? 'empty' : 'ready',
        tenants: result.page,
        loadingTarget: null,
        errorCode: null,
        errorMessage: empty ? 'Authorized tenant inventory is empty.' : null,
        lastRequestPath: result.path,
        liveIntegration: this.liveFlag(session),
        retryAvailable: false,
        generation,
      });
      this.retryAction = null;
      this.retryCount = 0;
      // Inventory UX: once authorized tenants are returned, load the first tenant's
      // entity page automatically. Manual tenant click remains available for multi-tenant.
      if (!empty) {
        const firstTenantId = result.page.items[0]?.tenantId;
        if (typeof firstTenantId === 'string' && isUuid(firstTenantId)) {
          void this.loadEntities(firstTenantId, 1);
        }
      }
    };
    this.retryAction = () => this.loadTenants();
    await this.guard(generation, run);
  }

  private async loadEntities(tenantId: string, page: number, retainEntityId: string | null = null): Promise<void> {
    const session = this.session;
    if (!session) {
      this.publish(unboundView());
      return;
    }
    const { generation, signal } = this.begin();
    this.publish({
      ...this.view,
      phase: 'loading',
      evidenceClass: session.evidenceClass,
      evidenceLabel: evidenceLabel(session.evidenceClass),
      selectedTenantId: tenantId,
      entities: null,
      entityPage: page,
      selectedEntityId: retainEntityId,
      entityDetail: retainEntityId ? this.view.entityDetail : null,
      observation: null,
      observationRows: [],
      observationState: null,
      freshness: null,
      dataFreshnessState: 'unknown',
      truncated: false,
      qualityNote: null,
      errorCode: null,
      errorMessage: null,
      loadingTarget: 'entities',
      generation,
      lastRequestPath: null,
    });
    const run = async () => {
      const result = await fetchEntityPage(
        session,
        tenantId,
        page,
        ENTITY_INVENTORY_DEFAULT_LIMIT,
        signal,
        this.view.entityFilters,
      );
      if (generation !== this.generation) {
        return;
      }
      const empty = result.page.items.length === 0;
      const retainedDetail = retainEntityId != null
        && this.view.entityDetail
        && this.view.entityDetail.entityId.toLowerCase() === retainEntityId.toLowerCase()
        ? this.view.entityDetail
        : null;
      const emptyMessage = empty
        ? (this.view.entityFilters.q || this.view.entityFilters.lifecycleState || this.view.entityFilters.siteId
          ? 'No entities match the current filters for this tenant.'
          : 'Entity inventory for the selected tenant is empty.')
        : null;
      this.publish({
        ...this.view,
        phase: empty ? 'empty' : 'ready',
        entities: result.page,
        entityPage: result.page.page,
        selectedEntityId: retainEntityId,
        entityDetail: retainedDetail,
        loadingTarget: null,
        errorCode: null,
        errorMessage: emptyMessage,
        lastRequestPath: result.path,
        liveIntegration: this.view.liveIntegration === 'EXECUTED' ? 'EXECUTED' : this.liveFlag(session),
        retryAvailable: false,
        generation,
      });
      this.retryAction = null;
      this.retryCount = 0;
    };
    this.retryAction = () => this.loadEntities(tenantId, page, retainEntityId);
    await this.guard(generation, run);
  }

  private async loadEntity(tenantId: string, entityId: string): Promise<void> {
    const session = this.session;
    if (!session) {
      return;
    }
    const { generation, signal } = this.begin();
    this.publish({
      ...this.view,
      phase: 'loading',
      selectedEntityId: entityId,
      entityDetail: null,
      observation: null,
      observationRows: [],
      observationState: null,
      freshness: null,
      dataFreshnessState: 'unknown',
      truncated: false,
      qualityNote: null,
      errorCode: null,
      errorMessage: null,
      loadingTarget: 'entity',
      generation,
    });
    const run = async () => {
      const result = await fetchEntityDetail(session, tenantId, entityId, signal);
      if (generation !== this.generation) {
        return;
      }
      if (result.entity.entityId.toLowerCase() !== entityId.toLowerCase()) {
        throw new MetricObservationClientError(
          'CONTEXT_MISMATCH',
          'entity detail identity does not match the selection',
        );
      }
      this.publish({
        ...this.view,
        phase: 'ready',
        selectedEntityId: result.entity.entityId,
        entityDetail: result.entity,
        loadingTarget: null,
        errorCode: null,
        errorMessage: null,
        lastRequestPath: result.path,
        liveIntegration: this.view.liveIntegration === 'EXECUTED' ? 'EXECUTED' : this.liveFlag(session),
        retryAvailable: false,
        generation,
      });
      this.retryAction = null;
      this.retryCount = 0;
    };
    this.retryAction = () => this.loadEntity(tenantId, entityId);
    await this.guard(generation, run);
  }

  private async loadObservations(fromRetry: boolean): Promise<void> {
    const session = this.session;
    const tenantId = this.view.selectedTenantId;
    const entityId = this.view.selectedEntityId;
    const draft = this.view.draft;
    if (!session || !tenantId || !entityId) {
      this.publishValidation('Select a tenant and entity before querying observations');
      return;
    }
    if (!isAllowlistedMetricSelector(draft.metricId, draft.valueKind)) {
      this.publishValidation('Metric selector is not supported and remains unavailable');
      return;
    }
    const { generation, signal } = this.begin();
    this.publish({
      ...this.view,
      phase: 'loading',
      observation: null,
      observationRows: [],
      observationState: null,
      freshness: null,
      dataFreshnessState: 'unknown',
      truncated: false,
      qualityNote: null,
      errorCode: null,
      errorMessage: null,
      loadingTarget: 'observations',
      retryAvailable: false,
      generation,
    });
    const run = async () => {
      const result = await fetchMetricObservations({
        tenantId,
        entityId,
        metricId: draft.metricId,
        valueKind: draft.valueKind,
        from: draft.from,
        to: draft.to,
        limit: draft.limit,
        transport: session.transport,
      }, signal);
      if (generation !== this.generation) {
        return;
      }
      const rows = result.response.observations.map((item) => formatObservationRow(item));
      const noRows = rows.length === 0;
      this.publish({
        ...this.view,
        phase: noRows ? 'empty' : 'ready',
        observation: result.response,
        observationRows: rows,
        observationState: result.response.observationState,
        freshness: result.response.freshness,
        dataFreshnessState: freshnessStateFrom(result.response.freshness, result.response.truncated),
        truncated: result.response.truncated,
        qualityNote: result.response.qualityNote,
        loadingTarget: null,
        errorCode: null,
        errorMessage: noRows
          ? 'No observations in this window. Missing observations are not zero measurements and are not device-down.'
          : null,
        lastRequestPath: result.path,
        liveIntegration: session.evidenceClass === 'LIVE_AUTHORIZED_CORE' ? 'EXECUTED' : 'NOT_EXECUTED',
        retryAvailable: false,
        generation,
      });
      this.retryAction = null;
      if (!fromRetry) {
        this.retryCount = 0;
      }
    };
    this.retryAction = () => this.loadObservations(true);
    await this.guard(generation, run);
  }

  private async guard(generation: number, run: () => Promise<void>): Promise<void> {
    try {
      await run();
    } catch (error) {
      if (generation !== this.generation) {
        return;
      }
      if (error instanceof MetricObservationClientError && error.code === 'ABORTED') {
        return;
      }
      const code = error instanceof MetricObservationClientError ? error.code : 'NETWORK';
      const httpStatus = error instanceof MetricObservationClientError ? error.httpStatus : null;
      const message = error instanceof Error ? error.message : 'Monitoring request failed';
      const canRetry = retryable(code, httpStatus) && this.retryCount < ENTITY_MONITORING_MAX_RETRIES;
      this.publish({
        ...this.view,
        phase: 'error',
        observation: null,
        observationRows: [],
        loadingTarget: null,
        errorCode: code,
        errorMessage: message,
        retryAvailable: canRetry,
        generation,
      });
    }
  }

  private begin(): { generation: number; signal: AbortSignal } {
    this.abort?.abort();
    this.abort = new AbortController();
    this.generation += 1;
    return { generation: this.generation, signal: this.abort.signal };
  }

  private cancel(): void {
    this.abort?.abort();
    this.abort = null;
  }

  private liveFlag(session: MonitoringSession): 'NOT_EXECUTED' | 'EXECUTED' {
    return session.evidenceClass === 'LIVE_AUTHORIZED_CORE' ? 'EXECUTED' : 'NOT_EXECUTED';
  }

  private publishValidation(message: string): void {
    this.retryAction = null;
    this.publish({
      ...this.view,
      phase: 'error',
      errorCode: 'VALIDATION',
      errorMessage: message,
      retryAvailable: false,
      observation: null,
      observationRows: [],
      loadingTarget: null,
    });
  }

  private publish(view: EntityMonitoringView): void {
    this.view = view;
    for (const listener of this.listeners) {
      listener(view);
    }
  }
}
