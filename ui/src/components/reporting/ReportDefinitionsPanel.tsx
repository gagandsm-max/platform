import React, { useEffect, useRef, useState } from 'react';
import type { CoreApiSession, CoreFailure } from '../../platform/core-api-http';
import { readDataState, technicalSummary } from '../../platform/provisioning-vm';
import { listSites, type SiteRecord } from '../../platform/sites-client';
import {
  REPORT_FORMATS,
  REPORT_TYPES,
  createReportDefinition,
  isCoreFailure,
  updateReportDefinition,
  type ReportDefinitionPatch,
  type ReportDefinitionRecord,
} from '../../platform/reporting-client';
import {
  EMPTY_DEFINITION_DRAFT,
  REPORT_DOMAIN_LABELS,
  REPORT_FORMAT_LABELS,
  REPORT_TYPE_DESCRIPTIONS,
  REPORT_TYPE_LABELS,
  definitionDraftScope,
  definitionFieldIssues,
  definitionInputFromDraft,
  formatTimestamp,
  reportTypeLabel,
  reportingFailure,
  type DefinitionField,
  type DefinitionFormDraft,
} from '../../platform/reporting-vm';
import { OutcomeNotice, ReadStatus } from '../provisioning/ProvisioningStatus';
import { fieldWiring, focusFirstInvalid } from './reporting-form';
import type { DefinitionsState } from './ReportingWorkflow';

type FormMode = { kind: 'create' } | { kind: 'edit'; def: ReportDefinitionRecord };
type Outcome = { tone: 'success' | 'error'; title?: string; message: string; technical: string | null };

const scopeSummary = (def: ReportDefinitionRecord): string => {
  const parts: string[] = [];
  parts.push(def.scope.domain ? REPORT_DOMAIN_LABELS[def.scope.domain] ?? def.scope.domain : 'All domains');
  if (def.scope.siteId) parts.push('one site');
  if (def.scope.groupId) parts.push('one group');
  return parts.join(', ');
};

const draftFrom = (def: ReportDefinitionRecord): DefinitionFormDraft => ({
  name: def.name,
  type: def.type,
  format: def.format,
  domain: def.scope.domain ?? '',
  siteId: def.scope.siteId ?? '',
  groupId: def.scope.groupId ?? '',
});

function patchFrom(def: ReportDefinitionRecord, draft: DefinitionFormDraft): ReportDefinitionPatch {
  const patch: { name?: string; format?: string; scope?: ReturnType<typeof definitionDraftScope> } = {};
  if (draft.name.trim() !== def.name) patch.name = draft.name.trim();
  if (draft.format !== def.format) patch.format = draft.format;
  const scope = definitionDraftScope(draft);
  if (scope.domain !== def.scope.domain || scope.siteId !== def.scope.siteId || scope.groupId !== def.scope.groupId) patch.scope = scope;
  return patch;
}

interface ReportDefinitionsPanelProps {
  session: CoreApiSession;
  tenantId: string;
  defs: DefinitionsState;
  page: number;
  onPage: (page: number) => void;
  onReload: () => void;
  onRunNow: (definitionId: string) => void;
}

export const ReportDefinitionsPanel: React.FC<ReportDefinitionsPanelProps> = ({ session, tenantId, defs, page, onPage, onReload, onRunNow }) => {
  const [mode, setMode] = useState<FormMode | null>(null);
  const [draft, setDraft] = useState<DefinitionFormDraft>(EMPTY_DEFINITION_DRAFT);
  const [issues, setIssues] = useState<Partial<Record<DefinitionField, string>>>({});
  const [busy, setBusy] = useState(false);
  const [sites, setSites] = useState<{ loading: boolean; failure: CoreFailure | null; items: readonly SiteRecord[] | null }>(
    { loading: false, failure: null, items: null },
  );
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const [focusOutcome, setFocusOutcome] = useState(0);
  const returnFocus = useRef<HTMLElement | null>(null);
  const formHeadingRef = useRef<HTMLHeadingElement>(null);
  const outcomeRef = useRef<HTMLDivElement>(null);
  const formRef = useRef<HTMLFormElement>(null);

  useEffect(() => {
    if (mode) formHeadingRef.current?.focus();
  }, [mode]);
  useEffect(() => {
    if (!mode) {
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
  }, [session, tenantId, mode]);
  useEffect(() => {
    if (focusOutcome > 0) outcomeRef.current?.focus();
  }, [focusOutcome]);

  const openForm = (next: FormMode, trigger: HTMLElement) => {
    returnFocus.current = trigger;
    setOutcome(null);
    setIssues({});
    setDraft(next.kind === 'edit' ? draftFrom(next.def) : EMPTY_DEFINITION_DRAFT);
    setMode(next);
  };
  const closeForm = () => {
    setMode(null);
    setIssues({});
    returnFocus.current?.focus();
  };
  const update = (patch: Partial<DefinitionFormDraft>) => {
    setDraft((current) => ({ ...current, ...patch }));
    setIssues({});
  };
  const finish = (next: Outcome, keepForm: boolean) => {
    setOutcome(next);
    if (!keepForm) setMode(null);
    setFocusOutcome((n) => n + 1);
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!mode || busy) return;
    const found = definitionFieldIssues(draft);
    if (Object.keys(found).length > 0) {
      setIssues(found);
      focusFirstInvalid(formRef.current, formHeadingRef.current);
      return;
    }
    if (mode.kind === 'edit') {
      const patch = patchFrom(mode.def, draft);
      if (Object.keys(patch).length === 0) {
        finish({ tone: 'error', title: 'No changes to save', message: 'You have not changed anything. Nothing was sent.', technical: null }, true);
        return;
      }
      setBusy(true);
      const result = await updateReportDefinition(session, tenantId, mode.def.reportDefId, mode.def.version, patch);
      setBusy(false);
      if (!isCoreFailure(result)) {
        finish({ tone: 'success', message: `Report "${result.value.name}" was saved. It is now at version ${result.value.currentVersionNo}; earlier runs keep the version they used.`, technical: `report ${result.value.reportDefId} · version ${result.value.version}` }, false);
        onReload();
      } else {
        const copy = reportingFailure(result, 'update-definition');
        const reload = copy.action === 'reload';
        finish({ tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(result) }, !reload);
        if (reload) onReload();
      }
      return;
    }
    setBusy(true);
    const result = await createReportDefinition(session, tenantId, definitionInputFromDraft(draft));
    setBusy(false);
    if (!isCoreFailure(result)) {
      finish({ tone: 'success', message: `Report "${result.value.name}" was created as a ${REPORT_FORMAT_LABELS[result.value.format]}. Use Run now to produce a file.`, technical: `report ${result.value.reportDefId} · version ${result.value.version}` }, false);
      onReload();
    } else {
      const copy = reportingFailure(result, 'create-definition');
      finish({ tone: 'error', title: copy.title, message: copy.message, technical: technicalSummary(result) }, true);
    }
  };

  const { a11y, error } = fieldWiring('reporting-definition', issues);
  const list = defs.page;
  const state = readDataState({ loading: defs.loading, failure: defs.failure, itemCount: list ? list.items.length : null }, 'collection');
  const typeHintId = 'reporting-definition-type-hint';

  return (
    <div className="provisioning__stack">
      <div className="provisioning__toolbar">
        <button type="button" className="button button--primary" onClick={(event) => openForm({ kind: 'create' }, event.currentTarget)}>
          New report
        </button>
        <button type="button" onClick={onReload}>Refresh</button>
      </div>

      {outcome ? (
        <OutcomeNotice ref={outcomeRef} tone={outcome.tone} title={outcome.title} message={outcome.message} technical={outcome.technical} testId="reporting-definition-outcome" />
      ) : null}

      {mode ? (
        <section className="provisioning__panel" aria-labelledby="reporting-definition-form-heading"
          onKeyDown={(event) => { if (event.key === 'Escape' && !(event.target instanceof HTMLSelectElement)) closeForm(); }}>
          <h3 id="reporting-definition-form-heading" ref={formHeadingRef} tabIndex={-1}>
            {mode.kind === 'create' ? 'New report' : `Edit “${mode.def.name}”`}
          </h3>
          <form ref={formRef} className="provisioning__form" onSubmit={submit} noValidate autoComplete="off">
            <div className="provisioning__field">
              <label htmlFor="reporting-definition-name">Name (required)</label>
              <input id="reporting-definition-name" type="text" value={draft.name} maxLength={160} {...a11y('name', true)}
                onChange={(event) => update({ name: event.target.value })} />
              {error('name')}
            </div>
            <div className="provisioning__field">
              <label htmlFor="reporting-definition-type">Report type</label>
              <select id="reporting-definition-type" value={draft.type} disabled={mode.kind === 'edit'} {...a11y('type', true, typeHintId)}
                onChange={(event) => update({ type: event.target.value })}>
                {REPORT_TYPES.map((type) => <option key={type} value={type}>{REPORT_TYPE_LABELS[type]}</option>)}
              </select>
              <span id={typeHintId} className="provisioning__hint">
                {mode.kind === 'edit' ? 'The report type cannot be changed after the report is created. ' : ''}
                {(REPORT_TYPES as readonly string[]).includes(draft.type) ? REPORT_TYPE_DESCRIPTIONS[draft.type as (typeof REPORT_TYPES)[number]] : ''}
              </span>
              {error('type')}
            </div>
            <fieldset aria-describedby={issues.format ? 'reporting-definition-format-error' : undefined}>
              <legend>File format</legend>
              {REPORT_FORMATS.map((format) => (
                <div key={format} className="provisioning__choice">
                  <input id={`reporting-definition-format-${format}`} type="radio" name="reporting-definition-format" value={format}
                    checked={draft.format === format} onChange={() => update({ format })} />
                  <label htmlFor={`reporting-definition-format-${format}`}>{REPORT_FORMAT_LABELS[format]}</label>
                </div>
              ))}
              {error('format')}
            </fieldset>
            <div className="provisioning__field">
              <label htmlFor="reporting-definition-domain">Monitoring domain</label>
              <select id="reporting-definition-domain" value={draft.domain} {...a11y('domain', false)} onChange={(event) => update({ domain: event.target.value })}>
                <option value="">All domains</option>
                <option value="network">{REPORT_DOMAIN_LABELS.network}</option>
                <option value="infra">{REPORT_DOMAIN_LABELS.infra}</option>
              </select>
              {error('domain')}
            </div>
            <div className="provisioning__inline-fields">
              <div className="provisioning__field">
                <label htmlFor="reporting-definition-site">Site ID (optional)</label>
                <input id="reporting-definition-site" type="text" value={draft.siteId} {...a11y('siteId', false, 'reporting-definition-scope-hint')}
                  onChange={(event) => update({ siteId: event.target.value })} />
                {sites.loading ? <p className="provisioning__hint" role="status">Loading sites…</p> : null}
                {sites.failure ? (
                  <p className="provisioning__hint" role="status" data-testid="reporting-definition-site-inventory-unavailable">
                    Site inventory could not be loaded. Paste a site UUID if the report must be site-scoped.
                  </p>
                ) : null}
                {sites.items && sites.items.length > 0 ? (
                  <ul className="provisioning__row-actions" data-testid="reporting-definition-site-results">
                    {sites.items.slice(0, 12).map((site) => (
                      <li key={site.siteId}>
                        <button
                          type="button"
                          className="provisioning__row-link"
                          aria-pressed={draft.siteId === site.siteId}
                          data-testid={`reporting-definition-site-pick-${site.siteId}`}
                          onClick={() => update({ siteId: draft.siteId === site.siteId ? '' : site.siteId })}
                        >
                          {draft.siteId === site.siteId ? `Selected · ${site.name}` : site.name}
                        </button>
                      </li>
                    ))}
                  </ul>
                ) : null}
                {error('siteId')}
              </div>
              <div className="provisioning__field">
                <label htmlFor="reporting-definition-group">Group ID (optional)</label>
                <input id="reporting-definition-group" type="text" value={draft.groupId} {...a11y('groupId', false, 'reporting-definition-scope-hint')}
                  onChange={(event) => update({ groupId: event.target.value })} />
                {error('groupId')}
              </div>
            </div>
            <span id="reporting-definition-scope-hint" className="provisioning__hint">
              Leave empty to cover your whole tenant.
              {sites.loading
                ? ' Loading authorized sites…'
                : sites.failure
                  ? ' Site inventory is unavailable for this session; paste a site UUID only if required.'
                  : sites.items && sites.items.length > 0
                    ? ' Choose a site from the authorized inventory when the report should be site-scoped.'
                    : ' No sites were returned for this tenant; paste a site UUID only if required.'}
              {' '}Group pickers are not browser-allowlisted yet — paste a group UUID only when you have one.
            </span>
            <div className="provisioning__actions">
              <button type="submit" className="button button--primary" disabled={busy}>
                {busy ? 'Saving…' : mode.kind === 'create' ? 'Create report' : 'Save changes'}
              </button>
              <button type="button" className="button button--secondary" onClick={closeForm}>Cancel</button>
            </div>
          </form>
        </section>
      ) : null}

      <section aria-labelledby="reporting-definition-list-heading">
        <h2 id="reporting-definition-list-heading" tabIndex={-1}>Reports</h2>
        <ReadStatus
          state={state}
          failure={defs.failure}
          scope="collection"
          loadingTitle="Loading reports"
          emptyTitle="No reports yet"
          emptyMessage="The server returned no reports for your tenant. Create one to produce a PDF or CSV file."
          onRetry={onReload}
          copy={defs.failure ? reportingFailure(defs.failure, 'read') : undefined}
        />
        {state === 'normal' && list ? (
          <div className="provisioning__table-scroll" role="region" aria-label="Reports table" tabIndex={0}><table className="provisioning__table">
            <caption className="sr-only">Reports</caption>
            <thead>
              <tr><th scope="col">Name</th><th scope="col">Type</th><th scope="col">Format</th><th scope="col">Scope</th><th scope="col">Version</th><th scope="col">Updated</th><th scope="col">Actions</th></tr>
            </thead>
            <tbody>
              {list.items.map((def) => (
                <tr key={def.reportDefId} data-report-id={def.reportDefId}>
                  <td>{def.name}</td>
                  <td>{reportTypeLabel(def.type)}</td>
                  <td>{def.format}</td>
                  <td>{scopeSummary(def)}</td>
                  <td>{def.currentVersionNo}</td>
                  <td>{formatTimestamp(def.updatedAt)}</td>
                  <td>
                    <div className="provisioning__row-actions">
                      <button type="button" onClick={() => onRunNow(def.reportDefId)}>
                        Run now<span className="sr-only"> {def.name}</span>
                      </button>
                      <button type="button" onClick={(event) => openForm({ kind: 'edit', def }, event.currentTarget)}>
                        Edit<span className="sr-only"> {def.name}</span>
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table></div>
        ) : null}
        {list && (page > 1 || list.hasMore) ? (
          <div className="provisioning__pager" role="group" aria-label="Report pages">
            <button type="button" disabled={page <= 1 || defs.loading} onClick={() => onPage(page - 1)}>Previous</button>
            <span>Page {page}</span>
            <button type="button" disabled={!list.hasMore || defs.loading} onClick={() => onPage(page + 1)}>Next</button>
          </div>
        ) : null}
      </section>
    </div>
  );
};
