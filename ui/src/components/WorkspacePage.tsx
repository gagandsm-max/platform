import React from 'react';
import { AccessContext, WorkspaceDefinition } from '../platform/navigation';
import { demoModeEnabled, isDemoWorkspaceId } from '../platform/demo-mode';
import { DemoWorkspaceHost } from './DemoWorkspaceHost';
import { WorkspaceHost } from './WorkspaceHost';

interface WorkspacePageProps {
  workspace: WorkspaceDefinition;
  access: AccessContext;
  onNavigate: (workspace: WorkspaceDefinition) => void;
}

/** Thin route adapter; remount host on workspace id change to clear tab state. */
export const WorkspacePage: React.FC<WorkspacePageProps> = ({
  workspace,
  access,
  onNavigate,
}) => (
  demoModeEnabled() && isDemoWorkspaceId(workspace.id) ? (
    <DemoWorkspaceHost key={workspace.id} workspace={workspace} />
  ) : (
    <WorkspaceHost
      key={workspace.id}
      workspace={workspace}
      access={access}
      onNavigate={onNavigate}
    />
  )
);
