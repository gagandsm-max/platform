import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import {
  advanceAlertPolicy,
  evaluateAlertPolicy,
  getAlertPolicy,
  getAlertPolicyVersion,
  listAlertPolicyVersions,
  validateAlertPolicyVersion,
  type AlertPolicyDefinition,
  type AlertPolicySummary,
  type AlertPolicyVersion,
  type ThresholdExpr,
} from '../../platform/alert-policy-client';
import {
  ACTIVE_NEW_VERSION_BLOCKED,
  LIFECYCLE_NEW_VERSION_BLOCKED,
  REASON_MAX,
  TIME_BASED_CAVEAT,
  usesTimeBasedCondition,
  cadenceSummary,
  conditionChildren,
  conditionKindLabel,
  conditionLine,
  draftFromDefinition,
  evidenceGate,
  lifecycleLabel,
  lifecycleSteps,
  onFalseLabel,
  onUnknownLabel,
  policyFailure,
  scopeSummary,
  severityLabel,
  transitionIssues,
  transitionOptions,
  versionIssueList,
  type TransitionDraft,
  type TransitionOption,
} from '../../platform/alert-policy-vm';
import { technicalSummary } from '../../platform/provisioning-vm';
import { PageState } from '../PageState';
import { OutcomeNotice, TechnicalDetails } from '../provisioning/ProvisioningStatus';
import { AlertPolicyForm, type PolicyFormMode } from './AlertPolicyForm';

interface AlertPolicyDetailProps {
  session: CoreApiSession;
  tenantId: string;
  policyId: string;
  /** Lets the list refresh its row after a change here. */
  onPolicyChanged: (policy: AlertPolicySummary) => void;
  onClose: () => void;
  /** False when another outcome (such as "created") already holds focus. */
  focusOnLoad?: boolean;
}

type Load<T> = { loading: boolean; failure: CoreFailure | null; value: T | null };
type Outcome = { tone: 'success' | 'error'; title?: string; message: string; technical: string | null; issues?: readonly { path: string; message: string }[] };
type Confirm =
  | { kind: 'transition'; option: TransitionOption }
  | { kind: 'evaluate'; definition: AlertPolicyDefinition | null };

const EMPTY_TRANSITION: TransitionDraft = { evidenceRef: '', reason: '', acknowledged: false };
const when = (iso: string | null) => (iso ? iso.replace('T', ' ').replace(/\.\d+Z$|Z$/, ' UTC') : 'Not recorded');

const ConditionTree: React.FC<{ node: ThresholdExpr }> = ({ node }) => {
  const children = conditionChildren(node);
  return (
    <li>
      <span className="alert-policy__condition-kind">{conditionKindLabel(String(node.kind ?? ''))}:</span> {conditionLine(node)}
      {node.expr_id ? <span className="alert-policy__ref"> (ID {String(node.expr_id)})</span> : null}
      {children.length > 0 ? <ul>{children.map((c, i) => <ConditionTree key={i} node={c} />)}</ul> : null}
    </li>
  );
};

export const AlertPolicyDetail: React.FC<AlertPolicyDetailProps> = ({ session, tenantId, policyId, onPolicyChanged, onClose, focusOnLoad = true }) => {
  const [reloadKey, setReloadKey] = useState(0);
  const [policy, setPolicy] = useState<Load<AlertPolicySummary>>({ loading: true, failure: null, value: null });
  const [versions, setVersions] = useState<Load<readonly AlertPolicyVersion[]>>({ loading: true, failure: null, value: null });
  const [viewVersionNo, setViewVersionNo] = useState<number | null>(null);
  const [versionDetail, setVersionDetail] = useState<Load<AlertPolicyVersion>>({ loading: false, failure: null, value: null });
  const [confirm, setConfirm] = useState<Confirm | null>(null);
  const [transition, setTransition] = useState<TransitionDraft>(EMPTY_TRANSITION);
  const [issues, setIssues] = useState<ReturnType<typeof transitionIssues>>({});
  const [formMode, setFormMode] = useState<PolicyFormMode | null>(null);
  const [busy, setBusy] = useState(false);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);
  const headingRef = useRef<HTMLHeadingElement>(null);
  const confirmHeadingRef = useRef<HTMLHeadingElement>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const versionHeadingRef = useRef<HTMLHeadingElement>(null);
  const confirmRef = useRef<HTMLElement>(null);
  const returnFocus = useRef<HTMLElement | null>(null);

  const loaded = policy.value !== null;
  useEffect(() => {
    if (focusOnLoad && loaded) headingRef.current?.focus();
  }, [focusOnLoad, loaded]);

  useEffect(() => {
    const controller = new AbortController();
    setPolicy((c) => ({ ...c, loading: true, failure: null }));
    setVersions((c) => ({ ...c, loading: true, failure: null }));
    getAlertPolicy(session, tenantId, policyId, controller.signal).then((r) => {
      if (controller.signal.aborted) return;
      setPolicy(r.kind === 'ok' ? { loading: false, failure: null, value: r.policy } : { loading: false, failure: r, value: null });
      if (r.kind === 'ok') onPolicyChanged(r.policy);
    });
    listAlertPolicyVersions(session, tenantId, policyId, controller.signal).then((r) => {
      if (controller.signal.aborted) return;
      setVersions(r.kind === 'ok' ? { loading: false, failure: null, value: r.versions } : { loading: false, failure: r, value: null });
    });
    return () => controller.abort();
    // onPolicyChanged is deliberately not a dependency: re-reading on its identity would loop.
  }, [session, tenantId, policyId, reloadKey]);

  useEffect(() => {
    if (viewVersionNo === null) {
      setVersionDetail({ loading: false, failure: null, value: null });
      return undefined;
    }
    const controller = new AbortController();
    setVersionDetail({ loading: true, failure: null, value: null });
    getAlertPolicyVersion(session, tenantId, policyId, viewVersionNo, controller.signal).then((r) => {
      if (controller.signal.aborted) return;
      setVersionDetail(r.kind === 'ok' ? { loading: false, failure: null, value: r.version } : { loading: false, failure: r, value: null });
      if (r.kind === 'ok') versionHeadingRef.current?.focus();
    });
    return () => controller.abort();
  }, [session, tenantId, policyId, viewVersionNo, reloadKey]);

  useEffect(() => {
    if (confirm) confirmHeadingRef.current?.focus();
  }, [confirm]);

  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  const reload = () => setReloadKey((k) => k + 1);
  const finish = (next: Outcome) => {
    setOutcome(next);
    setFocusOutcome((n) => n + 1);
  };
  const failed = (failure: CoreFailure, action: Parameters<typeof policyFailure>[1]) => {
    const copy = policyFailure(failure, action);
    finish({
      tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(failure),
      issues: failure.kind === 'validation' && action === 'validate' ? versionIssueList(failure.fieldErrors) : undefined,
    });
    if (failure.kind === 'stale' || copy.action === 'reload') reload();
  };

  const openConfirm = (next: Confirm, trigger: HTMLElement) => {
    returnFocus.current = trigger;
    setOutcome(null);
    setFormMode(null);
    setTransition(EMPTY_TRANSITION);
    setIssues({});
    setConfirm(next);
  };
  const closeConfirm = () => {
    setConfirm(null);
    setIssues({});
    returnFocus.current?.focus();
  };

  const current = policy.value;
  const currentVersion = current && versions.value
    ? versions.value.find((v) => v.versionNo === current.currentVersionNo) ?? null
    : null;

  /** Prefer an already-loaded version-detail body; else list definition; else GET …/versions/{current}. */
  const resolveCurrentDefinition = async (): Promise<AlertPolicyDefinition | null | 'failed'> => {
    if (!current) return null;
    if (versionDetail.value?.versionNo === current.currentVersionNo && versionDetail.value.definition) {
      return versionDetail.value.definition;
    }
    if (currentVersion?.definition) return currentVersion.definition;
    const versionNo = current.currentVersionNo;
    if (versionNo == null) return null;
    const result = await getAlertPolicyVersion(session, tenantId, policyId, versionNo);
    if (result.kind !== 'ok') {
      failed(result, 'read');
      return 'failed';
    }
    return result.version.definition;
  };

  const openEvaluateConfirm = async (trigger: HTMLElement) => {
    if (busy) return;
    setBusy(true);
    const definition = await resolveCurrentDefinition();
    setBusy(false);
    if (definition === 'failed') return;
    openConfirm({ kind: 'evaluate', definition }, trigger);
  };

  const submitTransition = async (option: TransitionOption) => {
    if (!current || busy) return;
    const gate = evidenceGate(option, currentVersion);
    const found = transitionIssues(option, transition, gate);
    if (Object.keys(found).length > 0) {
      setIssues(found);
      setTimeout(() => {
        const first = confirmRef.current?.querySelector<HTMLElement>('[aria-invalid="true"]');
        (first ?? confirmRef.current?.querySelector<HTMLElement>('[data-gate-issue]') ?? confirmHeadingRef.current)?.focus();
      }, 0);
      return;
    }
    const versionNo = current.currentVersionNo ?? 1;
    setBusy(true);
    const result = await advanceAlertPolicy(session, tenantId, current.policyId, {
      versionNo,
      toState: option.toState,
      evidenceRef: option.evidenceInput ? transition.evidenceRef : null,
      expectedVersion: current.version,
    });
    setBusy(false);
    setConfirm(null);
    if (result.kind !== 'advanced') {
      failed(result, 'advance');
      return;
    }
    const reason = transition.reason.trim();
    const message = option.toState === 'ACTIVE'
      ? `The policy is active and can now raise, update and resolve customer alerts. Version ${versionNo} was activated.`
      : option.toState === 'RETIRED'
        ? 'The policy is retired and no longer used.'
        : option.toState === 'BACKTEST'
          ? `Backtest evidence was recorded on version ${versionNo}. The policy is in backtest and does not raise customer alerts.`
          : `Shadow-run evidence was recorded on version ${versionNo}. The policy is in shadow and does not raise customer alerts.`;
    finish({
      tone: 'success',
      title: `Now in ${lifecycleLabel(result.policy.lifecycleState)}`,
      message: reason ? `${message} Your reason (not stored by this Core version; copy it to your change record): “${reason}”` : message,
      technical: `policy ${result.policy.policyId} · stage ${result.policy.lifecycleState} · version ${versionNo} · revision ${result.policy.version}`,
    });
    setTransition(EMPTY_TRANSITION);
    onPolicyChanged(result.policy);
    reload();
  };

  const submitEvaluate = async () => {
    if (!current || busy) return;
    const loadedDefinition = confirm?.kind === 'evaluate' ? confirm.definition : null;
    setBusy(true);
    const result = await evaluateAlertPolicy(session, tenantId, current.policyId);
    setBusy(false);
    setConfirm(null);
    if (result.kind !== 'evaluated') {
      failed(result, 'evaluate');
      return;
    }
    const r = result.result;
    const listDef = versions.value?.find((v) => v.versionNo === r.versionNo)?.definition ?? null;
    const caveatRoot = loadedDefinition?.root_condition ?? listDef?.root_condition;
    const caveat = usesTimeBasedCondition(caveatRoot) ? ` ${TIME_BASED_CAVEAT}` : '';
    finish({
      tone: 'success',
      title: 'Evaluation finished',
      message: (r.evaluatedEntities === 0
        ? `Version ${r.versionNo} found no entities in its scope to evaluate. No alerts were changed.`
        : `Version ${r.versionNo} evaluated ${r.evaluatedEntities} ${r.evaluatedEntities === 1 ? 'entity' : 'entities'}: ${r.alertsCreated} alerts raised, ${r.alertsUpdated} updated, ${r.alertsResolved} resolved.`) + caveat,
      technical: r.alertIds.length > 0 ? `alerts ${r.alertIds.join(', ')}` : `policy ${r.policyId} · no alert IDs returned`,
    });
  };

  const validateVersion = async (versionNo: number) => {
    if (busy) return;
    setBusy(true);
    setOutcome(null);
    const result = await validateAlertPolicyVersion(session, tenantId, policyId, versionNo);
    setBusy(false);
    if (result.kind === 'validated') {
      finish(result.result.ok
        ? { tone: 'success', title: 'Version is valid', message: `Version ${versionNo} passed the Core's policy validation.`, technical: `policy ${result.result.policyId} · version ${result.result.versionNo}` }
        : { tone: 'error', title: 'This version is not valid', message: `Version ${versionNo} did not pass the Core's policy validation.`, technical: null });
    } else {
      failed(result, 'validate');
    }
  };

  if (policy.loading && !policy.value) {
    return (
      <section className="provisioning__column" aria-labelledby="alert-policy-detail-heading" aria-busy="true">
        <h2 id="alert-policy-detail-heading" ref={headingRef} tabIndex={-1}>Loading policy</h2>
        <PageState kind="loading" title="Loading policy" message="Reading this policy and its versions." />
      </section>
    );
  }
  if (!current) {
    const copy = policy.failure ? policyFailure(policy.failure, 'read') : null;
    return (
      <section className="provisioning__column" aria-labelledby="alert-policy-detail-heading">
        <h2 id="alert-policy-detail-heading" ref={headingRef} tabIndex={-1}>Policy unavailable</h2>
        <PageState kind={copy?.state ?? 'error'} title={copy?.title ?? 'Policy unavailable'} message={copy?.message ?? ''}
          actionLabel={copy?.action === 'retry' ? 'Try again' : undefined} onAction={copy?.action === 'retry' ? reload : undefined} />
        <TechnicalDetails summary={technicalSummary(policy.failure)} />
        <button type="button" className="button button--secondary" onClick={onClose}>Close</button>
      </section>
    );
  }

  const steps = lifecycleSteps(current.lifecycleState);
  const options = transitionOptions(current.lifecycleState);
  const shownVersion = versionDetail.value;
  const confirmOption = confirm?.kind === 'transition' ? confirm.option : null;
  const gate = confirmOption ? evidenceGate(confirmOption, currentVersion) : null;
  const tA11y = (field: 'evidenceRef' | 'reason' | 'acknowledged') => ({
    id: `alert-policy-transition-${field}`,
    'aria-invalid': issues[field] ? true : undefined,
    'aria-describedby': issues[field] ? `alert-policy-transition-${field}-error` : undefined,
  } as const);
  const tError = (field: 'evidenceRef' | 'reason' | 'acknowledged') => (issues[field]
    ? <span id={`alert-policy-transition-${field}-error`} className="provisioning__field-error">{issues[field]}</span> : null);

  return (
    <section className="provisioning__column alert-policy__detail" aria-labelledby="alert-policy-detail-heading" data-policy-id={current.policyId}
      data-lifecycle={current.lifecycleState}>
      <div className="alert-policy__detail-head">
        <h2 id="alert-policy-detail-heading" ref={headingRef} tabIndex={-1}>{current.name}</h2>
        <button type="button" className="button button--secondary" onClick={onClose}>Close<span className="sr-only"> policy details</span></button>
      </div>

      {outcome ? (
        <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message} technical={outcome.technical} testId="alert-policy-outcome" />
      ) : null}
      {outcome?.issues && outcome.issues.length > 0 ? (
        <ul className="alert-policy__issue-list" aria-label="Validation problems" data-testid="alert-policy-validation-issues">
          {outcome.issues.map((i) => <li key={i.path}><code>{i.path}</code>: {i.message}</li>)}
        </ul>
      ) : null}

      <ol className="alert-policy__stepper" aria-label="Lifecycle stage" data-retired={current.lifecycleState === 'RETIRED' ? 'true' : undefined}>
        {steps.map((step, index) => (
          <li key={step.state} data-status={step.status} data-state={step.state} aria-current={step.status === 'current' ? 'step' : undefined}>
            <span className="alert-policy__step-marker" aria-hidden="true">{step.status === 'complete' ? '✓' : index + 1}</span>
            <span>{step.label}</span>
            <span className="sr-only">{step.status === 'complete' ? ' (completed)' : step.status === 'current' ? ' (current stage)' : ' (not reached)'}</span>
          </li>
        ))}
      </ol>
      {current.lifecycleState === 'RETIRED' ? (
        <p className="provisioning__note" data-testid="alert-policy-retired">This policy is retired. It no longer raises alerts and cannot be moved to another stage.</p>
      ) : null}

      <dl className="provisioning__facts">
        <div><dt>Stage</dt><dd data-lifecycle={current.lifecycleState}>{lifecycleLabel(current.lifecycleState)}</dd></div>
        <div><dt>Current version</dt><dd>{current.currentVersionNo ?? 'Not reported'}</dd></div>
        <div><dt>Evidence class</dt><dd>{current.evidenceClass ?? 'Not reported'}</dd></div>
        <div><dt>Updated</dt><dd>{when(current.updatedAt)}</dd></div>
        <div><dt>Backtest evidence</dt><dd>{currentVersion?.backtestRef ?? (versions.loading ? 'Loading…' : 'Not recorded')}</dd></div>
        <div><dt>Shadow evidence</dt><dd>{currentVersion?.shadowRef ?? (versions.loading ? 'Loading…' : 'Not recorded')}</dd></div>
      </dl>
      <TechnicalDetails summary={`policy ${current.policyId} · stage ${current.lifecycleState} · revision ${current.version}`} />

      {options.length > 0 || current.lifecycleState === 'ACTIVE' ? (
        <div className="alert-policy__actions" role="group" aria-label="Lifecycle actions">
          {options.map((option) => (
            <button key={option.kind} type="button" className={option.kind === 'retire' ? 'button button--secondary' : 'button button--primary'}
              disabled={busy || versions.loading} onClick={(event) => openConfirm({ kind: 'transition', option }, event.currentTarget)}>
              {option.label}
            </button>
          ))}
          {current.lifecycleState === 'ACTIVE' ? (
            <button type="button" className="button button--secondary" disabled={busy} onClick={(event) => { void openEvaluateConfirm(event.currentTarget); }}>
              Run evaluation now
            </button>
          ) : null}
        </div>
      ) : null}

      {confirmOption && gate ? (
        <section ref={confirmRef} className={`provisioning__panel${confirmOption.confirm ? ' provisioning__panel--warning' : ''}`} role="region"
          aria-labelledby="alert-policy-confirm-heading" aria-describedby="alert-policy-confirm-message" data-testid="alert-policy-transition"
          data-to-state={confirmOption.toState} onKeyDown={(event) => { if (event.key === 'Escape') closeConfirm(); }}>
          <h3 id="alert-policy-confirm-heading" ref={confirmHeadingRef} tabIndex={-1}>
            {confirmOption.toState === 'ACTIVE' ? `Activate “${current.name}”?` : confirmOption.toState === 'RETIRED' ? `Retire “${current.name}”?` : `${confirmOption.label}: “${current.name}”`}
          </h3>
          <p id="alert-policy-confirm-message">{confirmOption.description}</p>
          <p className="provisioning__hint">Applies to version {current.currentVersionNo ?? 1} (the current version).</p>
          {confirmOption.toState === 'SHADOW' || confirmOption.toState === 'ACTIVE' ? (
            <ul className="alert-policy__checklist" aria-label="Recorded evidence on this version" data-testid="alert-policy-evidence-checklist">
              <li data-met={gate.backtestRef ? 'true' : 'false'}>
                <span aria-hidden="true">{gate.backtestRef ? '✓' : '✗'}</span> Backtest evidence: {gate.backtestRef ?? 'Not recorded'}
              </li>
              {confirmOption.toState === 'ACTIVE' ? (
                <li data-met={gate.shadowRef ? 'true' : 'false'}>
                  <span aria-hidden="true">{gate.shadowRef ? '✓' : '✗'}</span> Shadow evidence: {gate.shadowRef ?? 'Not recorded'}
                </li>
              ) : null}
            </ul>
          ) : null}
          {!gate.satisfied ? (
            <p className="provisioning__field-error" tabIndex={-1} data-gate-issue="true" data-testid="alert-policy-gate-issue">
              {issues.gate ?? transitionIssues(confirmOption, transition, gate).gate}{' '}
              {confirmOption.toState === 'ACTIVE'
                ? 'Activation is refused until both are recorded on this version. The Core records backtest evidence only while a policy is in Draft or Backtest.'
                : 'Shadow cannot start until backtest evidence is recorded on this version.'}
            </p>
          ) : null}
          {confirmOption.evidenceInput ? (
            <div className="provisioning__field">
              <label htmlFor="alert-policy-transition-evidenceRef">
                {confirmOption.evidenceInput === 'backtest' ? 'Backtest evidence reference (required)' : 'Shadow-run evidence reference (required)'}
              </label>
              <input type="text" value={transition.evidenceRef} spellCheck={false} aria-required="true" {...tA11y('evidenceRef')}
                onChange={(e) => setTransition((t) => ({ ...t, evidenceRef: e.target.value }))} />
              {tError('evidenceRef')}
            </div>
          ) : null}
          {confirmOption.confirm ? (
            <>
              <div className="provisioning__field">
                <label htmlFor="alert-policy-transition-reason">Reason (required)</label>
                <textarea rows={2} value={transition.reason} maxLength={REASON_MAX} aria-required="true" {...tA11y('reason')}
                  aria-describedby={[issues.reason ? 'alert-policy-transition-reason-error' : null, 'alert-policy-transition-reason-hint'].filter(Boolean).join(' ')}
                  onChange={(e) => setTransition((t) => ({ ...t, reason: e.target.value }))} />
                <span id="alert-policy-transition-reason-hint" className="provisioning__hint">
                  This Core version does not store a lifecycle reason. It is shown in the result so you can copy it to your change record.
                </span>
                {tError('reason')}
              </div>
              <div className="provisioning__choice">
                <input type="checkbox" checked={transition.acknowledged} aria-required="true" {...tA11y('acknowledged')}
                  onChange={(e) => setTransition((t) => ({ ...t, acknowledged: e.target.checked }))} />
                <label htmlFor="alert-policy-transition-acknowledged">
                  {confirmOption.toState === 'ACTIVE' ? 'I understand this policy will start raising customer alerts.' : 'I understand this policy will be retired.'}
                </label>
              </div>
              {tError('acknowledged')}
            </>
          ) : null}
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" disabled={busy} onClick={() => submitTransition(confirmOption)}>
              {busy ? 'Applying…' : confirmOption.toState === 'ACTIVE' ? 'Activate policy' : confirmOption.toState === 'RETIRED' ? 'Retire policy'
                : confirmOption.toState === 'BACKTEST' ? 'Record backtest' : 'Move to shadow'}
            </button>
            <button type="button" className="button button--secondary" onClick={closeConfirm}>Cancel</button>
          </div>
        </section>
      ) : null}

      {confirm?.kind === 'evaluate' ? (
        <section ref={confirmRef} className="provisioning__panel provisioning__panel--warning" role="region" aria-labelledby="alert-policy-confirm-heading"
          aria-describedby="alert-policy-confirm-message" data-testid="alert-policy-evaluate-confirm" onKeyDown={(event) => { if (event.key === 'Escape') closeConfirm(); }}>
          <h3 id="alert-policy-confirm-heading" ref={confirmHeadingRef} tabIndex={-1}>Evaluate “{current.name}” now?</h3>
          <p id="alert-policy-confirm-message">
            This is not a preview. The Core evaluates version {current.currentVersionNo ?? 1} against current evidence for its whole scope and raises, updates or
            resolves customer alerts as a result. Maintenance windows, mutes and suppression rules still apply.
          </p>
          {usesTimeBasedCondition(confirm.definition?.root_condition)
            ? <p className="provisioning__note" data-testid="alert-policy-time-based-caveat">{TIME_BASED_CAVEAT}</p> : null}
          <div className="provisioning__actions">
            <button type="button" className="button button--primary" disabled={busy} onClick={submitEvaluate}>{busy ? 'Evaluating…' : 'Evaluate and update alerts'}</button>
            <button type="button" className="button button--secondary" onClick={closeConfirm}>Cancel</button>
          </div>
        </section>
      ) : null}

      {formMode ? (
        <AlertPolicyForm
          session={session}
          tenantId={tenantId}
          mode={formMode.kind === 'version' ? { ...formMode, policy: current } : formMode}
          onCreated={() => undefined}
          onVersionCreated={(version) => {
            setFormMode(null);
            finish({
              tone: 'success', title: `Version ${version.versionNo} created`,
              message: `Version ${version.versionNo} is now the current version, in ${lifecycleLabel(current.lifecycleState)}. It has no backtest or shadow evidence recorded yet.`,
              technical: `policy ${version.policyId} · version ${version.versionNo} · stage at creation ${version.stateAtCreation}`,
            });
            reload();
          }}
          onStale={reload}
          onCancel={() => { setFormMode(null); returnFocus.current?.focus(); }}
        />
      ) : null}

      <section aria-labelledby="alert-policy-versions-heading">
        <h3 id="alert-policy-versions-heading">Versions</h3>
        {versions.loading && !versions.value ? <PageState kind="loading" title="Loading versions" message="Reading the immutable versions of this policy." /> : null}
        {versions.failure ? (
          <div className="provisioning__read-failure">
            <PageState kind={policyFailure(versions.failure, 'read').state} title="Versions could not be loaded" message={policyFailure(versions.failure, 'read').message}
              actionLabel="Try again" onAction={reload} />
            <TechnicalDetails summary={technicalSummary(versions.failure)} />
          </div>
        ) : null}
        {versions.value ? (
          <div className="provisioning__table-scroll" role="region" aria-label="Policy versions table" tabIndex={0}>
            <table className="provisioning__table">
              <caption className="sr-only">Immutable versions of {current.name}</caption>
              <thead><tr><th scope="col">Version</th><th scope="col">Created in stage</th><th scope="col">Created</th><th scope="col">Backtest evidence</th><th scope="col">Shadow evidence</th><th scope="col">Activated</th><th scope="col">Actions</th></tr></thead>
              <tbody>
                {versions.value.map((v) => (
                  <tr key={v.versionNo} data-version-no={v.versionNo}>
                    <td>{v.versionNo}{v.versionNo === current.currentVersionNo ? ' (current)' : ''}</td>
                    <td>{lifecycleLabel(v.stateAtCreation)}</td>
                    <td>{when(v.createdAt)}</td>
                    <td>{v.backtestRef ?? 'Not recorded'}</td>
                    <td>{v.shadowRef ?? 'Not recorded'}</td>
                    <td>{v.activatedAt ? `${when(v.activatedAt)}${v.activatedBy ? ` by ${v.activatedBy}` : ''}` : 'Not activated'}</td>
                    <td>
                      <button type="button" aria-current={viewVersionNo === v.versionNo ? 'true' : undefined} className="provisioning__row-link alert-policy__row-link"
                        onClick={(event) => { returnFocus.current = event.currentTarget; setOutcome(null); setViewVersionNo(v.versionNo); }}>
                        View<span className="sr-only"> version {v.versionNo}</span>
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : null}
      </section>

      {viewVersionNo !== null ? (
        <section className="provisioning__panel" aria-labelledby="alert-policy-version-heading" data-testid="alert-policy-version-detail">
          <h3 id="alert-policy-version-heading" ref={versionHeadingRef} tabIndex={-1}>Version {viewVersionNo}</h3>
          {versionDetail.loading ? <PageState kind="loading" title="Loading version" message="Reading this immutable version." /> : null}
          {versionDetail.failure ? (
            <div className="provisioning__read-failure">
              <PageState kind={policyFailure(versionDetail.failure, 'read').state} title="Version could not be loaded" message={policyFailure(versionDetail.failure, 'read').message} />
              <TechnicalDetails summary={technicalSummary(versionDetail.failure)} />
            </div>
          ) : null}
          {shownVersion ? (
            <>
              <dl className="provisioning__facts">
                <div><dt>Created in stage</dt><dd>{lifecycleLabel(shownVersion.stateAtCreation)}</dd></div>
                <div><dt>Created</dt><dd>{when(shownVersion.createdAt)}</dd></div>
                <div><dt>Evidence contract</dt><dd>{shownVersion.evidenceContractRef ?? 'Not reported'}</dd></div>
                <div><dt>Backtest evidence</dt><dd>{shownVersion.backtestRef ?? 'Not recorded'}</dd></div>
                <div><dt>Shadow evidence</dt><dd>{shownVersion.shadowRef ?? 'Not recorded'}</dd></div>
                <div><dt>Activated</dt><dd>{shownVersion.activatedAt ? `${when(shownVersion.activatedAt)}${shownVersion.activatedBy ? ` by ${shownVersion.activatedBy}` : ''}` : 'Not activated'}</dd></div>
              </dl>
              {shownVersion.definition ? (
                <div className="alert-policy__definition" data-testid="alert-policy-definition">
                  <dl className="provisioning__facts">
                    <div><dt>Scope</dt><dd>{scopeSummary(shownVersion.definition.subject_selector)}</dd></div>
                    <div><dt>Evidence class</dt><dd>{shownVersion.definition.evidence_class}</dd></div>
                    <div><dt>Severity when true</dt><dd>{severityLabel(shownVersion.definition.severity_mapping.on_true)}</dd></div>
                    <div><dt>When false</dt><dd>{onFalseLabel(shownVersion.definition.severity_mapping.on_false)}</dd></div>
                    <div><dt>When evidence is unknown</dt><dd>{onUnknownLabel(shownVersion.definition.severity_mapping.on_unknown)}</dd></div>
                    <div><dt>Evaluation</dt><dd>{cadenceSummary(shownVersion.definition.evaluation_cadence)}</dd></div>
                  </dl>
                  <h4>Condition</h4>
                  <ul className="alert-policy__condition"><ConditionTree node={shownVersion.definition.root_condition} /></ul>
                  {shownVersion.definition.recovery_condition ? (
                    <>
                      <h4>Recovery condition</h4>
                      <ul className="alert-policy__condition"><ConditionTree node={shownVersion.definition.recovery_condition} /></ul>
                    </>
                  ) : null}
                  <details className="technical-details">
                    <summary>Definition as stored</summary>
                    <pre className="alert-policy__json-view">{JSON.stringify(shownVersion.definition, null, 2)}</pre>
                  </details>
                </div>
              ) : <p className="provisioning__hint">The Core returned this version without a definition.</p>}
              <div className="provisioning__actions">
                <button type="button" className="button button--secondary" disabled={busy} onClick={() => validateVersion(shownVersion.versionNo)}>
                  {busy ? 'Validating…' : `Validate version ${shownVersion.versionNo}`}
                </button>
                {shownVersion.definition && current.lifecycleState === 'ACTIVE' ? (
                  <p className="provisioning__note" data-testid="alert-policy-active-version-blocked">{ACTIVE_NEW_VERSION_BLOCKED}</p>
                ) : null}
                {shownVersion.definition && (current.lifecycleState === 'BACKTEST' || current.lifecycleState === 'SHADOW') ? (
                  <p className="provisioning__note" data-testid="alert-policy-lifecycle-version-blocked">{LIFECYCLE_NEW_VERSION_BLOCKED}</p>
                ) : null}
                {shownVersion.definition && current.lifecycleState === 'DRAFT' ? (
                  <button type="button" className="button button--secondary" onClick={(event) => {
                    returnFocus.current = event.currentTarget;
                    setConfirm(null);
                    setOutcome(null);
                    setFormMode({ kind: 'version', policy: current, fromVersionNo: shownVersion.versionNo, draft: draftFromDefinition(shownVersion.definition!) });
                  }}>
                    Create next version from this
                  </button>
                ) : null}
              </div>
            </>
          ) : null}
        </section>
      ) : null}
    </section>
  );
};
