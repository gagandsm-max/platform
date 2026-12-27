import React from 'react';
import { FeatureAvailabilityNotice } from '../FeatureAvailabilityNotice';
import { PageState } from '../PageState';
import type { PendingBackendWorkspaceVm } from '../../platform/pending-backend-workspace-vm';

interface PendingBackendWorkspacePanelProps {
  readonly model: PendingBackendWorkspaceVm;
}

export const PendingBackendWorkspacePanel: React.FC<PendingBackendWorkspacePanelProps> = ({ model }) => (
  <div
    className="pending-backend-workspace"
    data-workspace-id={model.workspaceId}
    data-ui-code={model.uiCode}
    data-daf-family={model.dafFamily}
    data-testid={
      model.workspaceId === 'ui-071'
        ? 'sla-workspace-pending'
        : model.workspaceId === 'ui-070'
          ? 'capacity-workspace-pending'
          : undefined
    }
  >
    <PageState
      kind="source-unavailable"
      title={model.title}
      message={model.message}
      evidence={[
        'No fixture or sample telemetry is rendered for this workspace.',
        model.backendHeadEvidence,
        model.browserAllowlistEvidence,
      ]}
    />
    <FeatureAvailabilityNotice
      headingLevel={2}
      status={{
        availability: 'pending',
        title: model.featureTitle,
        detail: model.featureDetail,
        code: model.featureCode,
      }}
    />
    <section className="pending-backend-workspace__contracts" aria-labelledby="pending-backend-contracts-title">
      <h2 id="pending-backend-contracts-title">Required Core API contracts</h2>
      <p className="pending-backend-workspace__lede">
        Example paths use a placeholder tenant UUID. Browser access requires matching allowlisted routes on the
        integrated Core head before this surface can go Live.
      </p>
      <table className="pending-backend-workspace__table">
        <thead>
          <tr>
            <th scope="col">Capability</th>
            <th scope="col">Methods</th>
            <th scope="col">Example path</th>
            <th scope="col">Permission</th>
            <th scope="col">UI binding</th>
          </tr>
        </thead>
        <tbody>
          {model.contracts.map((row) => (
            <tr key={row.operationId} data-operation-id={row.operationId}>
              <th scope="row">{row.displayName}</th>
              <td>{row.methodsLabel}</td>
              <td>
                <code>{row.examplePath}</code>
                {row.note ? <p className="pending-backend-workspace__note">{row.note}</p> : null}
              </td>
              <td>{row.permission}</td>
              <td>{row.uiBinding}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
    {model.gaps.length > 0 ? (
      <section className="pending-backend-workspace__gaps" aria-labelledby="pending-backend-gaps-title">
        <h2 id="pending-backend-gaps-title">Open contract gaps</h2>
        <p className="pending-backend-workspace__lede">
          These gaps stay unavailable; the UI will not invent substitute endpoints.
        </p>
        <ul>
          {model.gaps.map((gap) => (
            <li key={gap}>{gap}</li>
          ))}
        </ul>
      </section>
    ) : null}
  </div>
);
