import React, { useState } from 'react';
import {
  RCA_FEEDBACK_VERDICTS,
  INCIDENT_NOTE_MAX,
  type RcaFeedbackInput,
  type RcaHypothesis,
  type RcaRevisionRecord,
  type ServiceImpactRecord,
} from '../../platform/incident-rca-client';
import {
  causalRoleLabel,
  confidenceLabel,
  entityLabel,
  evidenceRefLabel,
  formatWhen,
  hypothesisStatusLabel,
  rcaOutcomeExplanation,
  rcaOutcomeLabel,
  redundancyLabel,
  redundancyTone,
  serviceStateLabel,
  suggestedNextChecks,
  verdictLabel,
} from '../../platform/incident-rca-vm';
import { Field, Reference } from './shared';

type Names = Readonly<Record<string, string>>;

export const RcaOutcomeSummary: React.FC<{ revision: RcaRevisionRecord; names: Names }> = ({ revision, names }) => (
  <section className="incident-rca__panel" aria-labelledby="rca-outcome-heading" data-rca-outcome={revision.outcome} data-testid="rca-outcome">
    <h3 id="rca-outcome-heading">Analysis result: {rcaOutcomeLabel(revision.outcome)}</h3>
    <p className={`incident-rca__outcome incident-rca__outcome--${revision.outcome === 'CONCLUDED' ? 'concluded' : 'open'}`}>
      {rcaOutcomeExplanation(revision.outcome)}
    </p>
    <dl className="incident-rca__facts">
      <div><dt>Confidence in this result</dt><dd>{confidenceLabel(revision.confidence)}</dd></div>
      <div>
        <dt>{revision.outcome === 'CONCLUDED' ? 'Likely cause (hypothesis)' : 'Leading hypothesis'}</dt>
        <dd>
          {revision.likelyCause
            ? `${entityLabel(revision.likelyCause.entityId, names)}: ${causalRoleLabel(revision.likelyCause.causalRole)}`
            : 'None: the evidence does not point to a candidate'}
        </dd>
      </div>
      <div><dt>Revision</dt><dd>{revision.revisionNo}, analysed {formatWhen(revision.createdAt)}</dd></div>
      <div><dt>Evidence</dt><dd>{revision.supportingRefs.length} supporting · {revision.contradictingRefs.length} contradicting · {revision.missingRefs.length} missing</dd></div>
    </dl>
    {revision.likelyCause?.summary ? <p className="incident-rca__hint">Engine note: {revision.likelyCause.summary}</p> : null}
    {revision.likelyCause && revision.likelyCause.advisorySimilarIncidents.length > 0 ? (
      <div className="incident-rca__advisory" data-testid="rca-advisory-similar" data-causal-authority="false">
        <h4 className="incident-rca__subheading">Similar past incidents (advisory only)</h4>
        <p className="incident-rca__hint">
          These matches are memory aids. They are not proof of the current root cause and do not change this revision&apos;s outcome.
        </p>
        <ul>
          {revision.likelyCause.advisorySimilarIncidents.map((item) => (
            <li key={item.incidentId}>
              Incident {item.incidentId.slice(0, 8)}… · {item.matchedEntityCount} shared entit{item.matchedEntityCount === 1 ? 'y' : 'ies'}
              {item.state ? ` · ${item.state}` : ''}
              {item.rcaStatus ? ` · prior analysis ${item.rcaStatus}` : ''}
            </li>
          ))}
        </ul>
      </div>
    ) : null}
    <Reference code={`${revision.outcome} · ${revision.engineVersion ?? 'engine not reported'} · ${revision.ruleSetVersion ?? 'rules not reported'}`} />
  </section>
);

export const HypothesesTable: React.FC<{ hypotheses: readonly RcaHypothesis[]; names: Names; showEffects?: boolean }> = ({ hypotheses, names, showEffects = false }) => {
  if (hypotheses.length === 0) {
    return <p className="incident-rca__hint" data-testid="rca-no-hypotheses">The analysis did not produce any hypotheses.</p>;
  }
  return (
    <div className="incident-rca__table-scroll" role="region" aria-label="Hypotheses table" tabIndex={0}>
      <table className="incident-rca__table" data-testid="rca-hypotheses">
        <caption className="sr-only">Hypotheses considered by the analysis, with confidence and evidence</caption>
        <thead>
          <tr>
            <th scope="col">Candidate</th>
            <th scope="col">Role (hypothesis)</th>
            <th scope="col">Assessment</th>
            <th scope="col">Confidence</th>
            <th scope="col">Evidence</th>
            {showEffects ? <th scope="col">Expected effects</th> : null}
          </tr>
        </thead>
        <tbody>
          {hypotheses.map((h) => (
            <tr key={h.hypothesisId} data-causal-role={h.causalRole}>
              <td>{entityLabel(h.candidateEntityId, names)}</td>
              <td>{causalRoleLabel(h.causalRole)}</td>
              <td>{hypothesisStatusLabel(h.status)}</td>
              <td>{confidenceLabel(h.confidence)}</td>
              <td>
                {h.supportingEvidenceRefs.length} supporting · {h.contradictingEvidenceRefs.length} contradicting · {h.missingExpectedEvidence.length} missing
              </td>
              {showEffects ? (
                <td>
                  {h.expectedEffects.length === 0 ? 'None expected'
                    : h.expectedEffects.map((effect) => (effect && /^[0-9a-f-]{36}$/i.test(effect) ? entityLabel(effect, names) : evidenceRefLabel(effect, names))).join('; ')}
                </td>
              ) : null}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
};

const EvidenceList: React.FC<{ id: string; title: string; refs: readonly (string | null)[]; empty: string; names: Names }> = ({ id, title, refs, empty, names }) => (
  <section className="incident-rca__panel" aria-labelledby={id} data-testid={id}>
    <h3 id={id}>{title} ({refs.length})</h3>
    {refs.length === 0 ? <p className="incident-rca__hint">{empty}</p> : (
      <ul className="incident-rca__evidence">
        {refs.map((ref, index) => (
          <li key={`${ref ?? 'none'}-${index}`}>
            {evidenceRefLabel(ref, names)}
            {ref ? <> <Reference code={ref} /></> : null}
          </li>
        ))}
      </ul>
    )}
  </section>
);

export const EvidencePanels: React.FC<{ revision: RcaRevisionRecord; names: Names }> = ({ revision, names }) => (
  <div className="incident-rca__stack">
    <EvidenceList id="rca-evidence-supporting" title="Supporting evidence" refs={revision.supportingRefs} empty="No supporting evidence was recorded." names={names} />
    <EvidenceList id="rca-evidence-contradicting" title="Contradicting evidence" refs={revision.contradictingRefs} empty="Nothing collected contradicts the analysis." names={names} />
    <EvidenceList id="rca-evidence-missing" title="Missing evidence" refs={revision.missingRefs} empty="No expected evidence was reported missing." names={names} />
  </div>
);

export const NextChecks: React.FC<{ revision: RcaRevisionRecord; names: Names }> = ({ revision, names }) => (
  <section className="incident-rca__panel" aria-labelledby="rca-next-checks-heading" data-testid="rca-next-checks">
    <h3 id="rca-next-checks-heading">Suggested next checks</h3>
    <p className="incident-rca__hint">Derived by this console from the missing and contradicting evidence of revision {revision.revisionNo}. The analysis engine does not return recommendations.</p>
    <ol>
      {suggestedNextChecks(revision, names).map((check) => <li key={check}>{check}</li>)}
    </ol>
  </section>
);

export const ImpactedServicesTable: React.FC<{
  services: readonly ServiceImpactRecord[];
  caption: string;
  emptyMessage: string;
  onCheck?: (serviceId: string) => void;
}> = ({ services, caption, emptyMessage, onCheck }) => {
  if (services.length === 0) return <p className="incident-rca__hint" data-testid="service-impact-empty">{emptyMessage}</p>;
  return (
    <div className="incident-rca__table-scroll" role="region" aria-label={caption} tabIndex={0}>
      <table className="incident-rca__table" data-testid="service-impact-table">
        <caption className="sr-only">{caption}</caption>
        <thead>
          <tr>
            <th scope="col">Service</th>
            <th scope="col">Service impact</th>
            <th scope="col">State</th>
            <th scope="col">Healthy members</th>
            <th scope="col">Unevaluated members</th>
            <th scope="col">Restoration</th>
            <th scope="col">Affected members</th>
            {onCheck ? <th scope="col"><span className="sr-only">Actions</span></th> : null}
          </tr>
        </thead>
        <tbody>
          {services.map((service) => (
            <tr
              key={service.serviceId}
              data-redundancy={service.redundancyStatus}
              data-restoration-verified={service.restorationVerified == null ? 'unknown' : String(service.restorationVerified)}
            >
              <td>{service.name}</td>
              <td>
                <span className={`incident-rca__tone incident-rca__tone--${redundancyTone(service.redundancyStatus)}`}>{redundancyLabel(service.redundancyStatus)}</span>
                {' '}<Reference code={service.redundancyStatus} />
              </td>
              <td>{serviceStateLabel(service.semanticState)}</td>
              <td>{service.healthyMembers} of at least {service.requiredMinHealthy} needed</td>
              <td>{service.unevaluatedMembers == null ? 'Not reported' : service.unevaluatedMembers}</td>
              <td>
                {service.restorationVerified == null
                  ? 'Not reported'
                  : service.restorationVerified
                    ? 'Verified (healthy, no impact, no unevaluated)'
                    : 'Not verified'}
              </td>
              <td>{service.impactedEntityIds.length}</td>
              {onCheck ? (
                <td><button type="button" onClick={() => onCheck(service.serviceId)}>Check current impact<span className="sr-only"> for {service.name}</span></button></td>
              ) : null}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
};

export const RevisionList: React.FC<{
  revisions: readonly RcaRevisionRecord[];
  selected: number | null;
  onSelect: (revisionNo: number) => void;
}> = ({ revisions, selected, onSelect }) => (
  <div className="incident-rca__table-scroll" role="region" aria-label="Analysis revisions" tabIndex={0}>
    <table className="incident-rca__table" data-testid="rca-revisions">
      <caption className="sr-only">Analysis revisions, newest first</caption>
      <thead>
        <tr>
          <th scope="col">Revision</th>
          <th scope="col">Result</th>
          <th scope="col">Confidence</th>
          <th scope="col">Analysed</th>
        </tr>
      </thead>
      <tbody>
        {revisions.map((revision) => (
          <tr key={revision.revisionNo}>
            <td>
              <button type="button" className="incident-rca__row-button" aria-current={selected === revision.revisionNo ? true : undefined} onClick={() => onSelect(revision.revisionNo)}>
                Revision {revision.revisionNo}
              </button>
            </td>
            <td>{rcaOutcomeLabel(revision.outcome)}</td>
            <td>{confidenceLabel(revision.confidence)}</td>
            <td>{formatWhen(revision.createdAt)}</td>
          </tr>
        ))}
      </tbody>
    </table>
  </div>
);

export const FeedbackForm: React.FC<{
  revisionNo: number;
  submitting: boolean;
  onSubmit: (input: RcaFeedbackInput) => void;
}> = ({ revisionNo, submitting, onSubmit }) => {
  const [verdict, setVerdict] = useState<string>('');
  const [note, setNote] = useState('');
  const [error, setError] = useState<string | null>(null);
  return (
    <form
      className="incident-rca__panel incident-rca__form"
      aria-labelledby="rca-feedback-heading"
      noValidate
      onSubmit={(event) => {
        event.preventDefault();
        if (!verdict) {
          setError('Choose whether the analysis is right.');
          document.getElementById('rca-feedback-verdict-0')?.focus();
          return;
        }
        setError(null);
        onSubmit({ verdict, reasonCode: null, note: note.trim() || null });
      }}
    >
      <h3 id="rca-feedback-heading">Your assessment of revision {revisionNo}</h3>
      <p className="incident-rca__hint">Feedback is recorded for evaluating the analysis. It does not change this result or any alert policy.</p>
      <fieldset className="incident-rca__fieldset" aria-describedby={error ? 'rca-feedback-verdict-error' : undefined}>
        <legend>Is the analysis right?</legend>
        {RCA_FEEDBACK_VERDICTS.map((code, index) => (
          <label key={code} className="incident-rca__choice">
            <input
              id={`rca-feedback-verdict-${index}`}
              type="radio"
              name="rca-feedback-verdict"
              value={code}
              checked={verdict === code}
              aria-invalid={error ? true : undefined}
              onChange={() => { setVerdict(code); setError(null); }}
            />
            {verdictLabel(code)}
          </label>
        ))}
        {error ? <p id="rca-feedback-verdict-error" className="incident-rca__field-error">{error}</p> : null}
      </fieldset>
      <Field id="rca-feedback-note" label="Comment (optional)">
        {(aria) => <textarea {...aria} rows={3} maxLength={INCIDENT_NOTE_MAX} value={note} onChange={(event) => setNote(event.target.value)} />}
      </Field>
      <div className="incident-rca__actions">
        <button type="submit" className="button button--primary" disabled={submitting}>{submitting ? 'Recording…' : 'Record feedback'}</button>
      </div>
    </form>
  );
};
