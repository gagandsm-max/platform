package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded read port for canonical {@link ExternalChangeFact} records scoped by tenant,
 * entity set, and investigation window (Platform_19 §3.8 & DF-OIV-001).
 */
public interface ChangeIntelligencePort {

    List<ExternalChangeFact> findRelevantChanges(
            UUID tenantId,
            Set<UUID> entityIds,
            Instant windowStart,
            Instant windowEnd,
            int limit
    );
}
