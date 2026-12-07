/**
 * Effective commercial branding for customer-facing surfaces.
 * Defaults to the governed AmrudAi identity; licensed white-label overrides are not yet
 * supplied by any Core read, so none are accepted here.
 */

export const DEFAULT_BRAND_NAME = 'AmrudAi';

export type HeaderTone = 'light' | 'dark';

export interface EffectiveBrand {
  readonly name: string;
  readonly logoSrc: string;
  readonly logoAlt: string;
}

const LOGO_FOR_TONE: Readonly<Record<HeaderTone, string>> = {
  dark: '/brand/amrud_whi.png',
  light: '/brand/amrud_blk.png',
};

export function effectiveBrand(tone: HeaderTone): EffectiveBrand {
  return {
    name: DEFAULT_BRAND_NAME,
    logoSrc: LOGO_FOR_TONE[tone],
    logoAlt: `${DEFAULT_BRAND_NAME} logo`,
  };
}

export function documentTitle(page: string): string {
  return `${page} | ${DEFAULT_BRAND_NAME}`;
}
