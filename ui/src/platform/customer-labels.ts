/**
 * Customer-facing wording for Core quality codes. Raw codes remain available to diagnostic
 * detail views; the primary experience never shows them.
 */

const COVERAGE: Readonly<Record<string, string>> = {
  UNEVALUATED: 'Not yet evaluated',
  NONE: 'No evidence',
  PARTIAL: 'Partial',
  FULL: 'Complete',
  COMPLETE: 'Complete',
};

const FRESHNESS: Readonly<Record<string, string>> = {
  FRESH: 'Up to date',
  STALE: 'Out of date',
  MISSING: 'No recent data',
  UNEVALUATED: 'Not yet evaluated',
  UNKNOWN: 'Unknown',
};

const REASONS: Readonly<Record<string, string>> = {
  STORAGE_ONLY_NO_EVALUATION: 'Stored alerts only; alert rules have not evaluated them yet',
  EMPTY_STORAGE_NO_EVALUATION: 'No stored alerts; alert rules have not run yet',
  ALERT_EVIDENCE_UNAVAILABLE: 'Alert evidence is not available',
  HEALTH_GRID_UNAVAILABLE: 'Per-device health could not be loaded',
};

/** Sentence-case a code such as PENDING_PREFLIGHT -> "Pending preflight". */
export function codeLabel(code: string | null | undefined): string {
  if (!code) {
    return 'Not reported';
  }
  const words = code.replace(/[_\s]+/g, ' ').trim().toLowerCase();
  return words.length === 0 ? 'Not reported' : words.charAt(0).toUpperCase() + words.slice(1);
}

const lookup = (table: Readonly<Record<string, string>>, code: string | null | undefined): string =>
  code && Object.prototype.hasOwnProperty.call(table, code) ? table[code] : codeLabel(code);

export const coverageLabel = (code: string | null | undefined): string => lookup(COVERAGE, code);
export const freshnessLabel = (code: string | null | undefined): string => lookup(FRESHNESS, code);
export const qualityReasonLabel = (code: string | null | undefined): string => lookup(REASONS, code);
