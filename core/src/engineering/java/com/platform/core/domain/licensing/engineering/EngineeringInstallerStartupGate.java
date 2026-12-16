package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EffectiveGrantVerifier;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Three-fact startup-only boundary check for engineering installer invocations.
 * Requires compiled engineering variant, explicit startup switch (never hot reload),
 * and the exact Core profile set {dev, identity, poc-engineering}.
 */
public final class EngineeringInstallerStartupGate {
    public static final String EXPECTED_ENGINEERING_TYPE = "application/vnd.amrudai.licence.engineering.grant.v2+jws";

    private EngineeringInstallerStartupGate() {}

    public static void requireReady(
            Collection<String> activeProfiles,
            boolean engineeringStartupEnabled,
            boolean runtimeHotReloadAttempt
    ) {
        if (!EXPECTED_ENGINEERING_TYPE.equals(EffectiveGrantVerifier.TYPE)) {
            throw new DomainException("LICENCE_PROFILE_DENIED", "Installer requires compiled engineering build");
        }
        if (runtimeHotReloadAttempt || !engineeringStartupEnabled) {
            throw new DomainException("LICENCE_PROFILE_DENIED", "Explicit startup-only engineering switch required; hot reload forbidden");
        }
        if (activeProfiles == null) {
            throw new DomainException("LICENCE_PROFILE_DENIED", "Active Spring profiles required");
        }
        Set<String> normalized = new HashSet<>();
        for (String p : activeProfiles) {
            if (p != null && !p.isBlank()) {
                normalized.add(p.trim());
            }
        }
        if (!LabApprovalContext.REQUIRED_PROFILES.equals(normalized)) {
            throw new DomainException(
                    "LICENCE_PROFILE_DENIED",
                    "Exact profile set {dev, identity, poc-engineering} required; got " + normalized
            );
        }
    }
}
