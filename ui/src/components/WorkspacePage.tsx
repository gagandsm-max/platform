import React from 'react';
import { AccessContext, WorkspaceDefinition } from '../platform/navigation';
import { readMonitoringSession } from '../platform/monitoring-session';
import { MonitoringSession } from '../platform/entity-monitoring';
import { WorkspaceHost } from './WorkspaceHost';

interface WorkspacePageProps {
  workspace: WorkspaceDefinition;
  access: AccessContext;
  onNavigate: (workspace: WorkspaceDefinition) => void;
  monitoringSession?: MonitoringSession | null;
  locationSearch?: string;
  onNavigatePath?: (path: string) => void;
}

/** Thin route adapter; remount host on workspace id change to clear tab state. */
export const WorkspacePage: React.FC<WorkspacePageProps> = ({
  workspace,
  access,
  onNavigate,
  monitoringSession,
  locationSearch = '',
  onNavigatePath,
}) => (
  <WorkspaceHost
    key={workspace.id}
    workspace={workspace}
    access={access}
    onNavigate={onNavigate}
    monitoringSession={monitoringSession === undefined ? readMonitoringSession() : monitoringSession}
    locationSearch={locationSearch}
    onNavigatePath={onNavigatePath}
  />
);
