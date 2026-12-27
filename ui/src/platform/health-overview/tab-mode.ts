/**
 * OP-DAF-HLT binds estate summary + grid only (UI-009 / UI-029 Overview).
 * Registry specialty tabs (Devices, Interfaces, Servers, …) need Core facet
 * contracts that are not browser-bound — do not reuse Overview evidence as if
 * those specialized views existed.
 */

export type HealthOverviewTabMode = 'estate-overview' | 'specialized-unavailable';

/** Overview is the only estate tab backed by OP-DAF-HLT summary/grid. */
export const isHealthOverviewEstateTab = (activeTab: string | undefined | null): boolean => {
  const tab = typeof activeTab === 'string' ? activeTab.trim() : '';
  return tab.length === 0 || tab === 'Overview';
};

export const healthOverviewTabMode = (
  activeTab: string | undefined | null,
): HealthOverviewTabMode =>
  (isHealthOverviewEstateTab(activeTab) ? 'estate-overview' : 'specialized-unavailable');

export const healthSpecializedTabUnavailableCopy = (
  activeTab: string,
  domain: 'Network' | 'Infrastructure',
): { readonly title: string; readonly detail: string } => ({
  title: `${activeTab} view is not available yet`,
  detail:
    `${domain} Health Overview is bound to the estate summary and grid (OP-DAF-HLT) on the Overview tab only. `
    + `A specialized ${activeTab} surface needs Core facet contracts that are not exposed to the browser yet. `
    + `The Overview estate grid is not re-labelled as ${activeTab}. No synthetic ${activeTab.toLowerCase()} inventory is shown.`,
});
