import React, { useEffect, useMemo, useRef, useState } from 'react';
import { AppShell, DensityMode, ThemeMode } from './components/AppShell';
import { AlertNotificationSettings } from './components/AlertNotificationSettings';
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
import {
  beginLogin,
  completeLogin,
  loadOidcConfig,
  sessionView,
  signOut,
  subscribeSession,
  type OidcBrowserConfig,
  type SessionView,
} from './platform/oidc-session';
import {
  demoLandingPath,
  demoModeEnabled,
  demoSignedInPath,
  demoSignedInStatusNotice,
  demoSignedOutStatusNotice,
} from './platform/demo-mode';
import './App.css';
import './demo-mode.css';

/**
 * Foundation-only presentation context used until the real authenticated session bridge exists.
 * It carries no tenant/user identity and is never an authorization source; Core remains authoritative.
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
  const demoMode = demoModeEnabled();
  const [currentPath, setCurrentPath] = useState(() =>
    (window.location.pathname || '/') + (demoMode ? window.location.search : ''),
  );
  const [theme, setTheme] = useState<ThemeMode>(readThemePreference);
  const [density, setDensity] = useState<DensityMode>(readDensityPreference);
  const [oidcConfig, setOidcConfig] = useState<OidcBrowserConfig | null>(null);
  const [session, setSession] = useState<SessionView>({ kind: 'loading' });
  const [sessionNotice, setSessionNotice] = useState<string | null>(null);
  const oidcConfigRef = useRef<OidcBrowserConfig | null>(null);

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
    const onPopState = () =>
      setCurrentPath((window.location.pathname || '/') + (demoMode ? window.location.search : ''));
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, [demoMode]);

  useEffect(() => {
    let cancelled = false;
    const refresh = () => {
      if (!cancelled) setSession(sessionView(oidcConfigRef.current !== null));
    };
    const unsubscribe = subscribeSession(refresh);
    void loadOidcConfig().then(async (config) => {
      if (cancelled) return;
      oidcConfigRef.current = config;
      setOidcConfig(config);
      if (!config) {
        setSession({ kind: 'unconfigured' });
        return;
      }
      if (window.location.pathname === '/oidc/callback') {
        const result = await completeLogin(config, window.sessionStorage, window.location.search);
        if (cancelled) return;
        const nextPath = result.kind === 'signed-in' && demoModeEnabled()
          ? demoLandingPath()
          : result.returnPath;
        window.history.replaceState({}, '', nextPath);
        setCurrentPath(nextPath);
        if (result.kind === 'signed-out') {
          setSession({ kind: 'signed-out', reason: result.reason });
          setSessionNotice(
            demoModeEnabled()
              ? (result.reason === 'expired'
                  ? 'Session expired. Sign in again to continue.'
                  : 'Sign-in was refused.')
              : (result.reason === 'expired'
                  ? 'The sign-in session expired. Sign in again to read tenant data.'
                  : 'Sign-in was refused. No tenant data is shown.'),
          );
          return;
        }
        setSessionNotice(null);
      }
      setSession(sessionView(true));
    });
    return () => {
      cancelled = true;
      unsubscribe();
    };
  }, []);

  useEffect(() => {
    if (session.kind === 'signed-out' && session.reason === 'expired') {
      setSessionNotice(
        demoModeEnabled()
          ? 'Session expired. Sign in again to continue.'
          : 'The sign-in session expired. Sign in again to read tenant data.',
      );
    }
  }, [session]);

  useEffect(() => applyTheme(theme), [theme]);
  useEffect(() => applyDensity(density), [density]);
  useEffect(() => {
    if (demoModeEnabled()) {
      document.documentElement.dataset.demoMode = 'on';
    } else {
      delete document.documentElement.dataset.demoMode;
    }
  }, []);
  useEffect(() => {
    if (!demoModeEnabled() || session.kind !== 'signed-in') return;
    const nextPath = demoSignedInPath(currentPath);
    if (nextPath === currentPath) return;
    window.history.replaceState({}, '', nextPath);
    setCurrentPath(nextPath);
  }, [currentPath, session.kind]);

  useEffect(() => {
    if (routeResolution.kind === 'workspace') {
      document.title = `${routeResolution.workspace.label} | Platform`;
    } else if (routeResolution.kind === 'primary') {
      document.title = `${routeResolution.destination.label} | Platform`;
    } else if (routeResolution.kind === 'permission-restricted') {
      document.title = 'Permission restricted | Platform';
    } else {
      document.title = 'Workspace not found | Platform';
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
    const currentUrl = window.location.pathname + (demoMode ? window.location.search : '');
    if (path !== currentUrl) {
      window.history.pushState({}, '', path);
    }
    setCurrentPath(path);
  };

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
          message="The current UI presentation context does not include any navigation permissions. This is presentation-only filtering; Core authorization remains authoritative."
        />
      </ErrorBoundary>
    );
  }

  const signedInNotice = demoSignedInStatusNotice(demoMode);
  const locationSearch = (() => {
    const q = currentPath.indexOf('?');
    return q >= 0 ? currentPath.slice(q) : '';
  })();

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
        sessionLabel={
          session.kind === 'signed-in'
            ? (demoMode ? 'Signed in' : 'Signed in. Tenant access is decided by Core.')
            : session.kind === 'unconfigured'
              ? (demoMode ? 'Sign-in is not configured.' : 'Sign-in is not configured for this UI.')
              : 'Signed out'
        }
        sessionAction={session.kind === 'signed-in' ? 'sign-out' : session.kind === 'signed-out' ? 'sign-in' : 'none'}
        onSessionAction={() => {
          if (session.kind === 'signed-in') {
            const logout = signOut(oidcConfig);
            setSession(sessionView(oidcConfig !== null));
            setSessionNotice(demoMode ? 'Signed out.' : 'Signed out. Tenant data is hidden until the next sign-in.');
            if (logout) window.location.assign(logout);
            return;
          }
          if (session.kind === 'signed-out' && oidcConfig) {
            void beginLogin(oidcConfig, window.sessionStorage, window.location.pathname || '/').then((url) => {
              window.location.assign(url);
            });
          }
        }}
      >
        {sessionNotice ? (
          <p role="status">{sessionNotice}</p>
        ) : session.kind === 'signed-out' ? (
          <p role="status">{demoSignedOutStatusNotice(demoMode)}</p>
        ) : session.kind === 'signed-in' && signedInNotice ? (
          <p role="status">{signedInNotice}</p>
        ) : null}
        {session.kind === 'loading' || (oidcConfig !== null && session.kind !== 'signed-in') ? null : routeResolution.kind === 'workspace' ? (
          <WorkspacePage
            workspace={routeResolution.workspace}
            access={FOUNDATION_ACCESS}
            locationSearch={locationSearch}
            onNavigate={(workspace) => navigateTo(workspace.path)}
            onNavigatePath={navigateTo}
          />
        ) : routeResolution.kind === 'primary' ? (
          routeResolution.destination.id === 'administration' ? (
            <AlertNotificationSettings />
          ) : (
            <CategoryLanding
              destination={routeResolution.destination}
              access={FOUNDATION_ACCESS}
              onNavigateWorkspace={(workspace) => navigateTo(workspace.path)}
              onNavigatePrimary={(destination) => navigateTo(destination.path)}
              studioChildren={
                routeResolution.destination.id === 'studios' ? studioChildren : []
              }
            />
          )
        ) : routeResolution.kind === 'permission-restricted' ? (
          <PageState
            kind="permission-restricted"
            title="Permission restricted"
            message={
              demoMode
                ? `You do not have access to view ${'label' in routeResolution.target ? routeResolution.target.label : 'this screen'}.`
                : `The ${'label' in routeResolution.target ? routeResolution.target.label : 'destination'} route is hidden by the current UI presentation context. UI filtering is not security enforcement; server-side tenant and resource authorization remains authoritative.`
            }
            actionLabel={fallbackPrimary ? `Go to ${fallbackPrimary.label}` : undefined}
            onAction={fallbackAction}
          />
        ) : (
          <PageState
            kind="not-found"
            title={demoMode ? 'Page not found' : 'Workspace not found'}
            message={
              demoMode
                ? 'The requested page was not found.'
                : 'The requested Platform route is not registered in primary navigation or the authoritative Platform_09 workspace registry.'
            }
            actionLabel={fallbackPrimary ? `Go to ${fallbackPrimary.label}` : undefined}
            onAction={fallbackAction}
          />
        )}
      </AppShell>
    </ErrorBoundary>
  );
};

export default App;
