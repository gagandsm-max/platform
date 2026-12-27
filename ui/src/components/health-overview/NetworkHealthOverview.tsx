import React, { useMemo } from 'react';
import {
  buildNetworkHealthOverviewVm,
  resolveHealthOverviewProviderBinding,
  type HealthOverviewPresentationState,
} from '../../platform/health-overview';
import type { ScreenDataState } from '../../platform/screen-state';
import type { WorkspaceDefinition } from '../../platform/navigation';
import { DeviceList } from '../DeviceList';
import { HealthOverviewLayout } from './HealthOverviewLayout';

interface NetworkHealthOverviewProps {
  readonly workspace: WorkspaceDefinition;
  readonly activeTab?: string;
  /** Optional live screen data-state from a future query layer. */
  readonly dataState?: ScreenDataState;
  /** Explicit presentation override for controlled demos/tests only. */
  readonly presentationState?: HealthOverviewPresentationState;
  readonly dataBound?: boolean;
}

export const NetworkHealthOverview: React.FC<NetworkHealthOverviewProps> = ({
  workspace,
  activeTab,
  dataState,
  presentationState,
  dataBound = false,
}) => {
  const model = useMemo(() => {
    const binding = resolveHealthOverviewProviderBinding({
      dataBound,
      dataState,
      presentationState,
    });
    return buildNetworkHealthOverviewVm({
      activeTab: activeTab ?? workspace.tabs[0] ?? 'Overview',
      capabilityStatus: workspace.backendCapability,
      dataBound: binding.dataBound,
      presentationState: binding.presentationState,
    });
  }, [
    activeTab,
    dataBound,
    dataState,
    presentationState,
    workspace.backendCapability,
    workspace.tabs,
  ]);

  const devicesTab = (activeTab ?? workspace.tabs[0]) === 'Devices';
  return <HealthOverviewLayout model={model} tableOverride={devicesTab ? <DeviceList /> : undefined} />;
};
