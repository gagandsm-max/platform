import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import {
  CADENCE_MODES,
  COMPARISON_OPERATORS,
  ON_FALSE_ACTIONS,
  ON_UNKNOWN_ACTIONS,
  POLICY_NAME_MAX,
  RANGE_OPERATORS,
  SCOPE_KINDS,
  SEVERITIES,
  createAlertPolicy,
  createAlertPolicyVersion,
  type AlertPolicySummary,
  type AlertPolicyVersion,
} from '../../platform/alert-policy-client';
import {
  CONDITION_WRAPPERS,
  EMPTY_POLICY_DRAFT,
  cadenceModeLabel,
  conditionKindLabel,
  definitionFromDraft,
  formIssuesFromServer,
  onFalseLabel,
  onUnknownLabel,
  operatorLabel,
  policyFailure,
  policyFormIssues,
  scopeKindLabel,
  severityLabel,
  type ConditionMode,
  type ConditionWrapper,
  type PolicyFormDraft,
  type PolicyFormField,
} from '../../platform/alert-policy-vm';
import { fetchEntityPage } from '../../platform/entity-monitoring-client';
import type { EntityRecord } from '../../platform/entity-monitoring';
import { MetricObservationClientError } from '../../platform/metric-observations';
import { technicalSummary } from '../../platform/provisioning-vm';
import { listSites, type SiteRecord } from '../../platform/sites-client';
import { OutcomeNotice } from '../provisioning/ProvisioningStatus';

export type PolicyFormMode =
  | { readonly kind: 'create' }
  | { readonly kind: 'version'; readonly policy: AlertPolicySummary; readonly fromVersionNo: number; readonly draft: PolicyFormDraft };

interface AlertPolicyFormProps {
  session: CoreApiSession;
  tenantId: string;
  mode: PolicyFormMode;
  onCreated: (policy: AlertPolicySummary) => void;
  onVersionCreated: (version: AlertPolicyVersion) => void;
  /** Called when the policy changed underneath the form; the caller reloads it. */
  onStale: () => void;
  onCancel: () => void;
}

const WRAPPER_LABELS: Readonly<Record<ConditionWrapper, string>> = {
  NONE: 'Raise as soon as the condition is true',
  DURATION: 'Only after it stays true for a duration',
  CONSECUTIVE: 'Only after several consecutive evaluations',
};
const MODE_LABELS: Readonly<Record<ConditionMode, string>> = {
  STATIC: conditionKindLabel('STATIC'),
  RATE: conditionKindLabel('RATE'),
  MISSING: conditionKindLabel('MISSING'),
  ADVANCED: 'Advanced: enter the full condition as JSON',
};
const CONDITION_MODE_ORDER: readonly ConditionMode[] = ['STATIC', 'RATE', 'MISSING', 'ADVANCED'];

type Issues = Partial<Record<PolicyFormField, string>>;
type Notice = { title: string; message: string; technical: string | null };

export const AlertPolicyForm: React.FC<AlertPolicyFormProps> = ({ session, tenantId, mode, onCreated, onVersionCreated, onStale, onCancel }) => {
  const [draft, setDraft] = useState<PolicyFormDraft>(mode.kind === 'version' ? mode.draft : EMPTY_POLICY_DRAFT);
  const [issues, setIssues] = useState<Issues>({});
  const [notice, setNotice] = useState<Notice | null>(null);
  const [busy, setBusy] = useState(false);
  const [sites, setSites] = useState<{
    loading: boolean;
    failure: CoreFailure | null;
    items: readonly SiteRecord[] | null;
  }>({ loading: false, failure: null, items: null });
  const [entities, setEntities] = useState<{
    loading: boolean;
    failed: boolean;
    items: readonly EntityRecord[] | null;
  }>({ loading: false, failed: false, items: null });
  const headingRef = useRef<HTMLHeadingElement>(null);
  const formRef = useRef<HTMLFormElement>(null);
  const noticeRef = useRef<HTMLDivElement>(null);
  const [focusNotice, setFocusNotice] = useState(0);

  useEffect(() => {
    headingRef.current?.focus();
  }, []);

  useEffect(() => {
    if (focusNotice > 0) noticeRef.current?.focus();
  }, [focusNotice]);

  useEffect(() => {
    if (draft.scopeKind !== 'SITE') {
      setSites({ loading: false, failure: null, items: null });
      return undefined;
    }
    const controller = new AbortController();
    setSites({ loading: true, failure: null, items: null });
    void listSites(session, tenantId, { page: 1, limit: 50 }, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setSites(next.kind === 'ok'
        ? { loading: false, failure: null, items: next.page.items }
        : { loading: false, failure: next, items: null });
    });
    return () => controller.abort();
  }, [session, tenantId, draft.scopeKind]);

  useEffect(() => {
    if (draft.scopeKind !== 'ENTITY') {
      setEntities({ loading: false, failed: false, items: null });
      return undefined;
    }
    const controller = new AbortController();
    setEntities({ loading: true, failed: false, items: null });
    void fetchEntityPage(session, tenantId, 1, 50, controller.signal)
      .then((next) => {
        if (controller.signal.aborted) return;
        setEntities({ loading: false, failed: false, items: next.page.items });
      })
      .catch((error: unknown) => {
        if (controller.signal.aborted) return;
        const failed = !(error instanceof MetricObservationClientError && error.code === 'ABORTED');
        setEntities({ loading: false, failed, items: null });
      });
    return () => controller.abort();
  }, [session, tenantId, draft.scopeKind]);

  const update = (patch: Partial<PolicyFormDraft>) => {
    setDraft((current) => ({ ...current, ...patch }));
  };

  const focusFirstInvalid = () => {
    setTimeout(() => {
      const first = formRef.current?.querySelector<HTMLElement>('[aria-invalid="true"]');
      if (first) first.focus();
      else noticeRef.current?.focus();
    }, 0);
  };

  const id = (field: PolicyFormField) => `alert-policy-${field}`;
  const a11y = (field: PolicyFormField, required: boolean, hint?: boolean) => {
    const describedBy = [hint ? `${id(field)}-hint` : null, issues[field] ? `${id(field)}-error` : null].filter(Boolean).join(' ');
    return {
      id: id(field),
      'aria-required': required ? true : undefined,
      'aria-invalid': issues[field] ? true : undefined,
      'aria-describedby': describedBy || undefined,
    } as const;
  };
  const error = (field: PolicyFormField) => (issues[field]
    ? <span id={`${id(field)}-error`} className="provisioning__field-error">{issues[field]}</span>
    : null);
  const hint = (field: PolicyFormField, text: string) => <span id={`${id(field)}-hint`} className="provisioning__hint">{text}</span>;

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (busy) return;
    setNotice(null);
    const local = policyFormIssues(draft, { requireName: mode.kind === 'create' });
    if (Object.keys(local).length > 0) {
      setIssues(local);
      focusFirstInvalid();
      return;
    }
    setIssues({});
    setBusy(true);
    const definition = definitionFromDraft(draft);
    const result = mode.kind === 'create'
      ? await createAlertPolicy(session, tenantId, { name: draft.name, definition })
      : await createAlertPolicyVersion(session, tenantId, mode.policy.policyId, mode.policy.version, definition);
    setBusy(false);
    if (result.kind === 'created') {
      // Defense in depth: createAlertPolicy already CONTEXT_MISMATCH unless DRAFT.
      if (result.policy.lifecycleState !== 'DRAFT') {
        setNotice({
          title: 'Unexpected create response',
          message: 'The Core did not return a draft policy. Nothing was applied as a trusted create.',
          technical: `policy ${result.policy.policyId} · stage ${result.policy.lifecycleState}`,
        });
        setFocusNotice((n) => n + 1);
        return;
      }
      onCreated(result.policy);
      return;
    }
    if (result.kind === 'version-created') {
      onVersionCreated(result.version);
      return;
    }
    const copy = policyFailure(result, mode.kind === 'create' ? 'create' : 'version');
    setNotice({ title: copy.title, message: copy.message, technical: technicalSummary(result) });
    if (result.kind === 'stale') onStale();
    const server = result.kind === 'validation' ? formIssuesFromServer(result.fieldErrors, draft) : {};
    if (Object.keys(server).length > 0) {
      setIssues(server);
      focusFirstInvalid();
    } else {
      setFocusNotice((n) => n + 1);
    }
  };

  const range = (RANGE_OPERATORS as readonly string[]).includes(draft.operator);
  const guided = draft.conditionMode !== 'ADVANCED';
  const heading = mode.kind === 'create' ? 'New alert policy' : `New version of “${mode.policy.name}”`;

  return (
    <section className="provisioning__panel alert-policy__form-panel" aria-labelledby="alert-policy-form-heading"
      onKeyDown={(event) => { if (event.key === 'Escape' && !(event.target instanceof HTMLSelectElement)) onCancel(); }}>
      <h3 id="alert-policy-form-heading" ref={headingRef} tabIndex={-1}>{heading}</h3>
      <p className="provisioning__hint">
        {mode.kind === 'create'
          ? 'A new policy starts as a draft. It does not raise customer alerts until it has passed backtest and shadow and is activated.'
          : `Starts from version ${mode.fromVersionNo}. Saving creates a new immutable version; earlier versions are kept unchanged. The policy stays in its current stage.`}
      </p>
      {notice ? (
        <OutcomeNotice ref={noticeRef} tone="error" title={notice.title} message={notice.message} technical={notice.technical} testId="alert-policy-form-outcome" />
      ) : null}
      {issues.form ? <p className="provisioning__field-error" id="alert-policy-form-error">{issues.form}</p> : null}
      <form ref={formRef} className="provisioning__form" onSubmit={submit} noValidate autoComplete="off">
        {mode.kind === 'create' ? (
          <div className="provisioning__field">
            <label htmlFor={id('name')}>Policy name (required)</label>
            <input type="text" value={draft.name} maxLength={POLICY_NAME_MAX} {...a11y('name', true)} onChange={(e) => update({ name: e.target.value })} />
            {error('name')}
          </div>
        ) : null}

        <fieldset>
          <legend>What it watches</legend>
          <div className="provisioning__inline-fields">
            <div className="provisioning__field">
              <label htmlFor={id('scopeKind')}>Scope</label>
              <select value={draft.scopeKind} {...a11y('scopeKind', true)} onChange={(e) => update({ scopeKind: e.target.value, scopeId: '' })}>
                {SCOPE_KINDS.map((k) => <option key={k} value={k}>{scopeKindLabel(k)}</option>)}
              </select>
              {error('scopeKind')}
            </div>
            {draft.scopeKind !== 'TENANT' ? (
              <div className="provisioning__field">
                <label htmlFor={id('scopeId')}>{scopeKindLabel(draft.scopeKind)} ID (required)</label>
                <input
                  type="text"
                  value={draft.scopeId}
                  spellCheck={false}
                  {...a11y('scopeId', true, true)}
                  onChange={(e) => update({ scopeId: e.target.value })}
                />
                {hint(
                  'scopeId',
                  draft.scopeKind === 'SITE'
                    ? (sites.loading
                      ? 'Loading authorized sites…'
                      : sites.failure
                        ? 'Site inventory could not be loaded. Paste the site UUID from Inventory.'
                        : sites.items && sites.items.length > 0
                          ? 'Choose a site below, or paste its UUID from Inventory.'
                          : 'No sites were returned; paste the site UUID from Inventory.')
                    : draft.scopeKind === 'ENTITY'
                      ? (entities.loading
                        ? 'Loading authorized entities…'
                        : entities.failed
                          ? 'Entity inventory could not be loaded. Paste the entity UUID from Inventory.'
                          : entities.items && entities.items.length > 0
                            ? 'Choose an entity below, or paste its UUID from Inventory.'
                            : 'No entities were returned; paste the entity UUID from Inventory.')
                      : draft.scopeKind === 'SERVICE'
                        ? 'Paste the business-service UUID. Core H9 filters health/alert evaluation by service membership; there is no browser service inventory list yet, so this UI will not invent one.'
                        : draft.scopeKind === 'REGION'
                          ? 'Region scope is not modeled for health filtering yet. Core rejects region_id with VALIDATION_FAILED; paste a UUID only if your Core alert-policy path still accepts REGION separately from health queries.'
                          : 'Paste the UUID shown for this scope in Inventory. Group picker is not available yet.',
                )}
                {draft.scopeKind === 'SITE' && sites.failure ? (
                  <p className="provisioning__hint" role="status" data-testid="alert-policy-site-inventory-unavailable">
                    Site inventory could not be loaded for this browser session.
                  </p>
                ) : null}
                {draft.scopeKind === 'ENTITY' && entities.failed ? (
                  <p className="provisioning__hint" role="status" data-testid="alert-policy-entity-inventory-unavailable">
                    Entity inventory could not be loaded for this browser session.
                  </p>
                ) : null}
                {draft.scopeKind === 'SITE' && sites.items && sites.items.length > 0 ? (
                  <ul className="provisioning__row-actions" data-testid="alert-policy-site-results">
                    {sites.items.slice(0, 12).map((site) => (
                      <li key={site.siteId}>
                        <button
                          type="button"
                          className="provisioning__row-link"
                          aria-pressed={draft.scopeId === site.siteId}
                          data-testid={`alert-policy-site-pick-${site.siteId}`}
                          onClick={() => update({ scopeId: draft.scopeId === site.siteId ? '' : site.siteId })}
                        >
                          {draft.scopeId === site.siteId ? `Selected · ${site.name}` : site.name}
                        </button>
                      </li>
                    ))}
                  </ul>
                ) : null}
                {draft.scopeKind === 'ENTITY' && entities.items && entities.items.length > 0 ? (
                  <ul className="provisioning__row-actions" data-testid="alert-policy-entity-results">
                    {entities.items.slice(0, 12).map((entity) => (
                      <li key={entity.entityId}>
                        <button
                          type="button"
                          className="provisioning__row-link"
                          aria-pressed={draft.scopeId === entity.entityId}
                          data-testid={`alert-policy-entity-pick-${entity.entityId}`}
                          onClick={() => update({ scopeId: draft.scopeId === entity.entityId ? '' : entity.entityId })}
                        >
                          {draft.scopeId === entity.entityId ? `Selected · ${entity.displayName}` : entity.displayName}
                        </button>
                      </li>
                    ))}
                  </ul>
                ) : null}
                {error('scopeId')}
              </div>
            ) : null}
          </div>
          {draft.scopeKind !== 'TENANT' ? (
            <div className="provisioning__choice">
              <input type="checkbox" checked={draft.includeDescendants} {...a11y('includeDescendants', false)} onChange={(e) => update({ includeDescendants: e.target.checked })} />
              <label htmlFor={id('includeDescendants')}>Include everything below this scope</label>
            </div>
          ) : null}
          <div className="provisioning__inline-fields">
            <div className="provisioning__field">
              <label htmlFor={id('metricRef')}>Metric reference (optional)</label>
              <input type="text" value={draft.metricRef} spellCheck={false} {...a11y('metricRef', false)} onChange={(e) => update({ metricRef: e.target.value })} />
            </div>
            <div className="provisioning__field">
              <label htmlFor={id('monitorRef')}>Monitor reference (optional)</label>
              <input type="text" value={draft.monitorRef} spellCheck={false} {...a11y('monitorRef', false)} onChange={(e) => update({ monitorRef: e.target.value })} />
            </div>
          </div>
        </fieldset>

        <fieldset>
          <legend>Evidence</legend>
          <div className="provisioning__field">
            <label htmlFor={id('evidenceClass')}>Evidence class (required)</label>
            <input type="text" value={draft.evidenceClass} spellCheck={false} {...a11y('evidenceClass', true, true)} onChange={(e) => update({ evidenceClass: e.target.value })} />
            {hint('evidenceClass', 'The class of operational assertion this policy makes, as named in your alert evidence contracts.')}
            {error('evidenceClass')}
          </div>
          <div className="provisioning__field">
            <label htmlFor={id('evidenceContractRef')}>Evidence contract reference (required)</label>
            <input type="text" value={draft.evidenceContractRef} spellCheck={false} {...a11y('evidenceContractRef', true, true)} onChange={(e) => update({ evidenceContractRef: e.target.value })} />
            {hint('evidenceContractRef', 'The alert evidence contract that defines which corroborating evidence this policy needs before it asserts a failure.')}
            {error('evidenceContractRef')}
          </div>
        </fieldset>

        <fieldset>
          <legend>Condition</legend>
          <div className="provisioning__inline-fields">
            <div className="provisioning__field">
              <label htmlFor={id('conditionMode')}>Condition type</label>
              <select value={draft.conditionMode} {...a11y('conditionMode', true)} onChange={(e) => update({ conditionMode: e.target.value as ConditionMode })}>
                {CONDITION_MODE_ORDER.map((m) => <option key={m} value={m}>{MODE_LABELS[m]}</option>)}
              </select>
              {error('conditionMode')}
            </div>
            {guided ? (
              <div className="provisioning__field">
                <label htmlFor={id('wrapper')}>When to raise</label>
                <select value={draft.wrapper} {...a11y('wrapper', false, draft.wrapper !== 'NONE')} onChange={(e) => {
                  const wrapper = e.target.value as ConditionWrapper;
                  update({ wrapper, unknownBehavior: wrapper === 'CONSECUTIVE' ? 'RESET' : 'PAUSE', unknownGraceSeconds: '0' });
                }}>
                  {CONDITION_WRAPPERS.map((w) => <option key={w} value={w}>{WRAPPER_LABELS[w]}</option>)}
                </select>
                {draft.wrapper !== 'NONE' ? hint('wrapper', 'This Core build does not fire time-based conditions yet. The policy can be saved, but it will not raise alerts until the Core supports them.') : null}
                {error('wrapper')}
              </div>
            ) : null}
          </div>

          {guided ? (
            <>
              <div className="provisioning__inline-fields">
                <div className="provisioning__field">
                  <label htmlFor={id('inputRef')}>Signal (required)</label>
                  <input type="text" value={draft.inputRef} spellCheck={false} {...a11y('inputRef', true, true)} onChange={(e) => update({ inputRef: e.target.value })} />
                  {hint('inputRef', 'The metric or signal key the condition reads.')}
                  {error('inputRef')}
                </div>
                <div className="provisioning__field">
                  <label htmlFor={id('exprId')}>Condition ID (required)</label>
                  <input type="text" value={draft.exprId} spellCheck={false} {...a11y('exprId', true)} onChange={(e) => update({ exprId: e.target.value })} />
                  {error('exprId')}
                </div>
              </div>
              {draft.conditionMode !== 'MISSING' ? (
                <div className="provisioning__inline-fields">
                  <div className="provisioning__field">
                    <label htmlFor={id('operator')}>Comparison</label>
                    <select value={draft.operator} {...a11y('operator', true)} onChange={(e) => update({ operator: e.target.value })}>
                      {COMPARISON_OPERATORS.filter((op) => draft.conditionMode === 'STATIC' || !(RANGE_OPERATORS as readonly string[]).includes(op))
                        .map((op) => <option key={op} value={op}>{operatorLabel(op)}</option>)}
                    </select>
                    {error('operator')}
                  </div>
                  <div className="provisioning__field">
                    <label htmlFor={id('threshold')}>{range ? 'Lower bound (required)' : 'Threshold (required)'}</label>
                    <input type="text" inputMode="decimal" value={draft.threshold} {...a11y('threshold', true)} onChange={(e) => update({ threshold: e.target.value })} />
                    {error('threshold')}
                  </div>
                  {range ? (
                    <div className="provisioning__field">
                      <label htmlFor={id('thresholdHigh')}>Upper bound (required)</label>
                      <input type="text" inputMode="decimal" value={draft.thresholdHigh} {...a11y('thresholdHigh', true)} onChange={(e) => update({ thresholdHigh: e.target.value })} />
                      {error('thresholdHigh')}
                    </div>
                  ) : null}
                  <div className="provisioning__field">
                    <label htmlFor={id('unit')}>Unit (optional)</label>
                    <input type="text" value={draft.unit} {...a11y('unit', false)} onChange={(e) => update({ unit: e.target.value })} />
                  </div>
                </div>
              ) : null}
              {range && draft.conditionMode === 'STATIC' ? (
                <div className="provisioning__inline-fields">
                  <div className="provisioning__choice">
                    <input type="checkbox" checked={draft.lowerInclusive} {...a11y('lowerInclusive', false)} onChange={(e) => update({ lowerInclusive: e.target.checked })} />
                    <label htmlFor={id('lowerInclusive')}>Include the lower bound</label>
                  </div>
                  <div className="provisioning__choice">
                    <input type="checkbox" checked={draft.upperInclusive} {...a11y('upperInclusive', false)} onChange={(e) => update({ upperInclusive: e.target.checked })} />
                    <label htmlFor={id('upperInclusive')}>Include the upper bound</label>
                  </div>
                </div>
              ) : null}
              {draft.conditionMode === 'RATE' ? (
                <div className="provisioning__field">
                  <label htmlFor={id('minimumIntervalSeconds')}>Minimum interval between samples, seconds (required)</label>
                  <input type="text" inputMode="numeric" value={draft.minimumIntervalSeconds} {...a11y('minimumIntervalSeconds', true)} onChange={(e) => update({ minimumIntervalSeconds: e.target.value })} />
                  {error('minimumIntervalSeconds')}
                </div>
              ) : null}
              {draft.conditionMode === 'MISSING' ? (
                <div className="provisioning__inline-fields">
                  <div className="provisioning__field">
                    <label htmlFor={id('expectedCadenceSeconds')}>Expected reporting interval, seconds (required)</label>
                    <input type="text" inputMode="numeric" value={draft.expectedCadenceSeconds} {...a11y('expectedCadenceSeconds', true)} onChange={(e) => update({ expectedCadenceSeconds: e.target.value })} />
                    {error('expectedCadenceSeconds')}
                  </div>
                  <div className="provisioning__field">
                    <label htmlFor={id('freshnessDeadlineSeconds')}>Freshness deadline, seconds (required)</label>
                    <input type="text" inputMode="numeric" value={draft.freshnessDeadlineSeconds} {...a11y('freshnessDeadlineSeconds', true)} onChange={(e) => update({ freshnessDeadlineSeconds: e.target.value })} />
                    {error('freshnessDeadlineSeconds')}
                  </div>
                </div>
              ) : null}
              {draft.wrapper !== 'NONE' ? (
                <div className="provisioning__inline-fields">
                  <div className="provisioning__field">
                    <label htmlFor={id('wrapperExprId')}>Outer condition ID (required)</label>
                    <input type="text" value={draft.wrapperExprId} spellCheck={false} {...a11y('wrapperExprId', true)} onChange={(e) => update({ wrapperExprId: e.target.value })} />
                    {error('wrapperExprId')}
                  </div>
                  {draft.wrapper === 'DURATION' ? (
                    <div className="provisioning__field">
                      <label htmlFor={id('durationSeconds')}>Must stay true for, seconds (required)</label>
                      <input type="text" inputMode="numeric" value={draft.durationSeconds} {...a11y('durationSeconds', true)} onChange={(e) => update({ durationSeconds: e.target.value })} />
                      {error('durationSeconds')}
                    </div>
                  ) : (
                    <div className="provisioning__field">
                      <label htmlFor={id('requiredTrueCount')}>Consecutive true evaluations (required)</label>
                      <input type="text" inputMode="numeric" value={draft.requiredTrueCount} {...a11y('requiredTrueCount', true)} onChange={(e) => update({ requiredTrueCount: e.target.value })} />
                      {error('requiredTrueCount')}
                    </div>
                  )}
                  <div className="provisioning__field">
                    <label htmlFor={id('unknownBehavior')}>When evidence is unknown</label>
                    <select value={draft.unknownBehavior} {...a11y('unknownBehavior', true)} onChange={(e) => update({ unknownBehavior: e.target.value, unknownGraceSeconds: e.target.value === 'RESET' ? '0' : draft.unknownGraceSeconds })}>
                      {draft.wrapper === 'DURATION'
                        ? [<option key="PAUSE" value="PAUSE">Pause the timer</option>, <option key="RESET" value="RESET">Restart the timer</option>]
                        : [<option key="RESET" value="RESET">Restart the count</option>, <option key="SKIP" value="SKIP">Skip the evaluation</option>]}
                    </select>
                    {error('unknownBehavior')}
                  </div>
                  {draft.wrapper === 'DURATION' ? (
                    <div className="provisioning__field">
                      <label htmlFor={id('unknownGraceSeconds')}>Unknown-evidence grace, seconds</label>
                      <input type="text" inputMode="numeric" value={draft.unknownGraceSeconds} {...a11y('unknownGraceSeconds', true)} onChange={(e) => update({ unknownGraceSeconds: e.target.value })} />
                      {error('unknownGraceSeconds')}
                    </div>
                  ) : null}
                </div>
              ) : null}
            </>
          ) : (
            <div className="provisioning__field">
              <label htmlFor={id('rootConditionJson')}>Condition JSON (required)</label>
              <textarea rows={10} value={draft.rootConditionJson} spellCheck={false} className="alert-policy__json" {...a11y('rootConditionJson', true, true)} onChange={(e) => update({ rootConditionJson: e.target.value })} />
              {hint('rootConditionJson', 'A ThresholdExprV1 object using the policy format field names, for example expr_id, kind, input_ref, fire, child or children. Groups cannot contain other groups.')}
              {error('rootConditionJson')}
            </div>
          )}
        </fieldset>

        <fieldset>
          <legend>Severity and outcome</legend>
          <div className="provisioning__inline-fields">
            <div className="provisioning__field">
              <label htmlFor={id('onTrue')}>Severity when true</label>
              <select value={draft.onTrue} {...a11y('onTrue', true)} onChange={(e) => update({ onTrue: e.target.value })}>
                {SEVERITIES.map((s) => <option key={s} value={s}>{severityLabel(s)}</option>)}
              </select>
              {error('onTrue')}
            </div>
            <div className="provisioning__field">
              <label htmlFor={id('onFalse')}>When false</label>
              <select value={draft.onFalse} {...a11y('onFalse', true)} onChange={(e) => update({ onFalse: e.target.value })}>
                {ON_FALSE_ACTIONS.map((s) => <option key={s} value={s}>{onFalseLabel(s)}</option>)}
              </select>
              {error('onFalse')}
            </div>
            <div className="provisioning__field">
              <label htmlFor={id('onUnknown')}>When evidence is unknown</label>
              <select value={draft.onUnknown} {...a11y('onUnknown', true)} onChange={(e) => update({ onUnknown: e.target.value })}>
                {ON_UNKNOWN_ACTIONS.map((s) => <option key={s} value={s}>{onUnknownLabel(s)}</option>)}
              </select>
              {error('onUnknown')}
            </div>
          </div>
          <p className="provisioning__hint">Severity is the operational impact. How confident an alert is comes from its evidence, not from this setting.</p>
        </fieldset>

        <fieldset>
          <legend>Evaluation</legend>
          <div className="provisioning__inline-fields">
            <div className="provisioning__field">
              <label htmlFor={id('cadenceMode')}>Evaluate</label>
              <select value={draft.cadenceMode} {...a11y('cadenceMode', true)} onChange={(e) => update({ cadenceMode: e.target.value, intervalSeconds: e.target.value === 'ON_EVIDENCE' ? '' : draft.intervalSeconds || '60' })}>
                {CADENCE_MODES.map((m) => <option key={m} value={m}>{cadenceModeLabel(m)}</option>)}
              </select>
              {error('cadenceMode')}
            </div>
            {draft.cadenceMode === 'FIXED_INTERVAL' ? (
              <div className="provisioning__field">
                <label htmlFor={id('intervalSeconds')}>Interval, seconds (required)</label>
                <input type="text" inputMode="numeric" value={draft.intervalSeconds} {...a11y('intervalSeconds', true)} onChange={(e) => update({ intervalSeconds: e.target.value })} />
                {error('intervalSeconds')}
              </div>
            ) : null}
            <div className="provisioning__field">
              <label htmlFor={id('maxStalenessSeconds')}>Maximum evidence age, seconds (required)</label>
              <input type="text" inputMode="numeric" value={draft.maxStalenessSeconds} {...a11y('maxStalenessSeconds', true)} onChange={(e) => update({ maxStalenessSeconds: e.target.value })} />
              {error('maxStalenessSeconds')}
            </div>
          </div>
        </fieldset>

        <details className="alert-policy__advanced" open={draft.recoveryConditionJson.trim().length > 0 || Boolean(issues.recoveryConditionJson)}>
          <summary>Recovery condition (optional, advanced)</summary>
          <div className="provisioning__field">
            <label htmlFor={id('recoveryConditionJson')}>Recovery condition JSON</label>
            <textarea rows={6} value={draft.recoveryConditionJson} spellCheck={false} className="alert-policy__json" {...a11y('recoveryConditionJson', false, true)} onChange={(e) => update({ recoveryConditionJson: e.target.value })} />
            {hint('recoveryConditionJson', 'Leave empty to use the severity outcome settings above. Uses the same condition format as the advanced condition.')}
            {error('recoveryConditionJson')}
          </div>
        </details>

        <div className="provisioning__actions">
          <button type="submit" className="button button--primary" disabled={busy}>
            {busy ? 'Saving…' : mode.kind === 'create' ? 'Create draft policy' : 'Create new version'}
          </button>
          <button type="button" className="button button--secondary" onClick={onCancel}>Cancel</button>
        </div>
      </form>
    </section>
  );
};
