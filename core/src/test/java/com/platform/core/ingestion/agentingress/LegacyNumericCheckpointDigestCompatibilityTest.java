package com.platform.core.ingestion.agentingress;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.ingestion.dto.CanonicalObservation;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ChatGPT-authored diagnostic, not a product acceptance claim.
 * Run the identical file against frozen parent 3333d39ffa9731439d8d178ad63396de61d344a7
 * and candidate f33c953e7acaead53e28bda36f02be519871230c (or its unchanged integration).
 * The literal JSON is the parent CanonicalObservation record property order with
 * @JsonInclude(NON_NULL), ISO-8601 Instant, and per-attempt ingestTime excluded.
 * Its parent-runtime golden validity must pass before treating candidate failure
 * as confirmation. No expected value is generated from the candidate serializer.
 */
class LegacyNumericCheckpointDigestCompatibilityTest {
    private static final String LEGACY_STABLE_BATCH_JSON =
            "[{\"tenantId\":\"11111111-1111-1111-1111-111111111111\",\"entityId\":\"22222222-2222-2222-2222-222222222222\",\"metricId\":\"system.cpu.utilization\",\"sensorId\":\"sensor-infra-01\",\"timestamp\":\"2026-11-30T00:00:00Z\",\"value\":10.0,\"quality\":1,\"flags\":0,\"sequenceId\":\"11111111-1111-1111-1111-111111111111:sensor-infra-01:agent-01:1:10:0:system.cpu.utilization\",\"sourceProtocol\":\"AGENT_HOST\",\"sourceType\":\"AGENT\",\"agentId\":\"agent-01\",\"assignmentGeneration\":1,\"agentObservationId\":\"obs-01\",\"agentSourceSequence\":10,\"agentSourceRecordId\":\"record-01\",\"correlationId\":\"corr-01\"}]";
    private static final String LEGACY_OBSERVATION_SHA256 = "2391569ba6326757291ccd571d1dc8a9175dfe329b9ef208d04289c59904915c";

    @Test
    void frozenLegacyGoldenBytesAndSerializerShapeAreConsistent() throws Exception {
        assertEquals(LEGACY_OBSERVATION_SHA256,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(LEGACY_STABLE_BATCH_JSON.getBytes(StandardCharsets.UTF_8))));
        ObjectMapper mapper = mapper();
        CanonicalObservation observation = mapper.readValue(stableObservationJson(), CanonicalObservation.class);
        assertEquals(LEGACY_STABLE_BATCH_JSON, mapper.writeValueAsString(List.of(observation)),
                "An unlabelled observation must retain the frozen parent serialization shape");
    }

    @Test
    void actualCanonicalDigestRetainsPersistedLegacyCheckpointAcrossRetryTimes() throws Exception {
        ObjectMapper mapper = mapper();
        AgentIngestionValidator validator = new AgentIngestionValidator(mapper, null, null, null, null);
        CanonicalObservation firstAttempt = mapper.readValue(withIngestTime("2026-11-30T01:00:00Z"), CanonicalObservation.class);
        CanonicalObservation retryAttempt = mapper.readValue(withIngestTime("2026-11-30T02:00:00Z"), CanonicalObservation.class);
        assertEquals(LEGACY_OBSERVATION_SHA256, validator.canonicalBatchDigest(List.of(firstAttempt)),
                "Upgrade must preserve a numeric digest already persisted by the parent revision");
        assertEquals(LEGACY_OBSERVATION_SHA256, validator.canonicalBatchDigest(List.of(retryAttempt)),
                "Exact retry must compare equal to the same persisted parent digest");
    }

    private static String stableObservationJson() {
        return LEGACY_STABLE_BATCH_JSON.substring(1, LEGACY_STABLE_BATCH_JSON.length() - 1);
    }

    private static String withIngestTime(String instant) {
        String stable = stableObservationJson();
        return stable.substring(0, stable.length() - 1) + ",\"ingestTime\":\"" + instant + "\"}";
    }

    private static ObjectMapper mapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper;
    }
}
