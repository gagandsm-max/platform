/**
 * Pending-backend workspace contracts and VM builders (NCM / Capacity / SLA / Licensing).
 */
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  PENDING_BACKEND_WORKSPACE_CONTRACTS,
  browserScopedApiPath,
  pendingBackendWorkspaceContract,
  tenantScopedApiPath,
} from '../.test-dist/platform/pending-backend-workspace-contracts.js';
import { buildPendingBackendWorkspaceVm } from '../.test-dist/platform/pending-backend-workspace-vm.js';
import { findInternalJargon } from '../.test-dist/platform/customer-copy.js';

const TENANT = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';

test('tenantScopedApiPath encodes tenant and normalizes slashes', () => {
  assert.equal(
    tenantScopedApiPath(TENANT, '/licence'),
    `/api/v1/tenants/${encodeURIComponent(TENANT)}/licence`,
  );
  assert.equal(
    tenantScopedApiPath(TENANT, 'ncm/jobs'),
    `/api/v1/tenants/${encodeURIComponent(TENANT)}/ncm/jobs`,
  );
});

test('pending backend contracts cover documented pending workspaces', () => {
  for (const id of ['ui-062', 'ui-070', 'ui-071', 'ui-072', 'ui-094']) {
    assert.ok(pendingBackendWorkspaceContract(id), id);
  }
  assert.equal(pendingBackendWorkspaceContract('ui-055'), null);
  assert.equal(
    Object.keys(PENDING_BACKEND_WORKSPACE_CONTRACTS).sort().join(','),
    'ui-062,ui-070,ui-071,ui-072,ui-094',
  );
});

test('browserScopedApiPath prefixes gateway segment', () => {
  assert.match(
    browserScopedApiPath(TENANT, '/service-assurance/disputes'),
    /\/browser\/api\/v1\/tenants\/.+\/service-assurance\/disputes$/,
  );
});

test('buildPendingBackendWorkspaceVm lists required APIs and never claims live data', () => {
  const ncm = buildPendingBackendWorkspaceVm('ui-062', 'Jobs');
  assert.equal(ncm.uiCode, 'UI-062');
  assert.equal(ncm.featureCode, 'CAPABILITY_PENDING');
  assert.match(ncm.message, /Jobs/);
  assert.ok(ncm.contracts.some((row) => row.operationId.includes('OP-NCM-JOB')));
  assert.ok(ncm.contracts.every((row) => row.examplePath.startsWith('/api/v1/tenants/')));
  assert.ok(ncm.contracts.every((row) => row.displayName && !row.displayName.startsWith('OP-')));
  assert.ok(ncm.gaps.length > 0);
  assert.deepEqual(findInternalJargon(ncm.message), []);
  assert.deepEqual(findInternalJargon(ncm.featureDetail), []);
  for (const gap of ncm.gaps) {
    assert.deepEqual(findInternalJargon(gap), []);
  }

  const lic = buildPendingBackendWorkspaceVm('ui-094', 'Licensed vs used');
  assert.equal(lic.uiCode, 'UI-094');
  assert.ok(lic.contracts.some((row) => row.operationId === 'OP-LIC-GET'));
  assert.match(lic.gaps.join(' '), /usage/i);
  assert.doesNotMatch(lic.title, /Live/i);

  const sla = buildPendingBackendWorkspaceVm('ui-071', 'Violations');
  assert.equal(sla.uiCode, 'UI-071');
  assert.ok(sla.contracts.some((row) => row.operationId === 'OP-SLA-DISPUTE'));
  assert.ok(sla.contracts.some((row) => row.examplePath.includes('/service-assurance/disputes')));
  assert.match(sla.gaps.join(' '), /synthetic availability|posture charts/i);
  assert.deepEqual(findInternalJargon(`${sla.title} ${sla.message} ${sla.featureDetail}`), []);
  for (const gap of sla.gaps) {
    assert.deepEqual(findInternalJargon(gap), []);
  }
  for (const row of sla.contracts) {
    assert.deepEqual(findInternalJargon(row.uiBinding), []);
    assert.deepEqual(findInternalJargon(row.displayName), []);
  }
});

test('unknown workspace tab copy stays honest', () => {
  const vm = buildPendingBackendWorkspaceVm('ui-094', 'Templates');
  assert.match(vm.message, /no certified Core API/);
});
