/** Accessible-name-safe field wiring: errors are linked by aria-describedby and flagged aria-invalid. */
export function fieldWiring(prefix: string, issues: Readonly<Record<string, string | undefined>>) {
  const errorId = (field: string) => `${prefix}-${field}-error`;
  return {
    a11y: (field: string, required: boolean, hintId?: string) => {
      const describedBy = [hintId, issues[field] ? errorId(field) : null].filter(Boolean).join(' ');
      return {
        'aria-required': required ? true : undefined,
        'aria-invalid': issues[field] ? true : undefined,
        'aria-describedby': describedBy || undefined,
      } as const;
    },
    error: (field: string) => (issues[field]
      ? <span id={errorId(field)} className="provisioning__field-error">{issues[field]}</span>
      : null),
  };
}

export function focusFirstInvalid(form: HTMLFormElement | null, fallback: HTMLElement | null): void {
  setTimeout(() => (form?.querySelector<HTMLElement>('[aria-invalid="true"]') ?? fallback)?.focus(), 0);
}

/**
 * Hands verified bytes to the browser's save flow through a short-lived object URL.
 * Nothing is written to storage and the URL is revoked as soon as the save starts.
 */
export function saveArtifact(bytes: ArrayBuffer, mediaType: string, filename: string): void {
  const url = URL.createObjectURL(new Blob([bytes], { type: mediaType }));
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename;
  anchor.rel = 'noopener';
  anchor.hidden = true;
  document.body.appendChild(anchor);
  try {
    anchor.click();
  } finally {
    anchor.remove();
    setTimeout(() => URL.revokeObjectURL(url), 0);
  }
}
