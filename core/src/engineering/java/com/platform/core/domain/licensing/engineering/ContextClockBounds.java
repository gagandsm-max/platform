package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Context-only expiry and freshness bounds carried by {@link ContextHandle}.
 * Commercial entitlement grace remains governed by {@code EntitlementAdmissionService};
 * context bounds enforce zero grace.
 */
public record ContextClockBounds(
        Instant issuedUtc,
        Instant expiresUtc,
        Instant clockVerifiedUntil,
        Instant activeTrustKeysValidUntil,
        Instant c4ValidUntil,
        Instant resourceObservationValidUntil,
        Instant effectiveValidUntil
) {
    public ContextClockBounds {
        issuedUtc = truncMicros(Objects.requireNonNull(issuedUtc, "issuedUtc required"));
        expiresUtc = truncMicros(Objects.requireNonNull(expiresUtc, "expiresUtc required"));
        clockVerifiedUntil = truncMicros(Objects.requireNonNull(clockVerifiedUntil, "clockVerifiedUntil required"));
        activeTrustKeysValidUntil = truncMicros(Objects.requireNonNull(activeTrustKeysValidUntil, "activeTrustKeysValidUntil required"));
        c4ValidUntil = truncMicros(Objects.requireNonNull(c4ValidUntil, "c4ValidUntil required"));
        resourceObservationValidUntil = truncMicros(Objects.requireNonNull(resourceObservationValidUntil, "resourceObservationValidUntil required"));
        effectiveValidUntil = truncMicros(Objects.requireNonNull(effectiveValidUntil, "effectiveValidUntil required"));
        Instant expectedMin = minOf(expiresUtc, clockVerifiedUntil, activeTrustKeysValidUntil, c4ValidUntil, resourceObservationValidUntil);
        if (!effectiveValidUntil.equals(expectedMin)) {
            throw new DomainException("ENG_CONTEXT_INVALID", "effectiveValidUntil must equal min of all context bounds");
        }
    }

    public static ContextClockBounds of(
            Instant issuedUtc,
            Instant expiresUtc,
            Instant clockVerifiedUntil,
            Instant activeTrustKeysValidUntil,
            Instant c4ValidUntil,
            Instant resourceObservationValidUntil
    ) {
        Instant obs = resourceObservationValidUntil != null ? resourceObservationValidUntil : c4ValidUntil;
        Instant min = minOf(
                truncMicros(expiresUtc),
                truncMicros(clockVerifiedUntil),
                truncMicros(activeTrustKeysValidUntil),
                truncMicros(c4ValidUntil),
                truncMicros(obs)
        );
        return new ContextClockBounds(issuedUtc, expiresUtc, clockVerifiedUntil, activeTrustKeysValidUntil, c4ValidUntil, obs, min);
    }

    private static Instant truncMicros(Instant ts) {
        return ts.truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant minOf(Instant a, Instant... rest) {
        Instant cur = a;
        for (Instant next : rest) {
            if (next.isBefore(cur)) {
                cur = next;
            }
        }
        return cur;
    }
}
