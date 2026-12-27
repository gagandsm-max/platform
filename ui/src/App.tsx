import React, { useEffect, useMemo, useState } from 'react';
import { AppShell, DensityMode, ThemeMode } from './components/AppShell';
import { CategoryLanding } from './components/CategoryLanding';
import { ErrorBoundary } from './components/ErrorBoundary';
import { PageState } from './components/PageState';
import { WorkspacePage } from './components/WorkspacePage';
import {
  AccessContext,
  ALL_PRIMARY_NAV_PRESENTATION_PERMISSIONS,
  ALL_WORKSPACE_PRESENTATION_PERMISSIONS,
  firstAccessiblePrimaryNav,
  resolveAppRoute,
  visiblePrimaryNav,
} from './platform/navigation';
import type { PrimaryNavDestination } from './platform/navigation';
import { readMonitoringSession } from './platform/monitoring-session';
import {
  beginBrowserLogin,
  BrowserSessionState,
  createBrowserMonitoringTransport,
  CurrentPrincipalState,
  endBrowserSession,
  loadBrowserSession,
  loadCurrentPrincipal,
} from './platform/browser-session';
import { documentTitle } from './platform/brand';
import './App.css';

/**
 * Foundation presentation context. It carries no tenant or user identity and is never an authorization source.
 * Authenticated monitoring uses the browser session transport only after Core reports an authenticated session.
 */
const FOUNDATION_ACCESS: AccessContext = {
  workspacePermissions: ALL_WORKSPACE_PRESENTATION_PERMISSIONS,
  primaryNavPermissions: ALL_PRIMARY_NAV_PRESENTATION_PERMISSIONS,
  multiTenant: false,
};

const readThemePreference = (): ThemeMode => {
  try {
    const stored = window.localStorage.getItem('platform.theme');
    if (stored === 'light' || stored === 'dark' || stored === 'system') {
      return stored;
    }
  } catch {
    // Theme persistence is optional local UI state; failure must not prevent the shell from loading.
  }
  return 'system';
};

const readDensityPreference = (): DensityMode => {
  try {
    const stored = window.localStorage.getItem('platform.density');
    if (stored === 'compact' || stored === 'comfortable' || stored === 'large') {
      return stored;
    }
  } catch {
    // Density persistence is optional local UI state.
  }
  return 'comfortable';
};

const persistDensityPreference = (density: DensityMode) => {
  try {
    window.localStorage.setItem('platform.density', density);
  } catch {
    // Do not fail navigation/rendering when browser preference storage is unavailable.
  }
};

const applyDensity = (density: DensityMode) => {
  document.documentElement.dataset.density = density;
};

const persistThemePreference = (theme: ThemeMode) => {
  try {
    window.localStorage.setItem('platform.theme', theme);
  } catch {
    // Do not fail navigation/rendering when browser preference storage is unavailable.
  }
};

const applyTheme = (mode: ThemeMode): (() => void) => {
  const media = window.matchMedia('(prefers-color-scheme: dark)');
  const update = () => {
    const effective = mode === 'system' ? (media.matches ? 'dark' : 'light') : mode;
    document.documentElement.dataset.theme = effective;
  };

  update();
  if (mode === 'system') {
    media.addEventListener('change', update);
    return () => media.removeEventListener('change', update);
  }
  return () => undefined;
};

export const App: React.FC = () => {
  const [currentPath, setCurrentPath] = useState(window.location.pathname || '/');
  const [currentSearch, setCurrentSearch] = useState(window.location.search || '');
  const [theme, setTheme] = useState<ThemeMode>(readThemePreference);
  const [density, setDensity] = useState<DensityMode>(readDensityPreference);
  const [browserSession, setBrowserSession] = useState<BrowserSessionState>({ status: 'unavailable' });
  const [currentPrincipal, setCurrentPrincipal] = useState<CurrentPrincipalState>({ status: 'unavailable' });
  const [sessionNotice, setSessionNotice] = useState<string | null>(null);
  const injectedSession = useMemo(() => readMonitoringSession(), []);
  const browserTransport = useMemo(
    () => (
      browserSession.status === 'authenticated'
        && currentPrincipal.status !== 'anonymous'
        ? createBrowserMonitoringTransport(() => {
          setBrowserSession({ status: 'anonymous' });
          setCurrentPrincipal({ status: 'anonymous' });
          setSessionNotice('Your session has expired. Sign in again to continue; nothing was changed.');
        })
        : null
    ),
    [browserSession.status, currentPrincipal.status],
  );

  useEffect(() => {
    let cancelled = false;
    loadBrowserSession().then((next) => {
      if (!cancelled) {
        setBrowserSession(next);
      }
    });
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    let cancelled = false;
    if (browserSession.status !== 'authenticated') {
      setCurrentPrincipal(
        browserSession.status === 'anonymous' ? { status: 'anonymous' } : { status: 'unavailable' },
      );
      return () => {
        cancelled = true;
      };
    }
    loadCurrentPrincipal().then((next) => {
      if (cancelled) {
        return;
      }
      setCurrentPrincipal(next);
      // /api/v1/me is authoritative for subject/scopes; AUTH_REQUIRED clears protected session state.
      if (next.status === 'anonymous') {
        setBrowserSession({ status: 'anonymous' });
      }
    });
    return () => {
      cancelled = true;
    };
  }, [browserSession]);

  const routeResolution = useMemo(
    () => resolveAppRoute(currentPath, FOUNDATION_ACCESS),
    [currentPath],
  );
  const fallbackPrimary = useMemo(
    () => firstAccessiblePrimaryNav(FOUNDATION_ACCESS),
    [],
  );

  const shellPrimary: PrimaryNavDestination | undefined = (() => {
    if (routeResolution.kind === 'primary') {
      return routeResolution.destination;
    }
    if (routeResolution.kind === 'permission-restricted' && routeResolution.targetKind === 'primary') {
      return routeResolution.target;
    }
    return fallbackPrimary;
  })();

  const activePrimaryForShell: PrimaryNavDestination | undefined =
    routeResolution.kind === 'primary'
      ? routeResolution.destination
      : routeResolution.kind === 'workspace'
        ? undefined
        : shellPrimary;

  const shellWorkspace = routeResolution.kind === 'workspace'
    ? routeResolution.workspace
    : routeResolution.kind === 'permission-restricted' && routeResolution.targetKind === 'workspace'
      ? routeResolution.target
      : undefined;

  useEffect(() => {
    const onPopState = () => {
      setCurrentPath(window.location.pathname || '/');
      setCurrentSearch(window.location.search || '');
    };
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, []);

  useEffect(() => applyTheme(theme), [theme]);
  useEffect(() => applyDensity(density), [density]);

  useEffect(() => {
    if (routeResolution.kind === 'workspace') {
      document.title = documentTitle(routeResolution.workspace.label);
    } else if (routeResolution.kind === 'primary') {
      document.title = documentTitle(routeResolution.destination.label);
    } else if (routeResolution.kind === 'permission-restricted') {
      document.title = documentTitle('Permission restricted');
    } else {
      document.title = documentTitle('Page not found');
    }
  }, [routeResolution]);

  const changeTheme = (nextTheme: ThemeMode) => {
    persistThemePreference(nextTheme);
    setTheme(nextTheme);
  };

  const changeDensity = (nextDensity: DensityMode) => {
    persistDensityPreference(nextDensity);
    setDensity(nextDensity);
  };

  const navigateTo = (path: string) => {
    const url = new URL(path, window.location.origin);
    const nextPath = url.pathname || '/';
    const nextSearch = url.search || '';
    const href = `${nextPath}${nextSearch}${url.hash}`;
    const currentHref = `${window.location.pathname}${window.location.search}${window.location.hash}`;
    if (href !== currentHref) {
      window.history.pushState({}, '', href);
    }
    setCurrentPath(nextPath);
    setCurrentSearch(nextSearch);
  };

  // Browser-harness seam: call App-owned navigation (pushState, no popstate) to lock same-path query sync.
  useEffect(() => {
    const host = window as Window & { __platformNavigateTo?: (path: string) => void };
    host.__platformNavigateTo = navigateTo;
    return () => {
      if (host.__platformNavigateTo === navigateTo) {
        delete host.__platformNavigateTo;
      }
    };
  });

  const fallbackAction = fallbackPrimary
    ? () => navigateTo(fallbackPrimary.path)
    : undefined;

  const studioChildren = useMemo(
    () => visiblePrimaryNav(FOUNDATION_ACCESS).filter((destination) => destination.parentId === 'studios'),
    [],
  );

  if (!shellPrimary && !shellWorkspace) {
    return (
      <ErrorBoundary>
        <PageState
          kind="permission-restricted"
          title="No accessible destinations"
          message="Your account does not have access to any area of the product. Ask an administrator to grant the required role."
        />
      </ErrorBoundary>
    );
  }

  return (
    <ErrorBoundary>
      <AppShell
        access={FOUNDATION_ACCESS}
        activePrimary={activePrimaryForShell}
        activeWorkspace={routeResolution.kind === 'workspace' ? routeResolution.workspace : undefined}
        onNavigatePrimary={(destination) => navigateTo(destination.path)}
        onNavigateWorkspace={(workspace) => navigateTo(workspace.path)}
        theme={theme}
        onThemeChange={changeTheme}
        density={density}
        onDensityChange={changeDensity}
        browserSession={browserSession.status}
        onBrowserLogin={beginBrowserLogin}
        onBrowserLogout={() => {
          setSessionNotice(null);
          void endBrowserSession().then((result) => {
            if (result.status === 'failed') {
              setSessionNotice('Sign-out could not be confirmed by the server. Your session may still be active; try again.');
            }
          });
        }}
        notice={sessionNotice}
      >
        {routeResolution.kind === 'workspace' ? (
          <WorkspacePage
            workspace={routeResolution.workspace}
            access={FOUNDATION_ACCESS}
            onNavigate={(workspace) => navigateTo(workspace.path)}
            monitoringSession={injectedSession ?? browserTransport}
            locationSearch={currentSearch}
            onNavigatePath={navigateTo}
          />
        ) : routeResolution.kind === 'primary' ? (
          <CategoryLanding
            destination={routeResolution.destination}
            access={FOUNDATION_ACCESS}
            onNavigateWorkspace={(workspace) => navigateTo(workspace.path)}
            onNavigatePrimary={(destination) => navigateTo(destination.path)}
            onNavigatePath={navigateTo}
            locationSearch={currentSearch}
            onLocationSearchChange={setCurrentSearch}
            studioChildren={
              routeResolution.destination.id === 'studios' ? studioChildren : []
            }
            monitoringSession={injectedSession ?? browserTransport}
          />
        ) : routeResolution.kind === 'permission-restricted' ? (
          <PageState
            kind="permission-restricted"
            title="Permission restricted"
            message={`Your account does not have access to ${'label' in routeResolution.target ? routeResolution.target.label : 'this page'}. Access is enforced by the server for your tenant and role.`}
            actionLabel={fallbackPrimary ? `Go to ${fallbackPrimary.label}` : undefined}
            onAction={fallbackAction}
          />
        ) : (
          <PageState
            kind="not-found"
            title="Page not found"
            message="This address does not match any page in the product."
            actionLabel={fallbackPrimary ? `Go to ${fallbackPrimary.label}` : undefined}
            onAction={fallbackAction}
          />
        )}
      </AppShell>
    </ErrorBoundary>
  );
};

export default App;
