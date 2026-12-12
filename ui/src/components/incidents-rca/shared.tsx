import React, { useEffect, useMemo, useRef, useState } from 'react';
import type { CoreApiSession } from '../../platform/core-api-http';
import { readEntityName } from '../../platform/incident-rca-client';
import { ENTITY_NAME_LOADING } from '../../platform/incident-rca-vm';
import { isUuid } from '../../platform/metric-observations';

/** Same-app navigation that keeps the query string, then lets App re-resolve the route. */
export function navigateInApp(href: string): void {
  window.history.pushState({}, '', href);
  window.dispatchEvent(new PopStateEvent('popstate'));
}

export function replaceQuery(href: string): void {
  window.history.replaceState(window.history.state, '', href);
}

const ENTITY_NAME_LOOKUP_MAX = 40;
const ENTITY_NAME_LOOKUP_RETRIES = 2;

/** Successful display names shared across incident/RCA panels for the same browser document. */
const resolvedEntityNames = new Map<string, string>();

function entityNameCacheKey(tenantId: string, entityId: string): string {
  return `${tenantId.toLowerCase()}:${entityId.toLowerCase()}`;
}

/** Display names for entity IDs; IDs that cannot be read stay unnamed (never guessed). */
export function useEntityNames(
  session: CoreApiSession,
  tenantId: string,
  ids: readonly (string | null | undefined)[],
): Readonly<Record<string, string>> {
  const failed = useRef<Set<string>>(new Set());
  const [loaded, setLoaded] = useState<Readonly<Record<string, string>>>({});
  const [settled, setSettled] = useState(0);
  // Derive the key every render from id values (not array identity) so the effect is stable.
  const key = [...new Set(ids.filter((id): id is string => typeof id === 'string' && isUuid(id)).map((id) => id.toLowerCase()))]
    .sort()
    .join(',');

  useEffect(() => {
    failed.current.clear();
  }, [key, tenantId]);

  useEffect(() => {
    const wanted = key ? key.split(',') : [];
    const missing = wanted
      .filter((id) => !resolvedEntityNames.has(entityNameCacheKey(tenantId, id)) && !failed.current.has(id))
      .slice(0, ENTITY_NAME_LOOKUP_MAX);
    if (missing.length === 0) {
      const next: Record<string, string> = {};
      for (const id of wanted) {
        const name = resolvedEntityNames.get(entityNameCacheKey(tenantId, id));
        if (name) next[id] = name;
      }
      setLoaded(next);
      return undefined;
    }

    const controller = new AbortController();
    let cancelled = false;

    const publish = () => {
      const next: Record<string, string> = {};
      for (const id of wanted) {
        const name = resolvedEntityNames.get(entityNameCacheKey(tenantId, id));
        if (name) next[id] = name;
      }
      setLoaded(next);
      setSettled((n) => n + 1);
    };

    const load = async () => {
      let pending = missing;
      for (let attempt = 0; attempt <= ENTITY_NAME_LOOKUP_RETRIES && pending.length > 0; attempt += 1) {
        if (attempt > 0) {
          await new Promise((resolve) => setTimeout(resolve, 25 * attempt));
        }
        if (cancelled || controller.signal.aborted) return;
        const pairs = await Promise.all(
          pending.map(async (id) => [id, await readEntityName(session, tenantId, id, controller.signal)] as const),
        );
        if (cancelled || controller.signal.aborted) return;
        const still: string[] = [];
        for (const [id, name] of pairs) {
          if (name) resolvedEntityNames.set(entityNameCacheKey(tenantId, id), name);
          else still.push(id);
        }
        pending = still;
        publish();
      }
      if (cancelled || controller.signal.aborted) return;
      for (const id of pending) failed.current.add(id);
      publish();
    };

    void load();
    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [session, tenantId, key]);

  return useMemo(() => {
    const wanted = key ? key.split(',') : [];
    const withPending: Record<string, string> = { ...loaded };
    for (const id of wanted) {
      const resolved = resolvedEntityNames.get(entityNameCacheKey(tenantId, id));
      if (resolved) {
        withPending[id] = resolved;
      } else if (!failed.current.has(id)) {
        withPending[id] = ENTITY_NAME_LOADING;
      }
    }
    return withPending;
  }, [key, loaded, settled, tenantId]);
}

const FOCUSABLE = 'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

interface DialogProps {
  readonly titleId: string;
  readonly title: string;
  readonly onClose: () => void;
  readonly children: React.ReactNode;
  readonly testId?: string;
}

/** Modal dialog: focus moves inside, Tab is contained, Escape closes and focus returns to the opener. */
export const Dialog: React.FC<DialogProps> = ({ titleId, title, onClose, children, testId }) => {
  const panelRef = useRef<HTMLDivElement>(null);
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;

  useEffect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const first = panelRef.current?.querySelector<HTMLElement>('input:not([disabled]), select:not([disabled]), textarea:not([disabled])');
    (first ?? panelRef.current)?.focus();
    return () => {
      if (opener && opener.isConnected) opener.focus();
    };
  }, []);

  const onKeyDown = (event: React.KeyboardEvent) => {
    if (event.key === 'Escape') {
      event.stopPropagation();
      onCloseRef.current();
      return;
    }
    if (event.key !== 'Tab' || !panelRef.current) return;
    const items = [...panelRef.current.querySelectorAll<HTMLElement>(FOCUSABLE)];
    if (items.length === 0) return;
    const first = items[0];
    const last = items[items.length - 1];
    if (event.shiftKey && document.activeElement === first) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first.focus();
    }
  };

  return (
    <div className="incident-rca__overlay">
      <div
        ref={panelRef}
        className="incident-rca__dialog"
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        tabIndex={-1}
        onKeyDown={onKeyDown}
        data-testid={testId}
      >
        <h2 id={titleId} className="incident-rca__dialog-title">{title}</h2>
        {children}
      </div>
    </div>
  );
};

interface FieldProps {
  readonly id: string;
  readonly label: string;
  readonly error?: string;
  readonly hint?: string;
  readonly children: (aria: { id: string; 'aria-invalid'?: true; 'aria-describedby'?: string }) => React.ReactNode;
}

/** Label wraps only its text; hint and error are linked with aria-describedby. */
export const Field: React.FC<FieldProps> = ({ id, label, error, hint, children }) => {
  const describedBy = [hint ? `${id}-hint` : null, error ? `${id}-error` : null].filter(Boolean).join(' ') || undefined;
  return (
    <div className="incident-rca__field">
      <label htmlFor={id}>{label}</label>
      {children({ id, 'aria-invalid': error ? true : undefined, 'aria-describedby': describedBy })}
      {hint ? <span id={`${id}-hint`} className="incident-rca__hint">{hint}</span> : null}
      {error ? <span id={`${id}-error`} className="incident-rca__field-error">{error}</span> : null}
    </div>
  );
};

export const Reference: React.FC<{ readonly code: string | null | undefined }> = ({ code }) =>
  code ? <span className="incident-rca__reference">Reference: <code>{code}</code></span> : null;
