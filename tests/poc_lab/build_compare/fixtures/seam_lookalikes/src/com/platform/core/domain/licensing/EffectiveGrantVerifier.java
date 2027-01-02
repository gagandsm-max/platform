package com.platform.core.domain.licensing;

/**
 * Minimal Java 21 look-alike of the real EffectiveGrantVerifier opt-in seam shape.
 * PACKAGE-PRIVATE boolean constructor is the engineering opt-in (not private).
 * Fixture only — not product code.
 */
public final class EffectiveGrantVerifier {
    private final boolean engineering;

    public EffectiveGrantVerifier() {
        this(false);
    }

    EffectiveGrantVerifier(boolean engineering) {
        this.engineering = engineering;
    }

    public boolean engineering() {
        return engineering;
    }
}
