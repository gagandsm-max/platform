package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record RcaRevision(
        UUID rcaId,
        UUID tenantId,
        int revisionNo,
        String outcome,
        Map<String, Object> likelyCause,
        String confidence,
        List<Map<String, Object>> hypotheses,
        List<String> supportingRefs,
        List<String> contradictingRefs,
        List<String> missingRefs,
        List<Map<String, Object>> impactedServiceRefs,
        String engineVersion,
        String ruleSetVersion,
        byte[] evidenceSetHash,
        Instant createdAt
) {
}
