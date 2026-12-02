package com.platform.core.ingestion.agentingress;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.agentcontrol.AgentControlRepository;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.IngestionMetrics;
import com.platform.core.ingestion.KafkaTelemetryProducer;
import com.platform.core.ingestion.agentingress.dto.AgentIngressRecord;
import com.platform.core.ingestion.agentingress.dto.AgentTelemetryBatchRequest;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import com.platform.core.persistence.EntityIdentifierRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real validator/service tests; persistence and Kafka are bounded mocks, not durability certification. */
class LegacyValidatedCheckpointReplayTest {
    private static final String LEGACY_SHA = "2391569ba6326757291ccd571d1dc8a9175dfe329b9ef208d04289c59904915c";
    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ENTITY = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID IDENTIFIER = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID RESERVATION = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID OWNER = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final String SENSOR = "sensor-infra-01";
    private static final String STREAM = "stream-00112233445566778899aabbccddeeff";
    private static final List<PendingCanonicalBindingV1> BINDINGS = List.of(
            new PendingCanonicalBindingV1(1, "agent-01", 1, "host-abc", IDENTIFIER, ENTITY, 1));

    private ObjectMapper mapper;
    private AgentIngestionValidator validator;
    private AgentIngestionService service;
    private AgentIngressWatermarkStore store;
    private KafkaTelemetryProducer kafka;
    private AgentControlRepository agents;
    private EntityIdentifierRepository identifiers;
    private X509Certificate certificate;
    private final SensorScope scope = new SensorScope(SENSOR, TENANT, null, Set.of(ENTITY), true);

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        agents = mock(AgentControlRepository.class);
        identifiers = mock(EntityIdentifierRepository.class);
        store = mock(AgentIngressWatermarkStore.class);
        kafka = mock(KafkaTelemetryProducer.class);
        certificate = mock(X509Certificate.class);
        SensorAuthorityResolver resolver = mock(SensorAuthorityResolver.class);
        when(resolver.resolve(certificate)).thenReturn(scope);
        IngestionMetrics metrics = new IngestionMetrics();
        validator = new AgentIngestionValidator(mapper, resolver, agents, identifiers, metrics);
        service = new AgentIngestionService(validator, store, kafka, metrics);
    }

    @Test
    void frozenLegacyUnlabelledCheckpointPublishesOriginalEffect() throws Exception {
        assertLegacyReplay(batch(Map.of(), false));
    }

    @Test
    void historicalIgnoredLabelsOutsideNewAllowlistRemainAbsentFromPublishedEffect() throws Exception {
        assertLegacyReplay(batch(Map.of("interface", "eth0", "legacy.freeform", "old-value"), false));
    }

    @Test
    void historicalIgnoredNonObjectLabelPayloadRetainsItsNumericEffect() throws Exception {
        AgentTelemetryBatchRequest request = batch(Map.of(), false);
        ObjectNode observation = (ObjectNode) request.records().get(0).records().get(0)
                .path("payload").path("observations").get(0);
        observation.put("labels", 7); // The parent ignored this field entirely.
        assertLegacyReplay(request);
    }

    @Test
    void mismatchedTenantReservationAndBindingCannotMatchLegacyCheckpoint() throws Exception {
        AgentTelemetryBatchRequest request = batch(Map.of(), false);
        UUID other = UUID.fromString("66666666-6666-6666-6666-666666666666");
        List<PendingCanonicalBindingV1> wrongBindings = List.of(new PendingCanonicalBindingV1(
                1, "agent-01", 1, "host-abc", IDENTIFIER, other, 1));
        List<String> wrongCheckpoints = List.of(
                CanonicalBindingDigest.combine(other, SENSOR, RESERVATION, LEGACY_SHA, BINDINGS),
                CanonicalBindingDigest.combine(TENANT, SENSOR, other, LEGACY_SHA, BINDINGS),
                CanonicalBindingDigest.combine(TENANT, SENSOR, RESERVATION, LEGACY_SHA, wrongBindings));
        for (String checkpoint : wrongCheckpoints) {
            reserveWithCheckpoint(request, checkpoint);
            IngestionException error = assertThrows(IngestionException.class, () -> ingest(request));
            assertEquals("ERR_AGENT_CANONICAL_DIGEST_MISMATCH", error.getCode());
        }
        verifyNoInteractions(kafka);
        verify(store, never()).claimPublisherLeaseExact(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void newLabelledCheckpointRetainsLabelsAndDoesNotChooseLegacyEffect() throws Exception {
        AgentTelemetryBatchRequest request = batch(Map.of("interface", "eth0"), false);
        var current = validator.extractValidatedBatch(request, scope, BINDINGS);
        String currentSha = validator.canonicalBatchDigest(current.observations(), current.counterObservations());
        assertNotEquals(LEGACY_SHA, currentSha);
        reserve(request, currentSha);
        assertEquals("ACCEPTED", ingest(request).status());
        ArgumentCaptor<TelemetryObservationBatch> emitted = ArgumentCaptor.forClass(TelemetryObservationBatch.class);
        verify(kafka).publishBatchTransactionally(emitted.capture());
        assertEquals(Map.of("interface", "eth0"), emitted.getValue().numericObservations().get(0).labels());
        verifyNoInteractions(agents, identifiers);
    }

    @Test
    void legacyNumericCheckpointCannotAuthorizeAddedCounter64Observation() throws Exception {
        AgentTelemetryBatchRequest request = batch(Map.of(), true);
        reserve(request, LEGACY_SHA);
        IngestionException error = assertThrows(IngestionException.class, () -> ingest(request));
        assertEquals("ERR_AGENT_CANONICAL_DIGEST_MISMATCH", error.getCode());
        verifyNoInteractions(kafka);
        verify(store, never()).claimPublisherLeaseExact(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void unrelatedDigestDoesNotBypassCurrentLabelValidation() throws Exception {
        AgentTelemetryBatchRequest request = batch(Map.of("legacy.freeform", "unapproved"), false);
        reserve(request, "f".repeat(64));
        IngestionException error = assertThrows(IngestionException.class, () -> ingest(request));
        assertEquals("ERR_AGENT_LABEL_KEY_REJECTED", error.getCode());
        verifyNoInteractions(kafka);
        verify(store, never()).claimPublisherLeaseExact(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void finalizeFailureAndRetryPublishTheSameLegacyEffectWithoutAddingLabels() throws Exception {
        AgentTelemetryBatchRequest request = batch(Map.of("interface", "eth0"), false);
        reserve(request, LEGACY_SHA);
        doThrow(new IllegalStateException("simulated PostgreSQL finalize failure")).doNothing()
                .when(store).finalizeReservedBatch(TENANT, SENSOR, STREAM, 1, 1,
                        request.checksum(), request.batchId(), request.correlationId(), OWNER, 1);
        assertThrows(IllegalStateException.class, () -> ingest(request));
        assertEquals("ACCEPTED", ingest(request).status());
        ArgumentCaptor<TelemetryObservationBatch> emitted = ArgumentCaptor.forClass(TelemetryObservationBatch.class);
        verify(kafka, times(2)).publishBatchTransactionally(emitted.capture());
        for (TelemetryObservationBatch replay : emitted.getAllValues()) {
            assertTrue(replay.counterObservations().isEmpty());
            assertEquals(1, replay.numericObservations().size());
            assertTrue(replay.numericObservations().get(0).labels().isEmpty());
            assertEquals(LEGACY_SHA, validator.canonicalBatchDigest(replay.numericObservations()));
        }
        verify(store).releasePublisherLease(TENANT, SENSOR, STREAM, 1, 1,
                request.checksum(), request.batchId(), request.correlationId(), OWNER, 1);
        verifyNoInteractions(agents, identifiers);
    }

    private void assertLegacyReplay(AgentTelemetryBatchRequest request) throws Exception {
        reserve(request, LEGACY_SHA);
        assertEquals("ACCEPTED", ingest(request).status());
        ArgumentCaptor<TelemetryObservationBatch> emitted = ArgumentCaptor.forClass(TelemetryObservationBatch.class);
        verify(kafka).publishBatchTransactionally(emitted.capture());
        assertTrue(emitted.getValue().counterObservations().isEmpty());
        assertEquals(1, emitted.getValue().numericObservations().size());
        assertTrue(emitted.getValue().numericObservations().get(0).labels().isEmpty());
        assertEquals(LEGACY_SHA, validator.canonicalBatchDigest(emitted.getValue().numericObservations()));
        verifyNoInteractions(agents, identifiers);
    }

    private void reserve(AgentTelemetryBatchRequest request, String observationSha) throws Exception {
        reserveWithCheckpoint(request,
                CanonicalBindingDigest.combine(TENANT, SENSOR, RESERVATION, observationSha, BINDINGS));
    }

    private void reserveWithCheckpoint(AgentTelemetryBatchRequest request, String checkpoint) throws Exception {
        String rawSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsBytes(request)));
        when(store.reserveBatchWithBody(TENANT, SENSOR, STREAM, 1, 1, request.checksum(), request.batchId(),
                request.correlationId(), rawSha)).thenReturn(ReplayReservation.retryPending(0, RESERVATION,
                        "AUTHORITY_VALIDATED", BINDINGS, checkpoint));
        when(store.claimPublisherLeaseExact(TENANT, SENSOR, STREAM, 1, 1, request.checksum(), request.batchId(),
                request.correlationId(), rawSha, RESERVATION)).thenReturn(PublisherClaimResult.claimed(OWNER, 1));
    }

    private com.platform.core.ingestion.agentingress.dto.AgentTelemetryAckResponse ingest(
            AgentTelemetryBatchRequest request) throws Exception {
        return service.ingestAgentTelemetry(mapper.writeValueAsBytes(request), request, request.batchId(), certificate);
    }

    private AgentTelemetryBatchRequest batch(Map<String, String> labels, boolean includeCounter) throws Exception {
        ObjectNode observation = mapper.createObjectNode();
        observation.put("observationId", "obs-01").put("metricKey", "system.cpu.utilization")
                .put("value", 10.0).put("observedAt", "2026-11-30T00:00:00Z").put("hostId", "host-abc");
        if (!labels.isEmpty()) observation.set("labels", mapper.valueToTree(labels));
        ObjectNode payload = mapper.createObjectNode();
        payload.put("hostId", "host-abc").put("collectedAt", "2026-11-30T00:00:00Z");
        var observations = payload.putArray("observations");
        observations.add(observation);
        if (includeCounter) {
            ObjectNode counter = mapper.createObjectNode();
            counter.put("observationId", "counter-01").put("metricKey", "system.network.rx.bytes")
                    .put("observationKind", "COUNTER64").put("counterValue", "18446744073709551615")
                    .put("observedAt", "2026-11-30T00:00:00Z").put("hostId", "host-abc");
            observations.add(counter);
        }
        ObjectNode delivery = mapper.createObjectNode();
        delivery.put("sequence", 10).put("id", "record-01").put("checksum", "a".repeat(64));
        delivery.set("payload", payload);
        AgentIngressRecord ingress = new AgentIngressRecord(1, "ingress-1", TENANT.toString(), "agent-01",
                SENSOR, 1, 10, 10, "agent-batch-1", "corr-01", null, null, List.of(delivery));
        return new AgentTelemetryBatchRequest(2, SENSOR, STREAM, "batch-1", 1, 1, 1,
                AgentIngestionValidator.calculateStableChecksum(List.of(ingress)), "corr-batch", List.of(ingress));
    }
}
