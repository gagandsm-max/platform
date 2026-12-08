/**
 * Documented Core REST contracts for PENDING_BACKEND workspaces (Platform_17 §15.4).
 * Paths are tenant-scoped under `/api/v1/tenants/{tenantId}` unless noted.
 * Nothing here implies implementation or BrowserApiPaths allowlisting on the integrated Core head.
 */

export interface PendingBackendRestContract {
  readonly operationId: string;
  readonly methods: readonly string[];
  /** Path after `/api/v1/tenants/{tenantId}` */
  readonly tenantRelativePath: string;
  readonly permission: string;
  readonly uiBinding: string;
  readonly note?: string;
}

export type PendingBackendWorkspaceId = 'ui-062' | 'ui-070' | 'ui-071' | 'ui-072' | 'ui-094';

export interface PendingBackendWorkspaceContract {
  readonly workspaceId: PendingBackendWorkspaceId;
  readonly uiCode: string;
  readonly dafFamily: string;
  readonly backendHeadEvidence: string;
  readonly browserAllowlistEvidence: string;
  readonly contracts: readonly PendingBackendRestContract[];
  readonly gaps: readonly string[];
}

/** Prefix a tenant-relative contract path for display or future clients. */
export function tenantScopedApiPath(tenantId: string, tenantRelativePath: string): string {
  const trimmed = tenantRelativePath.startsWith('/') ? tenantRelativePath : `/${tenantRelativePath}`;
  return `/api/v1/tenants/${encodeURIComponent(tenantId)}${trimmed}`;
}

/** Browser gateway prefix for coordination evidence (placeholder tenant UUID). */
export function browserScopedApiPath(tenantId: string, tenantRelativePath: string): string {
  return `/browser${tenantScopedApiPath(tenantId, tenantRelativePath)}`;
}

const NCM_OVERVIEW: PendingBackendWorkspaceContract = {
  workspaceId: 'ui-062',
  uiCode: 'UI-062',
  dafFamily: 'DAF-NCM',
  backendHeadEvidence:
    'Integrated Core head has no configuration-management HTTP controllers or persistence for this workspace yet.',
  browserAllowlistEvidence:
    'Browser-allowlisted Core routes on the integrated head do not include a configuration-management family.',
  contracts: [
    {
      operationId: 'OP-NCM-JOB-GET/LIST/CANCEL',
      methods: ['GET', 'POST'],
      tenantRelativePath: '/ncm/jobs[/{jobId}]',
      permission: 'ncm.read / ncm.backup',
      uiBinding: 'Overview · Backups · Changes · Jobs tabs — job queue and status',
    },
    {
      operationId: 'OP-NCM-JOB-CREATE',
      methods: ['POST'],
      tenantRelativePath: '/ncm/jobs',
      permission: 'ncm.backup / ncm.cli.change',
      uiBinding: 'Backup now / bulk backup actions (authorized only)',
    },
    {
      operationId: 'OP-NCM-CONFIG-LIST/GET/DIFF',
      methods: ['GET'],
      tenantRelativePath: '/entities/{entityId}/configs[/{versionId}]',
      permission: 'ncm.read',
      uiBinding: 'Devices tab — last backup / version coverage',
      note: 'Diff via `GET /ncm/diffs?from=&to=` (size-bounded).',
    },
    {
      operationId: 'OP-NCM-CHANGE-CREATE',
      methods: ['POST'],
      tenantRelativePath: '/ncm/changes',
      permission: 'ncm.cli.change',
      uiBinding: 'Changes tab (Phase-1 manual change → NcmJob)',
    },
    {
      operationId: 'OP-NCM-COMPLIANCE-ACK',
      methods: ['POST'],
      tenantRelativePath: '/ncm/compliance/{findingId}:acknowledge',
      permission: 'ncm.compliance.ack',
      uiBinding: 'Compliance tab acknowledgements (Phase 1 read surfaces need a LIST op — see gaps)',
    },
  ],
  gaps: [
    'Compliance summary needs a certified Core list/read API for findings before that tab can show data.',
    'Templates, Approvals and Reports tabs wait on configuration-job and compliance persistence on Core.',
    'All listed routes need Core implementation plus browser route allowlisting before the UI may call them.',
  ],
};

const USAGE_LICENSING: PendingBackendWorkspaceContract = {
  workspaceId: 'ui-094',
  uiCode: 'UI-094',
  dafFamily: 'DAF-LIC',
  backendHeadEvidence:
    'Integrated Core head has no licence or entitlement HTTP handlers for this workspace yet.',
  browserAllowlistEvidence:
    'Browser-allowlisted Core routes on the integrated head do not include a licence family.',
  contracts: [
    {
      operationId: 'OP-LIC-GET',
      methods: ['GET'],
      tenantRelativePath: '/licence',
      permission: 'licence.read',
      uiBinding: 'Expiry and grace state · global licence banner',
    },
    {
      operationId: 'OP-LIC-LOAD',
      methods: ['POST'],
      tenantRelativePath: '/licence',
      permission: 'licence.manage',
      uiBinding: 'Administrator licence load (artifact hash with version precondition)',
    },
    {
      operationId: 'OP-LIC-EXTEND',
      methods: ['POST'],
      tenantRelativePath: '/licence:extend',
      permission: 'licence.manage',
      uiBinding: 'Authorized extension with reason',
    },
  ],
  gaps: [
    'Licensed-versus-used and module usage tabs need a certified usage query API before charts or tables can ship.',
    'Forecast and growth views remain blocked until usage history and entitlement state APIs are certified.',
    'The global pre-expiry banner must share one authoritative licence-state reader with this workspace.',
  ],
};

const OI_INC5_NO_SERVICE_ASSURANCE =
  'Integrated Core head has no service-assurance HTTP handlers for this workspace yet.';

const CAPACITY_PLANNING: PendingBackendWorkspaceContract = {
  workspaceId: 'ui-070',
  uiCode: 'UI-070',
  dafFamily: 'DAF-CAP',
  backendHeadEvidence:
    'Integrated Core has report execution for PDF/CSV but no capacity forecast query handlers for this workspace.',
  browserAllowlistEvidence:
    'Browser allowlisting covers report-definitions, report-obligations and report-runs only; there is no capacity query family on the integrated head.',
  contracts: [
    {
      operationId: 'OP-RPT-DEF-GET/LIST',
      methods: ['GET'],
      tenantRelativePath: '/report-definitions[/{definitionId}]',
      permission: 'reports.run / reports.manage',
      uiBinding: 'Recommendations tab — export-only capacity reports when definitions exist (adjunct, not live dashboard)',
    },
    {
      operationId: 'OP-RPT-RUN',
      methods: ['POST'],
      tenantRelativePath: '/report-runs',
      permission: 'reports.run',
      uiBinding: 'Forecast tab — scheduled PDF/CSV runs (never substitutes utilization charts)',
    },
  ],
  gaps: [
    'Capacity forecast, utilization and growth queries have no frozen browser HTTP contract yet; the UI will not invent capacity query paths.',
    'Current, Growth and Forecast tabs stay empty of fabricated utilization curves, saturation tables or risk scores.',
    'When capacity query routes ship, they require Core implementation plus browser route allowlisting.',
  ],
};

const SLA_WORKSPACE: PendingBackendWorkspaceContract = {
  workspaceId: 'ui-071',
  uiCode: 'UI-071',
  dafFamily: 'DAF-SLA',
  backendHeadEvidence: OI_INC5_NO_SERVICE_ASSURANCE,
  browserAllowlistEvidence:
    'Browser allowlisting on the integrated head includes reporting reads and downloads; it does not include service-assurance read or simulation routes.',
  contracts: [
    {
      operationId: 'OP-SLA-DISPUTE',
      methods: ['POST'],
      tenantRelativePath: '/service-assurance/disputes',
      permission: 'sla.dispute',
      uiBinding: 'Violations tab — audited period dispute',
    },
    {
      operationId: 'OP-RPT-DEF-GET/LIST',
      methods: ['GET'],
      tenantRelativePath: '/report-definitions[/{definitionId}]',
      permission: 'reports.run / reports.manage',
      uiBinding: 'Overview tab — SLA-oriented report definitions (PDF/CSV adjunct only)',
    },
    {
      operationId: 'OP-RPT-SCHEDULE',
      methods: ['POST', 'PATCH'],
      tenantRelativePath: '/report-obligations[/{obligationId}]',
      permission: 'reports.manage',
      uiBinding: 'Overview · Services tabs — scheduled SLA report obligations',
      note: 'Lifecycle actions `:pause`, `:resume`, `:cancel` on obligation instances.',
    },
    {
      operationId: 'OP-RPT-RUN-GET/LIST',
      methods: ['GET', 'POST'],
      tenantRelativePath: '/report-runs[/{runId}]',
      permission: 'reports.run',
      uiBinding: 'Violations tab — historical run list and execution (not interactive SLA panels)',
    },
    {
      operationId: 'OP-RPT-ARTIFACT-GET',
      methods: ['GET'],
      tenantRelativePath: '/report-runs/{runId}/artifact',
      permission: 'reports.download',
      uiBinding: 'Violations tab — PDF/CSV artifact download with checksum header',
    },
  ],
  gaps: [
    'Service-assurance dashboard reads (policy, period ledger, raw versus adjusted availability, error budget, evidence drill-down) await certified HTTP contracts before Live binding.',
    'No SLA posture charts, violation heatmaps or synthetic availability percentages are rendered until those read APIs exist and are browser-allowlisted.',
    'Simulation and backtest endpoints must remain read-only and cannot activate policy or modify finalized periods.',
  ],
};

const ISP_CARRIER_SLA: PendingBackendWorkspaceContract = {
  workspaceId: 'ui-072',
  uiCode: 'UI-072',
  dafFamily: 'DAF-SLA + DAF-NET',
  backendHeadEvidence: OI_INC5_NO_SERVICE_ASSURANCE,
  browserAllowlistEvidence:
    'Provider and circuit SLA views need service-assurance plus network path evidence APIs; neither family is browser-allowlisted on the integrated head.',
  contracts: [
    {
      operationId: 'OP-SLA-DISPUTE',
      methods: ['POST'],
      tenantRelativePath: '/service-assurance/disputes',
      permission: 'sla.dispute',
      uiBinding: 'Breaches tab — carrier period disputes',
    },
    {
      operationId: 'OP-RPT-RUN',
      methods: ['POST'],
      tenantRelativePath: '/report-runs',
      permission: 'reports.run',
      uiBinding: 'Providers tab — measured-vs-target PDF/CSV exports when certified definitions exist',
    },
  ],
  gaps: [
    'Provider and circuit comparison tables need path and circuit reads correlated with service-assurance measurement periods; those combined queries are not yet frozen as browser contracts.',
    'Breaches heatmaps and measured-versus-target charts stay unavailable — no fabricated WAN or carrier KPIs.',
  ],
};

export const PENDING_BACKEND_WORKSPACE_CONTRACTS: Readonly<
  Record<PendingBackendWorkspaceId, PendingBackendWorkspaceContract>
> = {
  'ui-062': NCM_OVERVIEW,
  'ui-070': CAPACITY_PLANNING,
  'ui-071': SLA_WORKSPACE,
  'ui-072': ISP_CARRIER_SLA,
  'ui-094': USAGE_LICENSING,
};

export function pendingBackendWorkspaceContract(
  workspaceId: string,
): PendingBackendWorkspaceContract | null {
  if (workspaceId in PENDING_BACKEND_WORKSPACE_CONTRACTS) {
    return PENDING_BACKEND_WORKSPACE_CONTRACTS[workspaceId as PendingBackendWorkspaceId];
  }
  return null;
}