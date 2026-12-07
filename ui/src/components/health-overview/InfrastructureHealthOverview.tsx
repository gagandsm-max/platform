import React, { useMemo } from 'react';
import {
  buildInfrastructureHealthOverviewVm,
  resolveHealthOverviewProviderBinding,
  type HealthOverviewPanelDescriptor,
  type HealthOverviewPresentationState,
  type HealthOverviewRowPlaceholder,
} from '../../platform/health-overview';
import type { HealthBindingDataState } from '../../platform/health-overview/types';
import type { WorkspaceDefinition } from '../../platform/navigation';
import { HealthOverviewLayout } from './HealthOverviewLayout';

interface InfrastructureHealthOverviewProps {
  readonly workspace: WorkspaceDefinition;
  readonly activeTab?: string;
  /** Optional live screen data-state from a future query layer. */
  readonly dataState?: HealthBindingDataState;
  /** Explicit presentation override for controlled demos/tests only. */
  readonly presentationState?: HealthOverviewPresentationState;
  readonly dataBound?: boolean;
  readonly panels?: readonly HealthOverviewPanelDescriptor[];
  readonly rows?: readonly HealthOverviewRowPlaceholder[];
  readonly evidenceLabel?: string;
  readonly qualityReason?: string;
  readonly coverage?: string;
  readonly freshness?: string;
  readonly semanticState?: string;
  readonly evidenceClass?: 'CONTROLLED_FIXTURE' | 'LIVE_AUTHORIZED_CORE';
}

export const InfrastructureHealthOverview: React.FC<InfrastructureHealthOverviewProps> = ({
  workspace,
  activeTab,
  dataState,
  presentationState,
  dataBound = false,
  panels,
  rows,
  evidenceLabel,
  qualityReason,
  coverage,
  freshness,
  semanticState,
  evidenceClass,
}) => {
  const model = useMemo(() => {
    const binding = resolveHealthOverviewProviderBinding({
      dataBound,
      dataState,
      presentationState,
    });
    return buildInfrastructureHealthOverviewVm({
      activeTab: activeTab ?? workspace.tabs[0] ?? 'Overview',
      capabilityStatus: workspace.backendCapability,
      dataBound: binding.dataBound,
      presentationState: binding.presentationState,
      panels,
      rows,
      evidenceClass,
    });
  }, [
    activeTab,
    dataBound,
    dataState,
    evidenceClass,
    panels,
    presentationState,
    rows,
    workspace.backendCapability,
    workspace.tabs,
  ]);

  return (
    <HealthOverviewLayout
      model={model}
      evidenceLabel={evidenceLabel}
      qualityReason={qualityReason}
      coverage={coverage}
      freshness={freshness}
      semanticState={semanticState}
    />
  );
};
