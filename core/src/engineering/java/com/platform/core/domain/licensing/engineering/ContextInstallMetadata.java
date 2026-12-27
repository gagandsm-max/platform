package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Additional governed metadata supplied when installing or superseding an engineering context
 * revision without altering the strict {@code POC_LAB_APPROVAL_CONTEXT_V1} parser contract.
 */
public record ContextInstallMetadata(
        UUID contextUuid,
        Long expectedCurrentRevision,
        long approvedGeneration,
        String approvedDesiredChecksum,
        Instant c4ValidUntilOverride,
        Instant resourceObservationValidUntilOverride,
        Map<String, BindingPinOverride> bindingPins
) {
    public record BindingPinOverride(String credentialProfileRef, String assignmentIdPin) {
        public BindingPinOverride {
            credentialProfileRef = credentialProfileRef == null ? "" : credentialProfileRef;
            if (assignmentIdPin != null && assignmentIdPin.isBlank()) {
                throw new DomainException("ENG_CONTEXT_INVALID", "assignmentIdPin when present cannot be blank");
            }
        }
    }

    public ContextInstallMetadata {
        Objects.requireNonNull(contextUuid, "contextUuid required");
        if (expectedCurrentRevision != null && expectedCurrentRevision < 0) {
            throw new DomainException("ENG_CONTEXT_INVALID", "expectedCurrentRevision must be >= 0");
        }
        if (approvedGeneration < 0) {
            throw new DomainException("ENG_CONTEXT_INVALID", "approvedGeneration must be nonnegative int64");
        }
        if (approvedDesiredChecksum == null || !approvedDesiredChecksum.matches("^[0-9a-f]{64}$")) {
            throw new DomainException("ENG_CONTEXT_INVALID", "approvedDesiredChecksum must be 64-hex lowercase");
        }
        bindingPins = bindingPins == null ? Map.of() : Map.copyOf(bindingPins);
    }

    public BindingPinOverride pinFor(String bindingId) {
        return bindingPins.getOrDefault(bindingId, new BindingPinOverride("", null));
    }
}
