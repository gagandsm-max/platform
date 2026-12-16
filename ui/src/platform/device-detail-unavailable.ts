/**
 * UI-010 Network Device Detail — registry tabs name device facets that are not
 * browser-bound. Inventory list/metric browse belongs on the Inventory primary
 * category, not this contextual device page.
 */

export const deviceDetailUnavailableCopy = (
  activeTab: string,
): { readonly title: string; readonly detail: string } => ({
  title: `${activeTab} is not available on Network Device Detail yet`,
  detail:
    'A universal device page needs Core device-identity and facet contracts that are not exposed to the browser yet. '
    + 'Authorized inventory browse and metrics remain on Inventory. '
    + 'No synthetic device CPU, interface, topology or NCM values are shown here.',
});
