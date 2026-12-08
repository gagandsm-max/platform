import {
  pendingBackendWorkspaceContract,
  tenantScopedApiPath,
  type PendingBackendRestContract,
  type PendingBackendWorkspaceContract,
  type PendingBackendWorkspaceId,
} from './pending-backend-workspace-contracts.js';

export interface PendingBackendContractRow {
  readonly operationId: string;
  readonly methodsLabel: string;
  readonly examplePath: string;
  readonly permission: string;
  readonly uiBinding: string;
  readonly note: string | null;
  /** Customer-facing operation label (no internal OP-* codes). */
  readonly displayName: string;
}

export interface PendingBackendWorkspaceVm {
  readonly workspaceId: PendingBackendWorkspaceId;
  readonly uiCode: string;
  readonly activeTab: string | null;
  readonly title: string;
  readonly message: string;
  readonly featureTitle: string;
  readonly featureDetail: string;
  readonly featureCode: string;
  readonly dafFamily: string;
  readonly backendHeadEvidence: string;
  readonly browserAllowlistEvidence: string;
  readonly contracts: readonly PendingBackendContractRow[];
  readonly gaps: readonly string[];
}

const EXAMPLE_TENANT = '00000000-0000-4000-8000-000000000001';

const OPERATION_DISPLAY: Record<string, string> = {
  'OP-NCM-JOB-GET/LIST/CANCEL': 'Configuration job list and cancel',
  'OP-NCM-JOB-CREATE': 'Start configuration backup job',
  'OP-NCM-CONFIG-LIST/GET/DIFF': 'Configuration versions and diff',
  'OP-NCM-CHANGE-CREATE': 'Record a manual configuration change',
  'OP-NCM-COMPLIANCE-ACK': 'Acknowledge a compliance finding',
  'OP-LIC-GET': 'Licence and entitlement status',
  'OP-LIC-LOAD': 'Load a licence artifact',
  'OP-LIC-EXTEND': 'Extend an authorized licence',
  'OP-SLA-DISPUTE': 'Record an SLA measurement dispute',
  'OP-RPT-DEF-GET/LIST': 'Report definition list and read',
  'OP-RPT-SCHEDULE': 'Report obligation schedule and lifecycle',
  'OP-RPT-RUN': 'Start a report run',
  'OP-RPT-RUN-GET/LIST': 'Report run list, status and execution',
  'OP-RPT-ARTIFACT-GET': 'Download report artifact (PDF or CSV)',
};

const WORKSPACE_LABEL: Record<PendingBackendWorkspaceId, string> = {
  'ui-062': 'NCM Overview',
  'ui-070': 'Capacity Planning Overview',
  'ui-071': 'SLA',
  'ui-072': 'ISP / Carrier SLA',
  'ui-094': 'Usage & Licensing',
};

function displayNameFor(operationId: string): string {
  return OPERATION_DISPLAY[operationId] ?? operationId.replace(/^OP-/, '').replace(/[-_/]+/g, ' ').toLowerCase();
}

function rowFromContract(contract: PendingBackendRestContract): PendingBackendContractRow {
  const examplePath = tenantScopedApiPath(
    EXAMPLE_TENANT,
    contract.tenantRelativePath
      .replace('{entityId}', '22222222-2222-4222-8222-222222222222')
      .replace('{jobId}', '33333333-3333-4333-8333-333333333333')
      .replace('{findingId}', '44444444-4444-4444-8444-444444444444')
      .replace('[/{jobId}]', '')
      .replace('[/{versionId}]', '')
      .replace('[/{definitionId}]', '')
      .replace('[/{obligationId}]', '')
      .replace('[/{runId}]', '/00000000-0000-4000-8000-000000000002')
      .replace('{runId}', '00000000-0000-4000-8000-000000000002'),
  );
  return {
    operationId: contract.operationId,
    displayName: displayNameFor(contract.operationId),
    methodsLabel: contract.methods.join(', '),
    examplePath,
    permission: contract.permission,
    uiBinding: contract.uiBinding,
    note: contract.note ?? null,
  };
}

function tabSentence(contract: PendingBackendWorkspaceContract, activeTab: string | null): string {
  if (!activeTab) {
    return 'No operational summary, job queue, entitlement counters or compliance figures are shown until Core exposes the required APIs and this product is wired to them.';
  }
  const hits = contract.contracts.filter((entry) => entry.uiBinding.includes(activeTab));
  if (hits.length === 0) {
    return `The “${activeTab}” tab is planned for this workspace but has no certified Core API on the integrated head yet. Nothing is invented for this tab.`;
  }
  const names = hits.map((hit) => displayNameFor(hit.operationId)).join(' and ');
  return `The “${activeTab}” tab will use ${names} once Core and browser routing ship. Until then this tab stays empty of fabricated data.`;
}

export function buildPendingBackendWorkspaceVm(
  workspaceId: PendingBackendWorkspaceId,
  activeTab?: string,
): PendingBackendWorkspaceVm {
  const contract = pendingBackendWorkspaceContract(workspaceId);
  if (!contract) {
    throw new Error(`unsupported pending workspace ${workspaceId}`);
  }
  const tab = activeTab?.trim() ? activeTab.trim() : null;
  const label = WORKSPACE_LABEL[workspaceId];
  return {
    workspaceId,
    uiCode: contract.uiCode,
    activeTab: tab,
    title: `${label} is not connected in this release`,
    message: tabSentence(contract, tab),
    featureTitle: 'Backend capability pending',
    featureDetail:
      'This workspace is registered but the UI does not call Core paths that are absent or not allowlisted for the browser. Status stays Not available in this release — never Live.',
    featureCode: 'CAPABILITY_PENDING',
    dafFamily: contract.dafFamily,
    backendHeadEvidence: contract.backendHeadEvidence,
    browserAllowlistEvidence: contract.browserAllowlistEvidence,
    contracts: contract.contracts.map(rowFromContract),
    gaps: contract.gaps,
  };
}
