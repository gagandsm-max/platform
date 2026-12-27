package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Immutable assignment identity key inside {@link ExportedBinding}. */
public record AssignmentKey(
        UUID entityId,
        String monitorDefinitionId,
        String protocol
) {
    private static final Set<String> PROTOCOLS = Set.of("SNMP", "ICMP");

    public AssignmentKey {
        Objects.requireNonNull(entityId, "entityId required");
        if (monitorDefinitionId == null || monitorDefinitionId.isBlank()) {
            throw new DomainException("ENG_EXPORT_INVALID", "monitorDefinitionId required");
        }
        if (protocol == null || !PROTOCOLS.contains(protocol)) {
            throw new DomainException("ENG_EXPORT_INVALID", "protocol must be SNMP or ICMP");
        }
    }
}
