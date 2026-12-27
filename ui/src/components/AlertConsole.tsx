import React, { useEffect, useState } from 'react';
import { loadAlerts, type AlertRow } from '../platform/alert-read';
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
      readonly kind: 'ready';
      readonly tenants: readonly TenantChoice[];
      readonly tenantId: string;
      readonly alerts: readonly AlertRow[];
      readonly total: number;
      readonly hasMore: boolean;
      readonly tenantsTruncated: boolean;
      readonly tenantReadEmpty: boolean;
    };

export const AlertConsole: React.FC = () => {
  const [tenantId, setTenantId] = useState('');
  const [stateFilter, setStateFilter] = useState('');
  const [severityFilter, setSeverityFilter] = useState('');
  const [state, setState] = useState<ConsoleState>({ kind: 'loading' });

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
          message: tenants.message,
          tenants: [],
          tenantId: '',
          tenantsTruncated: false,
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
      const selected = tenants.value.items.some((tenant) => tenant.tenantId === tenantId)
        ? tenantId
        : tenants.value.items[0].tenantId;
      if (selected !== tenantId) setTenantId(selected);
      const severity = severityFilter.trim();
      if (severity !== '' && !SEVERITY_TOKEN.test(severity)) {
        setState({
          kind: 'failed',
          failure: 'invalid',
          message: 'The severity filter is not a bounded alert severity token. No alert rows are shown.',
          tenants: tenants.value.items,
          tenantId: selected,
          tenantsTruncated: tenants.value.hasMore,
        });
        return;
      }
      const alerts = await loadAlerts(
        selected,
        {
          state: stateFilter || undefined,
          severity: severity || undefined,
        },
        controller.signal,
      );
      if (controller.signal.aborted) return;
      if (!alerts.ok) {
        setState({
          kind: 'failed',
          failure: alerts.kind,
          message: alerts.message,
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
        message: 'The alert list could not be read from Core. No alert rows are shown.',
        tenants: [],
        tenantId: '',
        tenantsTruncated: false,
      });
    });
    return () => controller.abort();
  }, [tenantId, stateFilter, severityFilter]);

  const selector = (tenants: readonly TenantChoice[], selected: string) =>
    tenants.length > 1 ? (
      <label className="device-list__tenant">
        Tenant
        <select value={selected} onChange={(event) => setTenantId(event.target.value)}>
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
        <select value={stateFilter} onChange={(event) => setStateFilter(event.target.value)}>
          {STATES.map((value) => (
            <option key={value || 'any'} value={value}>
              {value || 'Any'}
            </option>
          ))}
        </select>
      </label>
      <label className="device-list__tenant">
        Severity token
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

  if (state.kind === 'loading') {
    return (
      <p className="device-list__status" role="status">
        Reading the authorized alert list from Core.
      </p>
    );
  }

  if (state.kind === 'failed') {
    return (
      <div className="device-list__status" role="alert" data-alert-console-state={state.failure}>
        {selector(state.tenants, state.tenantId)}
        {state.tenants.length > 0 ? filters : null}
        {state.tenantsTruncated ? (
          <p role="status">Only the first page of authorized tenants is listed.</p>
        ) : null}
        <p>{state.message}</p>
        <p>No alert rows are shown. This is not an empty healthy estate.</p>
      </div>
    );
  }

  if (state.tenantReadEmpty) {
    return (
      <div className="device-list" data-alert-console-state="ready">
        <p className="device-list__status" role="status">
          Core returned no authorized tenants. No alert list was requested.
        </p>
        {state.tenantsTruncated ? (
          <p role="status">Only the first page of authorized tenants is listed.</p>
        ) : null}
      </div>
    );
  }

  return (
    <div className="device-list" data-alert-console-state="ready">
      <p className="device-list__status" role="status">
        Rows below are the authorized Core alert list. Severity and semantic state stay separate.
      </p>
      {selector(state.tenants, state.tenantId)}
      {state.tenantsTruncated ? (
        <p role="status">Only the first page of authorized tenants is listed.</p>
      ) : null}
      {filters}
      <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Alert list">
        <table className="health-overview__table">
          <caption>
            Alerts returned by Core for the selected tenant. {state.total} total.
            {state.hasMore ? ' More alerts exist beyond this page.' : ''}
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
                    Core returned no alerts for this tenant and filter. This is an authorized empty page, not a fabricated console.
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
    </div>
  );
};
