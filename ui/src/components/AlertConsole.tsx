import React, { useEffect, useState } from 'react';
import { alertTabPlan, loadAlerts, type AlertRow } from '../platform/alert-read';
import { ThresholdRulesPanel } from './ThresholdRulesPanel';
import {
  demoAlertEmptyState,
  demoAlertGenerationNotice,
  demoFailureText,
  demoModeEnabled,
  demoTenantTruncationNotice,
} from '../platform/demo-mode';
import {
  loadTenants,
  tenantOptionLabel,
  type ReadFailureKind,
  type TenantChoice,
} from '../platform/entity-read';

const STATES = ['', 'NEW', 'ACKNOWLEDGED', 'ASSIGNED', 'INVESTIGATING', 'MONITORING_RECOVERY', 'RESOLVED', 'CLOSED'] as const;
const SEVERITY_TOKEN = /^[A-Za-z][A-Za-z0-9_]{0,11}$/;

type ConsoleState =
  | { readonly kind: 'loading' }
  | {
      readonly kind: 'failed';
      readonly failure: ReadFailureKind;
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly tenantsTruncated: boolean;
    }
  | {
      readonly kind: 'unavailable-tab';
      readonly message: string;
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly tenantsTruncated: boolean;
    }
  | {
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly alerts: readonly AlertRow[];
      readonly total: number;
      readonly hasMore: boolean;
      readonly tenantsTruncated: boolean;
      readonly tenantReadEmpty: boolean;
    };

export const AlertConsole: React.FC<{ readonly activeTab?: string }> = ({ activeTab = 'All' }) => {
  const demoMode = demoModeEnabled();
  const [tenantId, setTenantId] = useState('');
  const [stateFilter, setStateFilter] = useState('');
  const [severityFilter, setSeverityFilter] = useState('');
  const [state, setState] = useState<ConsoleState>({ kind: 'loading' });
  const tabPlan = alertTabPlan(activeTab);
  const tabState = tabPlan.kind === 'query' ? tabPlan.state : undefined;

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });

    const run = async () => {
      const tenants = await loadTenants(controller.signal);
      if (controller.signal.aborted) return;
      if (!tenants.ok) {
        setState({
          kind: 'failed',
          failure: tenants.kind,
          message: demoFailureText(tenants.message, tenants.kind, 'alerts', demoMode),
          tenants: [],
          tenantId: '',
          tenantsTruncated: false,
        });
        return;
      }
      const selected = tenants.value.items.some((tenant) => tenant.tenantId === tenantId)
        ? tenantId
        : tenants.value.items[0]?.tenantId ?? '';
      if (selected !== tenantId) setTenantId(selected);
      if (tabPlan.kind === 'unavailable') {
        setState({
          kind: 'unavailable-tab',
          message: tabPlan.message,
          tenants: tenants.value.items,
          tenantId: selected,
          tenantsTruncated: tenants.value.hasMore,
        });
        return;
      }
      if (tenants.value.items.length === 0) {
        setState({
          kind: 'ready',
          tenants: [],
          tenantId: '',
          alerts: [],
          total: 0,
          hasMore: false,
          tenantsTruncated: tenants.value.hasMore,
          tenantReadEmpty: true,
        });
        return;
      }
      const severity = severityFilter.trim();
      if (severity !== '' && !SEVERITY_TOKEN.test(severity)) {
        setState({
          kind: 'failed',
          failure: 'invalid',
          message: demoMode
            ? 'Enter a valid severity filter (letters, numbers, or underscores).'
            : 'The severity filter is not a bounded alert severity token. No alert rows are shown.',
          tenants: tenants.value.items,
          tenantId: selected,
          tenantsTruncated: tenants.value.hasMore,
        });
        return;
      }
      const alerts = await loadAlerts(
        selected,
        {
          state: tabState || stateFilter || undefined,
          severity: severity || undefined,
        },
        controller.signal,
      );
      if (controller.signal.aborted) return;
      if (!alerts.ok) {
        setState({
          kind: 'failed',
          failure: alerts.kind,
          message: demoFailureText(alerts.message, alerts.kind, 'alerts', demoMode),
          tenants: tenants.value.items,
          tenantId: selected,
          tenantsTruncated: tenants.value.hasMore,
        });
        return;
      }
      setState({
        kind: 'ready',
        tenants: tenants.value.items,
        tenantId: selected,
        alerts: alerts.value.items,
        total: alerts.value.total,
        hasMore: alerts.value.hasMore,
        tenantsTruncated: tenants.value.hasMore,
        tenantReadEmpty: false,
      });
    };

    void run().catch(() => {
      if (controller.signal.aborted) return;
      setState({
        kind: 'failed',
        failure: 'unavailable',
        message: demoMode
          ? 'Unable to load alerts.'
          : 'The alert list could not be read from Core. No alert rows are shown.',
        tenants: [],
        tenantId: '',
        tenantsTruncated: false,
      });
    });
    return () => controller.abort();
  }, [tenantId, stateFilter, severityFilter, activeTab, tabPlan.kind, tabState, tabPlan.kind === 'unavailable' ? tabPlan.message : '']);

  const tenants = state.kind === 'loading' ? [] : state.tenants;
  const selectedTenant = state.kind === 'loading' ? tenantId : state.tenantId;
  const tenantsTruncated = state.kind !== 'loading' && state.tenantsTruncated;
  const lifecycleValue = tabState ?? stateFilter;

  const selector = tenants.length > 1 ? (
    <label className="device-list__tenant">
      Tenant
      <select value={selectedTenant} onChange={(event) => setTenantId(event.target.value)}>
        {tenants.map((tenant) => (
          <option key={tenant.tenantId} value={tenant.tenantId}>
            {tenantOptionLabel(tenants, tenant)}
          </option>
        ))}
      </select>
    </label>
  ) : null;

  const filters = (
    <>
      <label className="device-list__tenant">
        Lifecycle state
        <select
          value={lifecycleValue}
          disabled={tabState !== undefined}
          onChange={(event) => setStateFilter(event.target.value)}
        >
          {STATES.map((value) => (
            <option key={value || 'any'} value={value}>
              {value || 'Any'}
            </option>
          ))}
        </select>
      </label>
      <label className="device-list__tenant">
        {demoMode ? 'Severity' : 'Severity token'}
        <input
          value={severityFilter}
          onChange={(event) => setSeverityFilter(event.target.value)}
          maxLength={12}
          autoComplete="off"
          spellCheck={false}
        />
      </label>
    </>
  );

  return (
    <div className="device-list" data-alert-console-state={state.kind === 'failed' ? state.failure : state.kind}>
      <p className="device-list__status" role="status">
        {demoAlertGenerationNotice(demoMode)}
      </p>
      {selector}
      {filters}
      {tenantsTruncated ? (
        <p role="status">{demoTenantTruncationNotice(demoMode)}</p>
      ) : null}
      {state.kind === 'loading' ? (
        <p className="device-list__status" role="status">
          {demoMode ? 'Loading alerts...' : 'Reading the authorized alert list from Core.'}
        </p>
      ) : null}
      {state.kind === 'failed' ? (
        <div role="alert">
          <p>{state.message}</p>
          <p>{demoMode ? 'No alert rows are shown.' : 'No alert rows are shown. This is not an empty healthy estate.'}</p>
        </div>
      ) : null}
      {state.kind === 'unavailable-tab' ? (
        <p className="device-list__status" role="status">
          {state.message} No alert rows are shown.
        </p>
      ) : null}
      {state.kind === 'ready' && state.tenantReadEmpty ? (
        <p className="device-list__status" role="status">
          {demoMode
            ? 'No tenants available for this account.'
            : 'Core returned no authorized tenants. No alert list was requested.'}
        </p>
      ) : null}
      {state.kind === 'ready' && !state.tenantReadEmpty ? (
        <>
          {demoMode ? null : (
            <p className="device-list__status" role="status">
              Rows below are the authorized Core alert list. Severity and semantic state stay separate.
              {tabState ? ` The ${activeTab} tab requests lifecycle state ${tabState}.` : ''}
            </p>
          )}
          <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Alert list">
            <table className="health-overview__table">
              <caption>
                {demoMode
                  ? `Alerts (${state.total} total).${state.hasMore ? ' More alerts exist beyond this page.' : ''}`
                  : `Alerts returned by Core for the selected tenant. ${state.total} total.${state.hasMore ? ' More alerts exist beyond this page.' : ''}`}
              </caption>
              <thead>
                <tr>
                  <th scope="col">Lifecycle</th>
                  <th scope="col">Severity</th>
                  <th scope="col">Semantic state</th>
                  <th scope="col">Confidence</th>
                  <th scope="col">Entity</th>
                  <th scope="col">Last evaluated</th>
                </tr>
              </thead>
              <tbody>
                {state.alerts.length === 0 ? (
                  <tr>
                    <td colSpan={6}>
                      <div className="health-overview__empty-rows" role="status">
                        {demoAlertEmptyState(demoMode)}
                      </div>
                    </td>
                  </tr>
                ) : (
                  state.alerts.map((alert) => (
                    <tr key={alert.alertId}>
                      <td>{alert.lifecycleState}</td>
                      <td>{alert.severity}</td>
                      <td>{alert.semanticState}</td>
                      <td>{alert.confidence}</td>
                      <td>{alert.entityId}</td>
                      <td>{alert.lastEvaluatedAt}</td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </div>
          {selectedTenant ? (
            <ThresholdRulesPanel tenantId={selectedTenant} demoMode={demoMode} />
          ) : null}
        </>
      ) : null}
    </div>
  );
};
