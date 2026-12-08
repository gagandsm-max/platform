import { coverageLabel, qualityReasonLabel } from '../../platform/customer-labels';
import React, { useEffect, useState } from 'react';
import { PageState } from '../PageState';
import { loadHomeOverview, type HomeOverview as HomeOverviewModel } from '../../platform/home-overview-client';
import { resolveHomeJourneys, type ResolvedHomeJourney } from '../../platform/home-journeys';
import { evidenceLabel, type MonitoringSession } from '../../platform/entity-monitoring';
import type { PrimaryNavDestination, WorkspaceDefinition } from '../../platform/navigation';
import { PRIMARY_NAV_DESTINATIONS } from '../../platform/primary-navigation';
import { WORKSPACES } from '../../platform/workspace-registry';

interface HomeOverviewProps {
  session: MonitoringSession;
  onNavigateWorkspace: (workspace: WorkspaceDefinition) => void;
  onNavigatePrimary: (destination: PrimaryNavDestination) => void;
  /** Prefer for journeys so `?tab=` deep links are preserved. */
  onNavigatePath?: (path: string) => void;
}

const SEVERITY_ORDER = ['CRITICAL', 'MAJOR', 'MINOR', 'WARNING', 'INFO'];

const humanize = (code: string): string =>
  code.toLowerCase().replace(/_/g, ' ').replace(/^./, (c) => c.toUpperCase());

const workspaceById = (id: string) => WORKSPACES.find((workspace) => workspace.id === id);
const primaryById = (id: string) => PRIMARY_NAV_DESTINATIONS.find((destination) => destination.id === id);

function activateJourney(
  journey: ResolvedHomeJourney,
  onNavigateWorkspace: (workspace: WorkspaceDefinition) => void,
  onNavigatePrimary: (destination: PrimaryNavDestination) => void,
  onNavigatePath?: (path: string) => void,
): void {
  if (onNavigatePath) {
    onNavigatePath(journey.path);
    return;
  }
  if (journey.targetKind === 'primary' && journey.destination) {
    onNavigatePrimary(journey.destination);
    return;
  }
  if (journey.targetKind === 'workspace' && journey.workspace) {
    onNavigateWorkspace(journey.workspace);
  }
}

export const HomeOverview: React.FC<HomeOverviewProps> = ({
  session,
  onNavigateWorkspace,
  onNavigatePrimary,
  onNavigatePath,
}) => {
  const [model, setModel] = useState<HomeOverviewModel | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [failed, setFailed] = useState(false);
  const journeys = resolveHomeJourneys();

  useEffect(() => {
    let cancelled = false;
    setModel(null);
    setFailed(false);
    loadHomeOverview(session).then((next) => {
      if (!cancelled) {
        setModel(next);
      }
    }).catch(() => {
      if (!cancelled) {
        setFailed(true);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [session, reloadKey]);

  if (failed) {
    return (
      <PageState
        kind="error"
        title="Estate overview could not be loaded"
        message="An unexpected error occurred while reading inventory, alerts and health."
        actionLabel="Try again"
        onAction={() => setReloadKey((key) => key + 1)}
      />
    );
  }

  if (!model) {
    return (
      <PageState
        kind="loading"
        title="Loading your estate overview"
        message="Reading inventory, alerts and health for your tenant."
      />
    );
  }

  const inventory = primaryById('inventory');
  const alerts = workspaceById('ui-055');
  const network = workspaceById('ui-009');
  const infra = workspaceById('ui-029');

  const severities = model.alerts.state === 'ready'
    ? Object.entries(model.alerts.bySeverity).sort(
      ([a], [b]) => (SEVERITY_ORDER.indexOf(a) + 1 || 99) - (SEVERITY_ORDER.indexOf(b) + 1 || 99),
    )
    : [];

  return (
    <div className="home-overview" data-tenant-bound={model.tenantId ? 'true' : 'false'} data-evidence={model.evidenceClass}>
      <p className="home-overview__evidence" data-evidence-label="true">{evidenceLabel(model.evidenceClass)}</p>

      <section className="home-overview__estate" aria-labelledby="home-estate-title">
        <header className="home-overview__estate-header">
          <h2 id="home-estate-title">Estate status</h2>
          <p className="home-overview__lede">
            Inventory, open alerts and health evidence for your tenant. Each source stays independent — unavailable
            readings are never shown as zero.
          </p>
        </header>

        <div className="home-overview__cards">
          <section className="home-card" aria-labelledby="home-inventory-title" data-source-state={model.inventory.state}>
            <h3 id="home-inventory-title">Active monitored entities</h3>
            {model.inventory.state === 'ready' ? (
              <p className="home-card__value">{model.inventory.total.toLocaleString()}</p>
            ) : (
              <p className="home-card__unavailable" role="status">Unavailable. {model.inventory.reason}</p>
            )}
            {inventory ? (
              <button type="button" className="home-card__link" onClick={() => onNavigatePrimary(inventory)}>
                Open inventory
              </button>
            ) : null}
          </section>

          <section className="home-card" aria-labelledby="home-alerts-title" data-source-state={model.alerts.state}>
            <h3 id="home-alerts-title">Open alerts</h3>
            {model.alerts.state === 'ready' ? (
              <>
                <p className="home-card__value">
                  {model.alerts.count}
                  {model.alerts.more ? '+' : ''}
                  {!model.alerts.evaluated ? <span className="home-card__qualifier"> stored</span> : null}
                </p>
                {severities.length > 0 ? (
                  <ul className="home-card__breakdown" aria-label="Alerts by severity">
                    {severities.map(([severity, count]) => (
                      <li key={severity} data-severity={severity}>
                        {humanize(severity)}: {count}
                      </li>
                    ))}
                  </ul>
                ) : model.alerts.evaluated ? (
                  <p className="home-card__note">No open alerts.</p>
                ) : null}
                {!model.alerts.evaluated ? (
                  <p className="home-card__note" data-alert-coverage={model.alerts.coverage ?? 'unknown'}>
                    Alert evaluation: {coverageLabel(model.alerts.coverage)}
                    {model.alerts.reason ? ` (${qualityReasonLabel(model.alerts.reason)})` : ''}. Stored alerts are shown;
                    the absence of alerts is not a health signal.
                  </p>
                ) : null}
              </>
            ) : (
              <p className="home-card__unavailable" role="status">Unavailable. {model.alerts.reason}</p>
            )}
            {alerts ? (
              <button type="button" className="home-card__link" onClick={() => onNavigateWorkspace(alerts)}>
                Open alert console
              </button>
            ) : null}
          </section>

          <section className="home-card" aria-labelledby="home-health-title" data-source-state={model.health.state}>
            <h3 id="home-health-title">Health evidence</h3>
            {model.health.state === 'ready' ? (
              <>
                <p className="home-card__value home-card__value--text">{humanize(model.health.semanticState)}</p>
                <p className="home-card__note">
                  Evidence coverage: {coverageLabel(model.health.coverage)}
                  {model.health.reason ? ` (${qualityReasonLabel(model.health.reason)})` : ''}.
                  {model.health.semanticState === 'NO_DATA' ? ' No data is not the same as down.' : ''}
                </p>
              </>
            ) : (
              <p className="home-card__unavailable" role="status">Unavailable. {model.health.reason}</p>
            )}
            <div className="home-card__links">
              {network ? (
                <button type="button" className="home-card__link" onClick={() => onNavigateWorkspace(network)}>
                  Network health
                </button>
              ) : null}
              {infra ? (
                <button type="button" className="home-card__link" onClick={() => onNavigateWorkspace(infra)}>
                  Infrastructure health
                </button>
              ) : null}
            </div>
          </section>
        </div>
      </section>

      {journeys.length > 0 ? (
        <nav className="home-overview__journeys" aria-labelledby="home-journeys-title" data-testid="home-journeys">
          <header className="home-overview__journeys-header">
            <h2 id="home-journeys-title">Continue into</h2>
            <p className="home-overview__lede">
              Clear next steps into workflows that exist in this product. Destinations keep their own data states.
            </p>
          </header>
          <ul className="home-overview__journey-list">
            {journeys.map((journey) => (
              <li key={journey.id} className="home-overview__journey" data-journey-id={journey.id}>
                <div className="home-overview__journey-copy">
                  <h3 className="home-overview__journey-title">{journey.title}</h3>
                  <p className="home-overview__journey-description">{journey.description}</p>
                </div>
                <button
                  type="button"
                  className="home-overview__journey-cta"
                  data-testid={`home-journey-${journey.id}`}
                  onClick={() => activateJourney(journey, onNavigateWorkspace, onNavigatePrimary, onNavigatePath)}
                >
                  {journey.cta}
                </button>
              </li>
            ))}
          </ul>
        </nav>
      ) : null}

      <p className="home-overview__footer">
        {model.tenantCount > 1
          ? `Showing the first of ${model.tenantCount} tenants you are authorized for.`
          : model.evidenceClass === 'LIVE_AUTHORIZED_CORE'
            ? 'Values are read live from the server for your tenant.'
            : 'Values come from a controlled fixture, not from live monitoring.'}
        {' '}
        <button type="button" className="home-card__link" onClick={() => setReloadKey((key) => key + 1)}>
          Refresh
        </button>
      </p>
    </div>
  );
};
