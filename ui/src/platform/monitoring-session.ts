/**
 * Optional injected monitoring transport.
 * Absence means the workflow stays unavailable. FOUNDATION_ACCESS is not read here.
 */

import { EvidenceClass, MonitoringSession } from './entity-monitoring.js';

interface SessionHolder {
  evidenceClass?: unknown;
  transport?: unknown;
}

export function readMonitoringSession(): MonitoringSession | null {
  const holder = (globalThis as { __platformMonitoringSession?: SessionHolder }).__platformMonitoringSession;
  if (!holder || typeof holder.transport !== 'function') {
    return null;
  }
  if (holder.evidenceClass !== 'CONTROLLED_FIXTURE' && holder.evidenceClass !== 'LIVE_AUTHORIZED_CORE') {
    return null;
  }
  const evidenceClass: EvidenceClass = holder.evidenceClass;
  return {
    evidenceClass,
    transport: holder.transport as MonitoringSession['transport'],
  };
}
