package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.util.Objects;
import java.util.UUID;

/** Immutable persisted plan binding row inside an active engineering context revision. */
public record PlanBindingSpec(
        String bindingId,
        UUID entityId,
        String sensorId,
        UUID profileId,
        long profileVersion,
        String profileDigestSha256,
        String planSha256,
        String desiredControlChecksum,
        String desiredRecurringChecksum,
        int multiplicity,
        String exclusivityGroup,
        String coexistenceGroup,
        String credentialProfileRef,
        String assignmentIdPin
) {
    public PlanBindingSpec {
        if (bindingId == null || bindingId.isBlank() || bindingId.length() > 128) {
            throw new DomainException("ENG_CONTEXT_INVALID", "bindingId invalid");
        }
        Objects.requireNonNull(entityId, "entityId required");
        if (sensorId == null || sensorId.isBlank() || sensorId.length() > 128) {
            throw new DomainException("ENG_CONTEXT_INVALID", "sensorId invalid");
        }
        Objects.requireNonNull(profileId, "profileId required");
        if (profileVersion < 1) {
            throw new DomainException("ENG_CONTEXT_INVALID", "profileVersion must be positive");
        }
        requireHex64(profileDigestSha256, "profileDigestSha256");
        requireHex64(planSha256, "planSha256");
        requireHex64(desiredControlChecksum, "desiredControlChecksum");
        requireHex64(desiredRecurringChecksum, "desiredRecurringChecksum");
        if (multiplicity != 1) {
            throw new DomainException("ENG_CONTEXT_INVALID", "multiplicity must equal 1");
        }
        if (exclusivityGroup == null || exclusivityGroup.isBlank()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "exclusivityGroup required");
        }
        if (coexistenceGroup == null || coexistenceGroup.isBlank()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "coexistenceGroup required");
        }
        credentialProfileRef = credentialProfileRef == null ? "" : credentialProfileRef;
        if (credentialProfileRef.length() > 256) {
            throw new DomainException("ENG_CONTEXT_INVALID", "credentialProfileRef exceeds 256 chars");
        }
        if (assignmentIdPin != null && (assignmentIdPin.isBlank() || assignmentIdPin.length() > 128)) {
            throw new DomainException("ENG_CONTEXT_INVALID", "assignmentIdPin when present must be non-blank <= 128 chars");
        }
    }

    private static void requireHex64(String v, String name) {
        if (v == null || !v.matches("^[0-9a-f]{64}$")) {
            throw new DomainException("ENG_CONTEXT_INVALID", name + " must be 64-hex lowercase");
        }
    }
}
