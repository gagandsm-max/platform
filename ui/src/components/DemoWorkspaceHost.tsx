import React, { useState } from 'react';
import { AlertConsole } from './AlertConsole';
import { IncidentConsole } from './IncidentConsole';
import { DeviceCharts } from './DeviceCharts';
import { DeviceConfiguration } from './DeviceConfiguration';
import { FlowTopTalkers } from './FlowTopTalkers';
import { NcmOverview } from './NcmOverview';
import { NetworkHealthOverview } from './health-overview/NetworkHealthOverview';
import {
  getWorkspaceById,
  nextWorkspaceTabIndex,
  workspaceTabDomId,
  workspaceTabPanelDomId,
  type WorkspaceDefinition,
} from '../platform/navigation';
import {
  demoDeviceDetailPath,
  demoInitialTab,
  demoVisibleTabs,
} from '../platform/demo-mode';

interface DemoWorkspaceHostProps {
  workspace: WorkspaceDefinition;
  locationSearch: string;
  onNavigatePath: (path: string) => void;
}

/**
 * Demo host for screens that already read Core.
 * Omits capability badges, screen codes and foundation wording.
 * Tab indexes follow the visible demo tabs, not the full registry list.
 */
export const DemoWorkspaceHost: React.FC<DemoWorkspaceHostProps> = ({
  workspace,
  locationSearch,
  onNavigatePath,
}) => {
  const tabs = demoVisibleTabs(workspace.id, workspace.tabs);
  const initial = demoInitialTab(workspace.id, workspace.tabs);
  const initialIndex = Math.max(0, tabs.indexOf(initial ?? ''));
  const [activeTabIndex, setActiveTabIndex] = useState(initialIndex);
  const safeTabIndex = tabs.length === 0 ? 0 : Math.min(activeTabIndex, tabs.length - 1);
  const activeTabLabel = tabs[safeTabIndex];

  const moveTabFocus = (currentIndex: number, key: string) => {
    const nextIndex = nextWorkspaceTabIndex(currentIndex, tabs.length, key);
    if (nextIndex === currentIndex && !['Home', 'End', 'ArrowLeft', 'ArrowRight'].includes(key)) {
      return;
    }
    setActiveTabIndex(nextIndex);
    window.requestAnimationFrame(() => {
      document.getElementById(workspaceTabDomId(workspace.id, nextIndex))?.focus();
    });
  };

  return (
    <div className="workspace-host" data-workspace-id={workspace.id} data-demo-screen="true">
      <header className="workspace-header">
        <div>
          <h1 id="workspace-title">{workspace.label}</h1>
        </div>
      </header>

      {tabs.length > 0 ? (
        <div className="workspace-tabs" role="tablist" aria-label={`${workspace.label} views`}>
          {tabs.map((tab, index) => {
            const tabId = workspaceTabDomId(workspace.id, index);
            const panelId = workspaceTabPanelDomId(workspace.id, index);
            const selected = index === safeTabIndex;
            return (
              <button
                key={tabId}
                type="button"
                role="tab"
                id={tabId}
                aria-controls={panelId}
                aria-selected={selected}
                tabIndex={selected ? 0 : -1}
                className={selected ? 'workspace-tab workspace-tab--active' : 'workspace-tab'}
                onClick={() => setActiveTabIndex(index)}
                onKeyDown={(event) => {
                  if (['Home', 'End', 'ArrowLeft', 'ArrowRight'].includes(event.key)) {
                    event.preventDefault();
                    moveTabFocus(index, event.key);
                  }
                }}
              >
                {tab}
              </button>
            );
          })}
        </div>
      ) : null}

      <section
        className="workspace-state-region"
        role="tabpanel"
        id={tabs.length > 0 ? workspaceTabPanelDomId(workspace.id, safeTabIndex) : undefined}
        aria-labelledby={tabs.length > 0 ? workspaceTabDomId(workspace.id, safeTabIndex) : 'workspace-title'}
      >
        {workspace.id === 'ui-009' ? (
          <NetworkHealthOverview
            workspace={workspace}
            activeTab={activeTabLabel}
            onSelectDevice={(device, tenantId, page) =>
              onNavigatePath(demoDeviceDetailPath(device.entityId, tenantId, page))
            }
          />
        ) : workspace.id === 'ui-010' ? (
          <DeviceCharts locationSearch={locationSearch} />
        ) : workspace.id === 'ui-055' ? (
          <AlertConsole activeTab={activeTabLabel} />
        ) : workspace.id === 'ui-056' ? (
          <IncidentConsole activeTab={activeTabLabel} />
        ) : workspace.id === 'ui-017' ? (
          <FlowTopTalkers activeTab={activeTabLabel} />
        ) : workspace.id === 'ui-062' ? (
          <NcmOverview
            activeTab={activeTabLabel}
            onOpenDevice={() => {
              const target = getWorkspaceById('ui-063');
              if (target) onNavigatePath(target.path);
            }}
          />
        ) : workspace.id === 'ui-063' ? (
          <DeviceConfiguration activeTab={activeTabLabel} />
        ) : null}
      </section>
    </div>
  );
};
