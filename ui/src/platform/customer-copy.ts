/**
 * Internal engineering identifiers that must not appear in customer-visible copy.
 * Machine-readable codes belong in data-* attributes, logs and support diagnostics.
 */

const INTERNAL_COPY_PATTERNS: readonly { readonly id: string; readonly pattern: RegExp }[] = [
  { id: 'foundation-access', pattern: /FOUNDATION_ACCESS/ },
  { id: 'mother-reference-doc', pattern: /\bPlatform_\d{2}\b/ },
  { id: 'section-sign', pattern: /§/ },
  { id: 'mother-reference', pattern: /Mother Reference/i },
  { id: 'binding-only', pattern: /binding-only/i },
  { id: 'operation-id', pattern: /\bOP-[A-Z]{2,}(?:-[A-Z]+)*\b/ },
  { id: 'table-name', pattern: /\balert_current\b/ },
  { id: 'capability-enum', pattern: /\bPENDING_BACKEND\b/ },
  { id: 'foundation', pattern: /\bfoundation\b/i },
  { id: 'declaration-only', pattern: /declaration-only/i },
  { id: 'issue-ref', pattern: /\bIssue #\d+/i },
  { id: 'build-ref', pattern: /\bBUILD-\d{3}\b/ },
  { id: 'ui-code', pattern: /\bUI-\d{3}\b/ },
  { id: 'live-qualification', pattern: /live qualification/i },
  { id: 'presentation-internal', pattern: /\bpresentation (?:preview|context|roles|scope|only)\b/i },
  { id: 'data-state-provider', pattern: /data-state provider/i },
];

export function findInternalJargon(text: string): string[] {
  return INTERNAL_COPY_PATTERNS.filter(({ pattern }) => pattern.test(text)).map(({ id }) => id);
}
