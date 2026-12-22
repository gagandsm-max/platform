package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** WP-F1 contract (Founder decision 12 Dec 2026): optional recovery_stability_count, default behaviour unchanged. */
class EvaluationCadenceRecoveryStabilityContractTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void absentFieldIsOmittedFromJsonAndDefaultsToOne() throws Exception {
        EvaluationCadenceV1 c = new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300);
        String json = mapper.writeValueAsString(c);
        assertFalse(json.contains("recovery_stability_count"), json);
        assertEquals(1, c.effectiveRecoveryStabilityCount());
        assertEquals(1, mapper.readValue(json, EvaluationCadenceV1.class).effectiveRecoveryStabilityCount());
    }

    @Test
    void configuredFieldRoundTripsAndIsEffective() throws Exception {
        String json = "{\"mode\":\"FIXED_INTERVAL\",\"interval_seconds\":60,\"max_staleness_seconds\":300,"
                + "\"recovery_stability_count\":3}";
        EvaluationCadenceV1 c = mapper.readValue(json, EvaluationCadenceV1.class);
        assertEquals(3, c.recoveryStabilityCount());
        assertEquals(3, c.effectiveRecoveryStabilityCount());
        assertEquals(3, mapper.readValue(mapper.writeValueAsString(c), EvaluationCadenceV1.class).recoveryStabilityCount());
    }

    @Test
    void nonPositiveValueFallsBackToOneEffectively() {
        assertEquals(1, new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300, 0).effectiveRecoveryStabilityCount());
    }
}
