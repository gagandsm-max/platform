/**
 * Customer wording for alert lifecycle, maintenance and suppression outcomes.
 * Raw Core codes and permission names only appear as secondary technical detail.
 * A failed or unconfirmed mutation is never described as applied.
 */

import type { CoreFailure } from './core-api-http.js';
import { codeLabel } from './customer-labels.js';

export type OperationKind =
  | 'acknowledge' | 'assign' | 'note' | 'resolve' | 'close' | 'mute' | 'unmute' | 'bulk-acknowledge'
  | 'maintenance-create' | 'maintenance-preview' | 'maintenance-cancel' | 'maintenance-end-early'
  | 'suppression-create' | 'suppression-enable' | 'suppression-disable';

interface OperationMeta {
  /** What the user tried, as the object of "could not …". */
  readonly attempt: string;
  /** What the account needs permission to do. */
  readonly permissionTo: string;
  /** Core permission evaluated for the route (AuthorizationRouteMapper). */
  readonly permission: string;
  readonly subject: 'alert' | 'maintenance window' | 'suppression rule' | 'alerts';
}

export const OPERATIONS: Readonly<Record<OperationKind, OperationMeta>> = {
  acknowledge: { attempt: 'acknowledge this alert', permissionTo: 'acknowledge alerts', permission: 'alerts.ack', subject: 'alert' },
  assign: { attempt: 'assign this alert', permissionTo: 'assign alerts', permission: 'alerts.assign', subject: 'alert' },
  note: { attempt: 'add this note', permissionTo: 'add notes to alerts', permission: 'alerts.note', subject: 'alert' },
  resolve: { attempt: 'resolve this alert', permissionTo: 'resolve or close alerts', permission: 'alerts.close', subject: 'alert' },
  close: { attempt: 'close this alert', permissionTo: 'resolve or close alerts', permission: 'alerts.close', subject: 'alert' },
  mute: { attempt: 'mute this alert', permissionTo: 'mute alerts', permission: 'alerts.mute', subject: 'alert' },
  unmute: { attempt: 'unmute this alert', permissionTo: 'mute alerts', permission: 'alerts.mute', subject: 'alert' },
  'bulk-acknowledge': { attempt: 'acknowledge the selected alerts', permissionTo: 'acknowledge alerts', permission: 'alerts.ack', subject: 'alerts' },
  'maintenance-create': { attempt: 'create this maintenance window', permissionTo: 'manage maintenance windows', permission: 'maintenance.manage', subject: 'maintenance window' },
  'maintenance-preview': { attempt: 'preview the affected entities', permissionTo: 'manage maintenance windows', permission: 'maintenance.manage', subject: 'maintenance window' },
  'maintenance-cancel': { attempt: 'cancel this maintenance window', permissionTo: 'manage maintenance windows', permission: 'maintenance.manage', subject: 'maintenance window' },
  'maintenance-end-early': { attempt: 'end this maintenance window early', permissionTo: 'manage maintenance windows', permission: 'maintenance.manage', subject: 'maintenance window' },
  'suppression-create': { attempt: 'create this suppression rule', permissionTo: 'manage alert policies and suppression rules', permission: 'policy.manage', subject: 'suppression rule' },
  'suppression-enable': { attempt: 'enable this suppression rule', permissionTo: 'manage alert policies and suppression rules', permission: 'policy.manage', subject: 'suppression rule' },
  'suppression-disable': { attempt: 'disable this suppression rule', permissionTo: 'manage alert policies and suppression rules', permission: 'policy.manage', subject: 'suppression rule' },
};

const NOT_FOUND_CODES = new Set(['ALERT_NOT_FOUND', 'MAINTENANCE_WINDOW_NOT_FOUND', 'SUPPRESSION_RULE_NOT_FOUND']);

export interface FailureCopy {
  readonly title: string;
  readonly message: string;
  /** The caller should re-read the record so the screen shows current server state. */
  readonly reload: boolean;
  /** False only when the request may have reached the Core and its result is unknown. */
  readonly definitelyNotApplied: boolean;
  readonly technical: string;
}

export function technicalReference(failure: CoreFailure, operation: OperationKind): string {
  const parts: string[] = [];
  if (failure.httpStatus !== null) parts.push(`HTTP ${failure.httpStatus}`);
  if (failure.code) parts.push(failure.code);
  if (failure.correlationId) parts.push(`correlation ${failure.correlationId}`);
  for (const [field, message] of Object.entries(failure.fieldErrors)) parts.push(`${field}: ${message}`);
  parts.push(...failure.issues);
  parts.push(`required permission ${OPERATIONS[operation].permission}`);
  return parts.join(' · ');
}

export function operationFailureCopy(failure: CoreFailure, operation: OperationKind): FailureCopy {
  const meta = OPERATIONS[operation];
  const technical = technicalReference(failure, operation);
  const notApplied = (title: string, message: string, reload = false): FailureCopy =>
    ({ title, message, reload, definitelyNotApplied: true, technical });
  switch (failure.kind) {
    case 'invalid-input':
      return notApplied('Not sent', `Nothing was sent. ${failure.issues.join('. ')}.`);
    case 'validation':
      return notApplied('Not applied', `The Core rejected the request, so nothing was changed. Check the details and try again.`);
    case 'stale':
      return notApplied('Not applied — changed by someone else',
        `This ${meta.subject} changed after you opened it, so nothing was applied. The latest version has been reloaded; review it and try again.`, true);
    case 'unauthenticated':
      return notApplied('Not applied — session ended', 'Your session has ended, so nothing was changed. Sign in again and retry.');
    case 'forbidden':
      return notApplied('Not applied — permission required',
        `Your account is not permitted to ${meta.permissionTo}, so nothing was changed. Ask an administrator for access.`);
    case 'not-found':
      if (failure.code && NOT_FOUND_CODES.has(failure.code)) {
        return notApplied('Not applied — no longer exists', `This ${meta.subject} no longer exists, so nothing was changed.`, true);
      }
      if (operation === 'unmute') {
        return notApplied('Not applied — the alert is still muted',
          'Unmuting is not reachable from your browser on this Core yet, or your account may not be permitted to mute alerts. The mute stays in place until it expires or is removed another way.');
      }
      return notApplied('Not applied — not available',
        `Your Core did not accept this action from your browser session, so nothing was changed. It may not be enabled on this Core yet, or your account may not be permitted to ${meta.permissionTo}.`);
    case 'rejected':
    case 'conflict':
      if (failure.code === 'ALERT_CLOSED') {
        return notApplied('Not applied — alert is closed',
          'This alert is already closed. Closed alerts cannot be changed, so nothing was applied. The latest version has been reloaded.', true);
      }
      if (failure.code === 'INVALID_TRANSITION') {
        return notApplied('Not applied', `This change is not allowed from the ${meta.subject}'s current state, so nothing was applied. The latest version has been reloaded.`, true);
      }
      return notApplied('Not applied', `The Core refused to ${meta.attempt}, so nothing was changed.`, true);
    case 'unavailable':
      if (failure.httpStatus === null || failure.httpStatus >= 500 && failure.httpStatus !== 503) {
        return {
          title: 'Result unknown',
          message: `The Core did not answer, so we cannot confirm whether it was able to ${meta.attempt}. Reload to see the current state before trying again.`,
          reload: true,
          definitelyNotApplied: false,
          technical,
        };
      }
      return notApplied('Not applied — temporarily unavailable', `The Core is temporarily unable to ${meta.attempt}, so nothing was changed. Try again shortly.`);
    case 'invalid-response':
      return {
        title: 'Result unknown',
        message: `The Core answered, but its response could not be verified, so we cannot confirm whether it was able to ${meta.attempt}. Reload to see the current state.`,
        reload: true,
        definitelyNotApplied: false,
        technical,
      };
  }
}

const LIFECYCLE_LABELS: Readonly<Record<string, string>> = {
  NEW: 'New',
  ASSIGNED: 'Assigned',
  ACKNOWLEDGED: 'Acknowledged',
  INVESTIGATING: 'Investigating',
  MONITORING_RECOVERY: 'Monitoring recovery',
  RESOLVED: 'Resolved',
  CLOSED: 'Closed',
};

export const lifecycleLabel = (state: string | null | undefined): string =>
  (state && Object.prototype.hasOwnProperty.call(LIFECYCLE_LABELS, state) ? LIFECYCLE_LABELS[state] : codeLabel(state));

const OVERLAY_LABELS: Readonly<Record<string, string>> = {
  MUTED: 'Muted',
  SUPPRESSED_MAINTENANCE: 'Suppressed by maintenance',
  SUPPRESSED_DEPENDENCY: 'Suppressed by upstream dependency',
};

export const overlayLabel = (flag: string): string =>
  (Object.prototype.hasOwnProperty.call(OVERLAY_LABELS, flag) ? OVERLAY_LABELS[flag] : codeLabel(flag));

export const EFFECT_LABELS: Readonly<Record<string, string>> = {
  SUPPRESS_NOTIFICATIONS: 'Suppress notifications',
  SUPPRESS_ALERTING: 'Suppress alerting',
  EXPECTED_STATE: 'Expected state',
};

/** AlertGenerationService currently handles both suppression effects the same way. */
export const EFFECT_HINTS: Readonly<Record<string, string>> = {
  SUPPRESS_NOTIFICATIONS: 'Alerts from in-scope entities are still evaluated and marked as suppressed by maintenance. This Core currently handles this the same way as Suppress alerting.',
  SUPPRESS_ALERTING: 'Alerts from in-scope entities are still evaluated and marked as suppressed by maintenance.',
  EXPECTED_STATE: 'Failures on in-scope entities are recorded as an expected state rather than an outage.',
};

export const effectLabel = (effect: string): string => EFFECT_LABELS[effect] ?? codeLabel(effect);

export const WINDOW_STATE_LABELS: Readonly<Record<string, string>> = {
  SCHEDULED: 'Scheduled',
  ACTIVE: 'Active',
  ENDED: 'Ended',
  CANCELLED: 'Cancelled',
  EXPIRED: 'Expired',
};

export const windowStateLabel = (state: string): string => WINDOW_STATE_LABELS[state] ?? codeLabel(state);

export const SCOPE_KIND_LABELS: Readonly<Record<string, string>> = {
  TENANT: 'Whole tenant',
  ENTITY: 'One entity',
  SITE: 'One site',
  GROUP: 'One group',
};

export const SUPPRESSION_TYPE_LABELS: Readonly<Record<string, string>> = {
  DEPENDENCY: 'Dependency (suppress downstream of a failing upstream)',
  DEDUP: 'Deduplication',
  FLAP: 'Flap damping',
};

/**
 * The Core currently applies only enabled dependency rules during evaluation
 * (AlertGenerationService); other types are stored but not yet evaluated.
 */
export const suppressionTypeApplied = (type: string): boolean => type === 'DEPENDENCY';

export interface LifecycleEventView {
  readonly summary: string;
  readonly detail: string | null;
}

export function describeLifecycleEvent(event: { fromState: string; toState: string; reason: string | null }): LifecycleEventView {
  const summary = event.fromState === event.toState
    ? `Updated while ${lifecycleLabel(event.toState).toLowerCase()}`
    : `${lifecycleLabel(event.fromState)} → ${lifecycleLabel(event.toState)}`;
  return { summary, detail: event.reason && event.reason.trim().length > 0 ? event.reason : null };
}

/** Success copy that states the server's resulting state, including explicit no-ops. */
export function actionSuccessCopy(
  operation: Extract<OperationKind, 'acknowledge' | 'assign' | 'note' | 'resolve' | 'close' | 'mute' | 'unmute'>,
  result: { lifecycleState: string; overlayFlags: readonly string[]; version: number; assigneeRef: string | null },
  noChange: boolean,
): { title: string; message: string } {
  const state = lifecycleLabel(result.lifecycleState);
  const muted = result.overlayFlags.includes('MUTED');
  const tail = `The Core reports this alert as ${state}${muted ? ', muted' : ''} (version ${result.version}).`;
  if (noChange) {
    return {
      title: 'Already in effect — nothing changed',
      message: `The alert was already ${state.toLowerCase()}, so the Core made no change. ${tail}`,
    };
  }
  const titles: Record<typeof operation, string> = {
    acknowledge: 'Acknowledged',
    assign: `Assigned to ${result.assigneeRef ?? 'the requested assignee'}`,
    note: 'Note added',
    resolve: 'Resolved',
    close: 'Closed',
    mute: 'Muted',
    unmute: 'Unmuted',
  };
  return { title: titles[operation], message: tail };
}
