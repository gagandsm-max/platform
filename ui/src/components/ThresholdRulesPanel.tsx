import React, { useEffect, useState } from 'react';
import {
  THRESHOLD_METRIC_PRESETS,
  THRESHOLD_OPERATORS,
  THRESHOLD_SEVERITIES,
  createThresholdRule,
  draftFromThresholdRule,
  emptyThresholdRuleDraft,
  loadThresholdRules,
  metricDisplayLabel,
  setThresholdRuleEnabled,
  updateThresholdRule,
  type MetricPresetId,
  type ThresholdOperator,
  type ThresholdRuleDraft,
  type ThresholdRuleRecord,
  type ThresholdSeverity,
} from '../platform/threshold-rules';

type RulesState =
  | { readonly kind: 'loading' }
  | { readonly kind: 'failed'; readonly message: string }
  | { readonly kind: 'ready'; readonly rules: readonly ThresholdRuleRecord[] };

const operatorSymbol = (op: ThresholdOperator): string => {
  switch (op) {
    case 'GT': return '>';
    case 'GE': return '>=';
    case 'LT': return '<';
    case 'LE': return '<=';
    case 'EQ': return '=';
    case 'NE': return '!=';
  }
};

export const ThresholdRulesPanel: React.FC<{
  readonly tenantId: string;
  readonly demoMode: boolean;
}> = ({ tenantId, demoMode }) => {
  const [state, setState] = useState<RulesState>({ kind: 'loading' });
  const [formOpen, setFormOpen] = useState(false);
  const [editingRuleId, setEditingRuleId] = useState<string | null>(null);
  const [draft, setDraft] = useState<ThresholdRuleDraft>(emptyThresholdRuleDraft());
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    setState({ kind: 'loading' });
    void loadThresholdRules(tenantId, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (!result.ok) {
        setState({ kind: 'failed', message: result.message });
        return;
      }
      setState({ kind: 'ready', rules: result.value });
    });
    return () => controller.abort();
  }, [tenantId, reloadKey]);

  const activePreset = THRESHOLD_METRIC_PRESETS.find((p) => p.id === draft.presetId);

  const openCreate = () => {
    setEditingRuleId(null);
    setDraft(emptyThresholdRuleDraft());
    setNotice(null);
    setFormOpen(true);
  };

  const openEdit = (rule: ThresholdRuleRecord) => {
    if (rule.sharedDefault) return;
    setEditingRuleId(rule.ruleId);
    setDraft(draftFromThresholdRule(rule));
    setNotice(null);
    setFormOpen(true);
  };

  const onSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setNotice(null);
    const controller = new AbortController();
    const res = editingRuleId
      ? await updateThresholdRule(tenantId, editingRuleId, draft, controller.signal)
      : await createThresholdRule(tenantId, draft, controller.signal);
    setBusy(false);
    if (!res.ok) {
      setNotice(res.message);
      return;
    }
    setFormOpen(false);
    setEditingRuleId(null);
    setNotice(editingRuleId ? 'Threshold rule updated.' : 'Threshold rule created.');
    setReloadKey((k) => k + 1);
  };

  const onToggle = async (rule: ThresholdRuleRecord) => {
    if (busy || rule.sharedDefault) return;
    setBusy(true);
    setNotice(null);
    const controller = new AbortController();
    const nextEnabled = !rule.enabled;
    const res = await setThresholdRuleEnabled(tenantId, rule.ruleId, nextEnabled, controller.signal);
    setBusy(false);
    if (!res.ok) {
      setNotice(res.message);
      return;
    }
    setNotice(nextEnabled ? 'Threshold rule enabled.' : 'Threshold rule disabled.');
    setReloadKey((k) => k + 1);
  };

  return (
    <section className="threshold-rules" aria-label="Threshold rules" data-demo-mode={demoMode ? 'on' : 'off'}>
      <div className="threshold-rules__header">
        <div>
          <h2>Threshold rules</h2>
          <p className="notify-settings__hint">
            Manage ping, CPU, memory, and interface threshold rules for this tenant. Built-in defaults stay read-only.
          </p>
        </div>
        <button type="button" onClick={openCreate} disabled={busy}>
          New threshold rule
        </button>
      </div>

      {notice ? <p className="device-list__status" role="status">{notice}</p> : null}

      {formOpen ? (
        <form className="threshold-rules__form" onSubmit={onSubmit}>
          <h3>{editingRuleId ? 'Edit threshold rule' : 'Create threshold rule'}</h3>
          <label className="notify-settings__field">
            Rule title
            <input
              value={draft.title}
              maxLength={128}
              onChange={(e) => setDraft((c) => ({ ...c, title: e.target.value }))}
              placeholder="e.g. Memory utilization high"
            />
          </label>
          <label className="notify-settings__field">
            Metric
            <select
              value={draft.presetId}
              onChange={(e) => setDraft((c) => ({ ...c, presetId: e.target.value as MetricPresetId }))}
            >
              {THRESHOLD_METRIC_PRESETS.map((preset) => (
                <option key={preset.id} value={preset.id}>
                  {preset.label}
                </option>
              ))}
            </select>
          </label>
          {activePreset?.needsIfIndex ? (
            <label className="notify-settings__field">
              Interface index (SNMP ifIndex)
              <input
                value={draft.ifIndex}
                inputMode="numeric"
                onChange={(e) => setDraft((c) => ({ ...c, ifIndex: e.target.value }))}
              />
            </label>
          ) : null}
          <div className="threshold-rules__row">
            <label className="notify-settings__field">
              Operator
              <select
                value={draft.operator}
                onChange={(e) => setDraft((c) => ({ ...c, operator: e.target.value as ThresholdOperator }))}
              >
                {THRESHOLD_OPERATORS.map((op) => (
                  <option key={op.value} value={op.value}>
                    {op.label}
                  </option>
                ))}
              </select>
            </label>
            <label className="notify-settings__field">
              Threshold ({activePreset?.unitHint ?? ''})
              <input
                value={draft.limitValue}
                inputMode="decimal"
                onChange={(e) => setDraft((c) => ({ ...c, limitValue: e.target.value }))}
              />
            </label>
            <label className="notify-settings__field">
              Consecutive samples
              <input
                value={draft.consecutiveSamples}
                inputMode="numeric"
                onChange={(e) => setDraft((c) => ({ ...c, consecutiveSamples: e.target.value }))}
              />
            </label>
            <label className="notify-settings__field">
              Severity
              <select
                value={draft.severity}
                onChange={(e) => setDraft((c) => ({ ...c, severity: e.target.value as ThresholdSeverity }))}
              >
                {THRESHOLD_SEVERITIES.map((sev) => (
                  <option key={sev} value={sev}>
                    {sev}
                  </option>
                ))}
              </select>
            </label>
          </div>
          <div className="notify-settings__actions">
            <button type="submit" disabled={busy}>
              {editingRuleId ? 'Save changes' : 'Create rule'}
            </button>
            <button
              type="button"
              disabled={busy}
              onClick={() => {
                setFormOpen(false);
                setEditingRuleId(null);
              }}
            >
              Cancel
            </button>
          </div>
        </form>
      ) : null}

      {state.kind === 'loading' ? (
        <p className="device-list__status" role="status">Loading threshold rules...</p>
      ) : null}

      {state.kind === 'failed' ? (
        <div role="alert">
          <p>{state.message}</p>
        </div>
      ) : null}

      {state.kind === 'ready' ? (
        <div className="health-overview__table-scroll" role="region" tabIndex={0} aria-label="Threshold rules table">
          <table className="health-overview__table">
            <caption>Threshold rules ({state.rules.length} total).</caption>
            <thead>
              <tr>
                <th scope="col">Title</th>
                <th scope="col">Metric</th>
                <th scope="col">Condition</th>
                <th scope="col">Severity</th>
                <th scope="col">Scope</th>
                <th scope="col">Status</th>
                <th scope="col">Actions</th>
              </tr>
            </thead>
            <tbody>
              {state.rules.map((rule) => (
                <tr key={rule.ruleId}>
                  <td>{rule.title}</td>
                  <td>{metricDisplayLabel(rule.metricId)}</td>
                  <td>
                    {operatorSymbol(rule.operator)} {rule.limitValue} ({rule.consecutiveSamples}{' '}
                    {rule.consecutiveSamples === 1 ? 'sample' : 'samples'})
                  </td>
                  <td>{rule.severity}</td>
                  <td>{rule.sharedDefault ? 'Built-in default' : 'Tenant rule'}</td>
                  <td>{rule.enabled ? 'Enabled' : 'Disabled'}</td>
                  <td>
                    {rule.sharedDefault ? (
                      <span>Read-only</span>
                    ) : (
                      <div className="threshold-rules__actions">
                        <button type="button" disabled={busy} onClick={() => openEdit(rule)}>
                          Edit
                        </button>
                        <button type="button" disabled={busy} onClick={() => void onToggle(rule)}>
                          {rule.enabled ? 'Disable' : 'Enable'}
                        </button>
                      </div>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : null}
    </section>
  );
};
