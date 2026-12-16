/**
 * Effective commercial branding for customer-facing surfaces.
 * Defaults to the governed AmrudAi identity; licensed white-label overrides are not yet
 * supplied by any Core read, so none are accepted here.
 */

export const DEFAULT_BRAND_NAME = 'AmrudAi';

export type HeaderTone = 'light' | 'dark';

export interface EffectiveBrand {
  readonly name: string;
  /** Compact transparent mark for the application header. */
  readonly logoSrc: string;
  /** Full lockup (mark, wordmark, tagline) for large surfaces and generated PDF reports. */
  readonly lockupSrc: string;
  readonly logoAlt: string;
}

/**
 * Chosen by rendered contrast, not filename: amrud_blk.png renders white text on black and
 * amrud_whi.png renders dark text on white. Header marks are alpha-keyed crops of those lockups.
 */
const ASSETS_FOR_TONE: Readonly<Record<HeaderTone, { readonly logoSrc: string; readonly lockupSrc: string }>> = {
  dark: { logoSrc: '/brand/amrud_mark_on_dark.png', lockupSrc: '/brand/amrud_blk.png' },
  light: { logoSrc: '/brand/amrud_mark_on_light.png', lockupSrc: '/brand/amrud_whi.png' },
};

export function effectiveBrand(tone: HeaderTone): EffectiveBrand {
  return {
    name: DEFAULT_BRAND_NAME,
    ...ASSETS_FOR_TONE[tone],
    logoAlt: `${DEFAULT_BRAND_NAME} logo`,
  };
}

export function documentTitle(page: string): string {
  return `${page} | ${DEFAULT_BRAND_NAME}`;
}
