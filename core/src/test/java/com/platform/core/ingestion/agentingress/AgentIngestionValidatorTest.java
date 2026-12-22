package com.platform.core.ingestion.agentingress;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.agentcontrol.AgentAssignmentStatus;
import com.platform.core.agentcontrol.AgentControlRepository;
import com.platform.core.agentcontrol.AgentSensorAssignment;
import com.platform.core.agentcontrol.EntityAgentBinding;
import com.platform.core.domain.inventory.EntityIdentifier;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.IngestionMetrics;
import com.platform.core.ingestion.KafkaTelemetryProducer;
import com.platform.core.ingestion.agentingress.dto.AgentIngressRecord;
import com.platform.core.ingestion.agentingress.dto.AgentTelemetryAckResponse;
import com.platform.core.ingestion.agentingress.dto.AgentTelemetryBatchRequest;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import com.platform.core.persistence.EntityIdentifierRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentIngestionValidatorTest {

    private static final String STREAM = "stream-00112233445566778899aabbccddeeff";

    private ObjectMapper objectMapper;
    private AgentControlRepository agentRepo;
    private EntityIdentifierRepository identifierRepo;
    private AgentIngestionValidator validator;
    private IngestionMetrics metrics;

    private final UUID tenantId = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private final UUID entityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000011");
    private final SensorScope scope = new SensorScope("sensor-infra-01", tenantId, null, Set.of(entityId), true);

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().findAndRegisterModules();
        agentRepo = mock(AgentControlRepository.class);
        identifierRepo = mock(EntityIdentifierRepository.class);
        metrics = new IngestionMetrics();
        validator = new AgentIngestionValidator(
                objectMapper, null, agentRepo, identifierRepo, metrics
        );
    }

    private AgentIngressRecord sampleRecord(long ingressSeq, String acceptingSensor, long generation) throws Exception {
        return sampleRecordWithAcceptedAt(ingressSeq, acceptingSensor, generation, "2026-09-11T10:00:00Z");
    }

    private AgentIngressRecord sampleRecordWithAcceptedAt(
            long ingressSeq, String acceptingSensor, long generation, String acceptedAt
    ) throws Exception {
        String payload = """
                {"hostId":"host-abc","collectedAt":"2026-09-11T10:00:00Z","observations":[{
                  "observationId":"obs-1","metricKey":"cpu.util","value":42.5,"unit":"%",
                  "observedAt":"2026-09-11T10:00:00Z","hostId":"host-abc"
                }]}
                """;
        JsonNode delivery = objectMapper.readTree("""
                {"sequence":10,"id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        return new AgentIngressRecord(
                ingressSeq, "ingress-" + ingressSeq, tenantId.toString(), "agent-1",
                acceptingSensor, generation, 10, 10, "agent-batch-1", "corr-1",
                acceptedAt,
                acceptedAt == null ? null : new com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1(
                        objectMapper.valueToTree(1), acceptedAt, "QUALIFIED",
                        objectMapper.valueToTree(0), objectMapper.valueToTree(0),
                        "TEST_CLOCK", "sensor-instance-1", objectMapper.valueToTree(ingressSeq)),
                List.of(delivery)
        );
    }

    private AgentTelemetryBatchRequest batchWith(AgentIngressRecord record, String sensorId) throws Exception {
        String checksum = AgentIngestionValidator.calculateStableChecksum(List.of(record));
        return new AgentTelemetryBatchRequest(
                2, sensorId, STREAM, "batch-1", record.sensorIngressSequence(), record.sensorIngressSequence(),
                1, checksum, "corr-batch", List.of(record)
        );
    }

    private AgentIngressRecord withEvidence(AgentIngressRecord record,
            com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1 evidence) {
        return new AgentIngressRecord(record.sensorIngressSequence(), record.sensorIngressRecordId(),
                record.tenantId(), record.agentId(), record.acceptingSensorId(),
                record.assignmentGeneration(), record.agentFirstSequence(), record.agentLastSequence(),
                record.agentBatchId(), record.correlationId(), record.acceptedAt(), evidence, record.records());
    }

    private com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1 qualifiedEvidence(
            String acceptedAt, long sequence, JsonNode maxError, JsonNode syncAge) {
        return new com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1(
                objectMapper.valueToTree(1), acceptedAt, "QUALIFIED", maxError, syncAge,
                "TEST_CLOCK", "sensor-instance-1", objectMapper.valueToTree(sequence));
    }

    @Test
    void nestedDeliveryOutsideDeclaredRangeRejectedBeforeReservation() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        ((ObjectNode) record.records().get(0)).put("checksum", "a".repeat(64));
        AgentTelemetryBatchRequest control = batchWith(record, "sensor-infra-01");
        assertDoesNotThrow(() -> validator.validateImmutableBatch(
                objectMapper.writeValueAsBytes(control), control, scope));

        // Header declares [10,10]; nested record now declares sequence 11.
        ((ObjectNode) record.records().get(0)).put("sequence", 11L);
        AgentTelemetryBatchRequest mismatch = batchWith(record, "sensor-infra-01");
        IngestionException failure = assertThrows(IngestionException.class,
                () -> validator.validateImmutableBatch(
                        objectMapper.writeValueAsBytes(mismatch), mismatch, scope));
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatus());
        assertEquals("ERR_AGENT_DELIVERY_SEQUENCE_INVALID", failure.getCode());
        verifyNoInteractions(agentRepo, identifierRepo);
    }

    @Test
    void nestedDeliveryGapDuplicateAndNonIntegralRejected() throws Exception {
        String payload = """
                {"hostId":"host-abc","collectedAt":"2026-09-11T10:00:00Z","observations":[{
                  "observationId":"obs-1","metricKey":"cpu.util","value":42.5,"unit":"%",
                  "observedAt":"2026-09-11T10:00:00Z","hostId":"host-abc"
                }]}
                """;
        JsonNode d10 = objectMapper.readTree("""
                {"sequence":10,"id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        JsonNode d12 = objectMapper.readTree("""
                {"sequence":12,"id":"rec-12","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"def","payload":%s}
                """.formatted(payload));
        // Header [10,11] with nested 10 then 12: count matches, order/gap fails.
        AgentIngressRecord gap = new AgentIngressRecord(
                1, "ingress-1", tenantId.toString(), "agent-1",
                "sensor-infra-01", 1, 10, 11, "agent-batch-1", "corr-1",
                "2026-09-11T10:00:00Z",
                qualifiedEvidence("2026-09-11T10:00:00Z", 1, objectMapper.valueToTree(0),
                        objectMapper.valueToTree(0)),
                List.of(d10, d12));
        AgentTelemetryBatchRequest gapBatch = batchWith(gap, "sensor-infra-01");
        IngestionException gapEx = assertThrows(IngestionException.class,
                () -> validator.validateImmutableBatch(
                        objectMapper.writeValueAsBytes(gapBatch), gapBatch, scope));
        assertEquals("ERR_AGENT_DELIVERY_SEQUENCE_INVALID", gapEx.getCode());

        JsonNode textSeq = objectMapper.readTree("""
                {"sequence":"10","id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        AgentIngressRecord text = new AgentIngressRecord(
                1, "ingress-1", tenantId.toString(), "agent-1",
                "sensor-infra-01", 1, 10, 10, "agent-batch-1", "corr-1",
                "2026-09-11T10:00:00Z",
                qualifiedEvidence("2026-09-11T10:00:00Z", 1, objectMapper.valueToTree(0),
                        objectMapper.valueToTree(0)),
                List.of(textSeq));
        AgentTelemetryBatchRequest textBatch = batchWith(text, "sensor-infra-01");
        IngestionException textEx = assertThrows(IngestionException.class,
                () -> validator.validateImmutableBatch(
                        objectMapper.writeValueAsBytes(textBatch), textBatch, scope));
        assertEquals("ERR_AGENT_DELIVERY_SEQUENCE_INVALID", textEx.getCode());
        verifyNoInteractions(agentRepo, identifierRepo);
    }

    @Test
    void nestedDeliveryContiguousMultiRecordAccepted() throws Exception {
        String payload = """
                {"hostId":"host-abc","collectedAt":"2026-09-11T10:00:00Z","observations":[{
                  "observationId":"obs-1","metricKey":"cpu.util","value":42.5,"unit":"%",
                  "observedAt":"2026-09-11T10:00:00Z","hostId":"host-abc"
                }]}
                """;
        JsonNode d10 = objectMapper.readTree("""
                {"sequence":10,"id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        JsonNode d11 = objectMapper.readTree("""
                {"sequence":11,"id":"rec-11","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"def","payload":%s}
                """.formatted(payload));
        AgentIngressRecord multi = new AgentIngressRecord(
                1, "ingress-1", tenantId.toString(), "agent-1",
                "sensor-infra-01", 1, 10, 11, "agent-batch-1", "corr-1",
                "2026-09-11T10:00:00Z",
                qualifiedEvidence("2026-09-11T10:00:00Z", 1, objectMapper.valueToTree(0),
                        objectMapper.valueToTree(0)),
                List.of(d10, d11));
        AgentTelemetryBatchRequest batch = batchWith(multi, "sensor-infra-01");
        assertDoesNotThrow(() -> validator.validateImmutableBatch(
                objectMapper.writeValueAsBytes(batch), batch, scope));
        verifyNoInteractions(agentRepo, identifierRepo);
    }

    @Test
    void qualifiedAcceptanceRejectsMalformedAndUnboundedClockNumbers() throws Exception {
        AgentIngressRecord base = sampleRecord(1, "sensor-infra-01", 1);
        JsonNode zero = objectMapper.valueToTree(0);
        List<JsonNode[]> invalid = List.of(
                new JsonNode[]{objectMapper.valueToTree(-1), zero},
                new JsonNode[]{zero, objectMapper.valueToTree(-1)},
                new JsonNode[]{objectMapper.valueToTree(5001), zero},
                new JsonNode[]{zero, objectMapper.valueToTree(300001)},
                new JsonNode[]{null, zero},
                new JsonNode[]{zero, null},
                new JsonNode[]{objectMapper.valueToTree("1"), zero},
                new JsonNode[]{objectMapper.valueToTree(1.5), zero},
                new JsonNode[]{objectMapper.readTree("9223372036854775808"), zero});
        for (JsonNode[] values : invalid) {
            AgentIngressRecord record = withEvidence(base,
                    qualifiedEvidence(base.acceptedAt(), 1, values[0], values[1]));
            IngestionException failure = assertThrows(IngestionException.class, () ->
                    validator.validateImmutableBatch(new byte[0], batchWith(record, "sensor-infra-01"), scope));
            assertEquals("ERR_SENSOR_ACCEPTANCE_EVIDENCE_INVALID", failure.getCode());
        }
        verifyNoInteractions(agentRepo);
    }

    @Test
    void qualifiedAcceptanceAcceptsInclusiveClockBoundBounds() throws Exception {
        // PASSING_PARAMETERS / campaign: clock_max_error_ms 0..5000; clock_sync_age_ms 0..300000.
        AgentIngressRecord base = sampleRecord(1, "sensor-infra-01", 1);
        for (JsonNode[] values : List.of(
                new JsonNode[]{objectMapper.valueToTree(0), objectMapper.valueToTree(0)},
                new JsonNode[]{objectMapper.valueToTree(5000), objectMapper.valueToTree(300000)})) {
            AgentIngressRecord record = withEvidence(base,
                    qualifiedEvidence(base.acceptedAt(), 1, values[0], values[1]));
            assertDoesNotThrow(() -> validator.validateImmutableBatch(
                    objectMapper.writeValueAsBytes(batchWith(record, "sensor-infra-01")),
                    batchWith(record, "sensor-infra-01"), scope));
        }
        verifyNoInteractions(agentRepo, identifierRepo);
    }

    @Test
    void qualifiedIntervalOneMillisecondOverlapAndNegativeErrorCannotPassRevocation() throws Exception {
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T10:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(UUID.randomUUID(), tenantId,
                        "agent-1", "sensor-infra-01", 2, AgentAssignmentStatus.REVOKED,
                        created, created, revoked)));
        AgentIngressRecord overlapBase = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2,
                "2026-09-11T09:59:59.999Z");
        AgentIngressRecord overlap = withEvidence(overlapBase, qualifiedEvidence(overlapBase.acceptedAt(), 1,
                objectMapper.valueToTree(1), objectMapper.valueToTree(0)));
        AgentTelemetryBatchRequest overlapBatch = batchWith(overlap, "sensor-infra-01");
        IngestionException overlapFailure = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract(new byte[0], overlapBatch, scope));
        assertEquals("ERR_AGENT_AUTHORITY_ORDER_UNCERTAIN", overlapFailure.getCode());

        AgentIngressRecord attackBase = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2,
                "2026-09-11T10:00:01Z");
        AgentIngressRecord attack = withEvidence(attackBase, qualifiedEvidence(attackBase.acceptedAt(), 1,
                objectMapper.valueToTree(-1000), objectMapper.valueToTree(0)));
        AgentTelemetryBatchRequest attackBatch = batchWith(attack, "sensor-infra-01");
        IngestionException attackFailure = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract(new byte[0], attackBatch, scope));
        assertEquals("ERR_SENSOR_ACCEPTANCE_EVIDENCE_INVALID", attackFailure.getCode());
    }

    @Test
    void qualifiedAcceptanceRejectsTimestampArithmeticOverflow() throws Exception {
        for (String acceptedAt : List.of(Instant.MAX.toString(), Instant.MIN.toString())) {
            AgentIngressRecord base = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 1, acceptedAt);
            AgentIngressRecord record = withEvidence(base, qualifiedEvidence(acceptedAt, 1,
                    objectMapper.valueToTree(1), objectMapper.valueToTree(0)));
            IngestionException failure = assertThrows(IngestionException.class, () ->
                    validator.validateImmutableBatch(new byte[0], batchWith(record, "sensor-infra-01"), scope));
            assertEquals("ERR_SENSOR_ACCEPTANCE_EVIDENCE_INVALID", failure.getCode());
        }
    }

    private void stubAssignment(long generation, String sensorId) {
        when(agentRepo.findAssignmentByGeneration(eq(tenantId), eq("agent-1"), eq(generation)))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", sensorId, generation,
                        AgentAssignmentStatus.ACTIVE, Instant.now(), Instant.now(), null
                )));
    }

    private void stubEntity() {
        when(agentRepo.findActiveEntityBinding(tenantId, "agent-1"))
                .thenReturn(Optional.of(new EntityAgentBinding(tenantId, entityId, "agent-1",
                        "a".repeat(64), "host-abc", "linux", Instant.now(), Instant.now(), "ACTIVE", 1)));
        when(identifierRepo.findByResolutionKey(
                tenantId, "platform.agent", "HOST_ID", "host-abc"
        )).thenReturn(Optional.of(new EntityIdentifier(
                UUID.fromString("018f0e0a-0000-7000-8000-000000000020"), tenantId, entityId,
                "HOST_ID", "platform.agent", "host-abc", BigDecimal.ONE,
                Instant.parse("2026-01-01T00:00:00Z"), Instant.now()
        )));
    }

    private void stubHistoricalEntity() {
        when(identifierRepo.findHistoricalBinding(eq(tenantId), eq("platform.agent"), eq("HOST_ID"),
                eq("host-abc"), any(), any())).thenReturn(Optional.of(
                new EntityIdentifierRepository.HistoricalBinding(
                        UUID.fromString("018f0e0a-0000-7000-8000-000000000020"), entityId, 1,
                        Instant.parse("2026-01-01T00:00:00Z"), null,
                        "ENTITY_IDENTIFIER_WRITE_V021")));
        when(agentRepo.findHistoricalAgentEntityBinding(eq(tenantId), eq("agent-1"), any(), any()))
                .thenReturn(Optional.of(new AgentControlRepository.HistoricalAgentBinding(
                        entityId, "a".repeat(64), 1, "ACTIVE", 1,
                        Instant.parse("2026-01-01T00:00:00Z"), null,
                        "ENTITY_AGENT_BINDING_WRITE_V022")));
    }

    @Test
    void knownConflictingHostRejectedBeforeReservationAndPublication() throws Exception {
        UUID otherEntity = UUID.fromString("018f0e0a-0000-7000-8000-000000000022");
        when(identifierRepo.findByResolutionKey(tenantId, "platform.agent", "HOST_ID", "host-other"))
                .thenReturn(Optional.of(new EntityIdentifier(UUID.randomUUID(), tenantId, otherEntity,
                        "HOST_ID", "platform.agent", "host-other", BigDecimal.ONE, Instant.now(), Instant.now())));
        when(identifierRepo.hasConflictingHostEvidence(eq(tenantId), eq(entityId), anyList())).thenReturn(true);
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        ObjectNode payload = record.records().get(0).path("payload").deepCopy();
        payload.put("hostId", "host-other");
        assertRejectedBeforeCoreAck(List.of(withPayload(record, payload)),
                "ERR_AGENT_IDENTITY_CONFLICT", HttpStatus.CONFLICT);
    }

    @Test
    void conflictingObservationCannotHideBehindValidCollectionHost() throws Exception {
        when(identifierRepo.findByResolutionKey(tenantId, "platform.agent", "HOST_ID", "host-other"))
                .thenReturn(Optional.of(new EntityIdentifier(UUID.randomUUID(), tenantId, UUID.randomUUID(),
                        "HOST_ID", "platform.agent", "host-other", BigDecimal.ONE, Instant.now(), Instant.now())));
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        ObjectNode payload = record.records().get(0).path("payload").deepCopy();
        ((ObjectNode) payload.path("observations").get(0)).put("hostId", "host-other");
        when(identifierRepo.hasConflictingHostEvidence(eq(tenantId), eq(entityId), anyList())).thenReturn(true);
        assertRejectedBeforeCoreAck(List.of(withPayload(record, payload)),
                "ERR_AGENT_IDENTITY_CONFLICT", HttpStatus.CONFLICT);
    }

    @Test
    void unknownHostAndForgedEntityCannotChangeCanonicalBinding() throws Exception {
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        ObjectNode payload = record.records().get(0).path("payload").deepCopy();
        payload.put("hostId", "new-dhcp-host").put("entityId", UUID.randomUUID().toString());
        ((ObjectNode) payload.path("observations").get(0))
                .put("hostId", "new-dhcp-host").put("entityId", UUID.randomUUID().toString());
        IngestionException failure = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract(new byte[0],
                        batchWith(withPayload(record, payload), "sensor-infra-01"), scope));
        assertEquals("ERR_AGENT_ENTITY_IDENTIFIER_UNPROVEN", failure.getCode());
        verify(agentRepo).findActiveEntityBinding(tenantId, "agent-1");
        verify(agentRepo).findAssignmentByGeneration(tenantId, "agent-1", 1);
        verifyNoMoreInteractions(agentRepo);
    }

    @Test
    void manyDistinctHostClaimsUseOneBoundedQueryNotPerObservationQueries() throws Exception {
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        var record = sampleRecord(1, "sensor-infra-01", 1);
        ObjectNode payload = record.records().get(0).path("payload").deepCopy();
        var original = payload.path("observations").get(0).deepCopy();
        var items = payload.putArray("observations");
        for (int i = 0; i < 128; i++) {
            items.add(((ObjectNode) original.deepCopy()).put("hostId", "unknown-" + i));
        }
        IngestionException failure = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract(new byte[0],
                        batchWith(withPayload(record, payload), "sensor-infra-01"), scope));
        assertEquals("ERR_AGENT_IDENTITY_CONFLICT", failure.getCode());
        verifyNoMoreInteractions(identifierRepo);
    }

    @Test
    void missingActiveBindingFailsClosedEvenWhenHostResolves() throws Exception {
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        when(agentRepo.findActiveEntityBinding(tenantId, "agent-1")).thenReturn(Optional.empty());
        var batch = batchWith(sampleRecord(1, "sensor-infra-01", 1), "sensor-infra-01");
        var ex = assertThrows(IngestionException.class,
                () -> validator.validateAndExtract(new byte[0], batch, scope));
        assertEquals("ERR_AGENT_ENTITY_BINDING_INACTIVE", ex.getCode());
        verifyNoInteractions(identifierRepo);
    }

    // Deliberately unsupported logical evidence, not an approved BUILD-016 wire schema.
    private JsonNode processNetworkPayload(boolean withHostId) throws Exception {
        JsonNode payload = objectMapper.readTree("""
                {"evidenceType":"ProcessNetworkEvidence","schemaVersion":1,
                 "sourceProvenance":"agent.linux.process_network.ebpf",
                 "bucketStartAt":"2026-09-11T10:00:00Z",
                 "bucketEndAt":"2026-09-11T10:00:30Z",
                 "workload":{"serviceName":"nginx.service"},
                 "remoteIP":"192.0.2.10","remotePort":443,"protocol":"TCP",
                 "bytesTx":1024,"quality":"COMPLETE"}
                """);
        if (withHostId) {
            ((ObjectNode) payload).put("hostId", "host-abc");
        }
        return payload;
    }

    private AgentIngressRecord withPayload(AgentIngressRecord scalar, JsonNode payload) {
        JsonNode delivery = scalar.records().get(0).deepCopy();
        ((ObjectNode) delivery).set("payload", payload);
        return new AgentIngressRecord(
                scalar.sensorIngressSequence(), scalar.sensorIngressRecordId(), scalar.tenantId(), scalar.agentId(),
                scalar.acceptingSensorId(), scalar.assignmentGeneration(), scalar.agentFirstSequence(),
                scalar.agentLastSequence(), scalar.agentBatchId(), scalar.correlationId(), scalar.acceptedAt(),
                List.of(delivery)
        );
    }

    private void assertRejectedBeforeCoreAck(List<AgentIngressRecord> records, String code) throws Exception {
        assertRejectedBeforeCoreAck(records, code, HttpStatus.BAD_REQUEST);
    }

    private void assertRejectedBeforeCoreAck(List<AgentIngressRecord> records, String code,
                                            HttpStatus status) throws Exception {
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        AgentTelemetryBatchRequest batch = new AgentTelemetryBatchRequest(
                2, "sensor-infra-01", STREAM, "batch-1", 1, records.size(), records.size(),
                AgentIngestionValidator.calculateStableChecksum(records), "corr-batch", records
        );
        SensorAuthorityResolver authority = mock(SensorAuthorityResolver.class);
        X509Certificate cert = mock(X509Certificate.class);
        when(authority.resolve(cert)).thenReturn(scope);
        AgentIngestionValidator realValidator = new AgentIngestionValidator(
                objectMapper, authority, agentRepo, identifierRepo, metrics
        );
        AgentIngressWatermarkStore watermarks = mock(AgentIngressWatermarkStore.class);
        KafkaTelemetryProducer kafka = mock(KafkaTelemetryProducer.class);
        AgentIngestionService service = new AgentIngestionService(realValidator, watermarks, kafka, metrics);
        byte[] rawBody = objectMapper.writeValueAsBytes(batch);
        UUID pendingReservationId = UUID.randomUUID();

        when(watermarks.reserveBatchWithBody(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0, pendingReservationId));
        when(watermarks.checkpointAuthority(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(call -> ((java.util.function.Supplier<AgentIngressWatermarkStore.AuthorityCheckpoint>)
                        call.getArgument(10)).get());
        when(watermarks.releaseUnpublishedPending(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), eq(pendingReservationId)))
                .thenReturn(true);
        if ("ERR_AGENT_IDENTITY_CONFLICT".equals(code)) {
            UUID dispositionId = UUID.randomUUID();
            when(watermarks.terminallyRejectIdentityConflict(any(), anyString(), anyString(), anyLong(),
                    anyString(), anyString(), anyString(), any(), any(), any()))
                    .thenReturn(ReplayReservation.terminallyRejected(0, 1,
                            dispositionId, code));
            AgentTelemetryAckResponse result = service.ingestAgentTelemetry(
                    rawBody, batch, batch.batchId(), cert);
            assertEquals("TERMINALLY_REJECTED", result.status());
            assertEquals(dispositionId, result.dispositionId());
        } else {
            IngestionException ex = assertThrows(IngestionException.class, () ->
                    service.ingestAgentTelemetry(rawBody, batch, batch.batchId(), cert));
            assertEquals(code, ex.getCode());
            assertEquals(status, ex.getStatus());
            verify(watermarks).releaseUnpublishedPending(any(), anyString(), anyString(), anyLong(),
                    anyLong(), anyString(), anyString(), anyString(), anyString(), eq(pendingReservationId));
        }

        verify(authority).resolve(cert);
        verify(agentRepo, atLeastOnce()).findAssignmentByGeneration(tenantId, "agent-1", 1);
        verify(watermarks).reserveBatchWithBody(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString());
        verifyNoInteractions(kafka);
    }

    @Test
    void typedProcessNetworkWithoutHostIdRejectedBeforeCoreAck() throws Exception {
        assertRejectedBeforeCoreAck(List.of(withPayload(
                sampleRecord(1, "sensor-infra-01", 1), processNetworkPayload(false)
        )), "ERR_AGENT_IDENTITY_CONFLICT", HttpStatus.CONFLICT);
        verifyNoInteractions(identifierRepo);
    }

    @Test
    void typedProcessNetworkWithResolvedHostButNoObservationsRejectedBeforeCoreAck() throws Exception {
        assertRejectedBeforeCoreAck(List.of(withPayload(
                sampleRecord(1, "sensor-infra-01", 1), processNetworkPayload(true)
        )), "ERR_NON_NUMERIC_RECORD");
        verify(identifierRepo, times(2)).findByResolutionKey(tenantId, "platform.agent", "HOST_ID", "host-abc");
    }

    @Test
    void typedProcessNetworkWithEmptyObservationsRejectedBeforeCoreAck() throws Exception {
        JsonNode typed = processNetworkPayload(true);
        ((ObjectNode) typed).putArray("observations");
        assertRejectedBeforeCoreAck(List.of(withPayload(
                sampleRecord(1, "sensor-infra-01", 1), typed
        )), "ERR_NON_NUMERIC_RECORD");
    }

    @Test
    void typedObjectCannotMasqueradeAsNumericObservation() throws Exception {
        JsonNode payload = objectMapper.readTree("""
                {"hostId":"host-abc","observations":[{
                 "metricKey":"process.network","observedAt":"2026-09-11T10:00:00Z"}]}
                """);
        ((ObjectNode) payload.path("observations").get(0))
                .set("value", processNetworkPayload(true));
        assertRejectedBeforeCoreAck(List.of(withPayload(
                sampleRecord(1, "sensor-infra-01", 1), payload
        )), "ERR_NON_NUMERIC_RECORD");
    }

    @Test
    void mixedScalarThenTypedIngressRejectsWholeBatchBeforeCoreAck() throws Exception {
        assertRejectedBeforeCoreAck(List.of(
                sampleRecord(1, "sensor-infra-01", 1),
                withPayload(sampleRecord(2, "sensor-infra-01", 1), processNetworkPayload(true))
        ), "ERR_NON_NUMERIC_RECORD");
    }

    @Test
    void mixedTypedThenScalarIngressRejectsWholeBatchBeforeCoreAck() throws Exception {
        assertRejectedBeforeCoreAck(List.of(
                withPayload(sampleRecord(1, "sensor-infra-01", 1), processNetworkPayload(true)),
                sampleRecord(2, "sensor-infra-01", 1)
        ), "ERR_NON_NUMERIC_RECORD");
    }

    @Test
    void mixedScalarAndTypedDeliveriesInsideOneIngressRejectBeforeCoreAck() throws Exception {
        AgentIngressRecord scalar = sampleRecord(1, "sensor-infra-01", 1);
        JsonNode typedDelivery = withPayload(scalar, processNetworkPayload(true)).records().get(0);
        ((ObjectNode) typedDelivery).put("sequence", 11).put("id", "rec-11");
        AgentIngressRecord mixed = new AgentIngressRecord(
                scalar.sensorIngressSequence(), scalar.sensorIngressRecordId(), scalar.tenantId(), scalar.agentId(),
                scalar.acceptingSensorId(), scalar.assignmentGeneration(), 10, 11,
                scalar.agentBatchId(), scalar.correlationId(), scalar.acceptedAt(),
                List.of(scalar.records().get(0), typedDelivery)
        );
        assertRejectedBeforeCoreAck(List.of(mixed), "ERR_NON_NUMERIC_RECORD");
    }

    @Test
    void scalarCollectionWithTypedSiblingCurrentlyAcksOnlyScalarSemantics() throws Exception {
        // Existing extraction ignores unrecognized collection fields. Document this
        // unsafe future-enablement shortcut rather than asserting an invented rejection.
        AgentIngressRecord scalar = sampleRecord(1, "sensor-infra-01", 1);
        JsonNode payload = scalar.records().get(0).path("payload").deepCopy();
        ((ObjectNode) payload).set("processNetworkEvidence", processNetworkPayload(true));
        AgentTelemetryBatchRequest batch = batchWith(withPayload(scalar, payload), "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        SensorAuthorityResolver authority = mock(SensorAuthorityResolver.class);
        X509Certificate cert = mock(X509Certificate.class);
        when(authority.resolve(cert)).thenReturn(scope);
        AgentIngestionValidator realValidator = new AgentIngestionValidator(
                objectMapper, authority, agentRepo, identifierRepo, metrics
        );
        AgentIngressWatermarkStore watermarks = mock(AgentIngressWatermarkStore.class);
        KafkaTelemetryProducer kafka = mock(KafkaTelemetryProducer.class);
        UUID owner = UUID.fromString("018f0e0a-0000-7000-8000-00000000beef");
        when(watermarks.reserveBatchWithBody(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0, UUID.randomUUID()));
        when(watermarks.checkpointAuthority(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(call -> ((java.util.function.Supplier<AgentIngressWatermarkStore.AuthorityCheckpoint>)
                        call.getArgument(10)).get());
        when(watermarks.claimPublisherLeaseExact(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(PublisherClaimResult.claimed(owner, 1L));
        AgentIngestionService service = new AgentIngestionService(realValidator, watermarks, kafka, metrics);

        var ack = service.ingestAgentTelemetry(objectMapper.writeValueAsBytes(batch), batch, batch.batchId(), cert);
        assertEquals("ACCEPTED", ack.status());
        assertEquals(1L, ack.acceptedThroughIngressSequence());
        var published = org.mockito.ArgumentCaptor.forClass(TelemetryObservationBatch.class);
        verify(kafka).publishBatchTransactionally(published.capture());
        assertEquals(1, published.getValue().numericObservations().size());
        assertTrue(published.getValue().counterObservations().isEmpty());
        assertEquals("cpu.util", published.getValue().numericObservations().get(0).metricId());
        assertEquals(42.5, published.getValue().numericObservations().get(0).value());
        verify(watermarks).finalizeReservedBatch(tenantId, "sensor-infra-01", STREAM, 1L, 1L,
                batch.checksum(), batch.batchId(), batch.correlationId(), owner, 1L);
    }

    @Test
    void authorityMismatchFailClosed() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-other", 1);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-other");
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AUTH_IDENTITY_MISMATCH", ex.getCode());
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void acceptingSensorMismatchFailClosed() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-other", 1);
        // Batch sensor matches scope, but acceptingSensorId does not
        String checksum = AgentIngestionValidator.calculateStableChecksum(List.of(record));
        AgentTelemetryBatchRequest batch = new AgentTelemetryBatchRequest(
                2, "sensor-infra-01", STREAM, "batch-1", 1, 1, 1, checksum, "corr", List.of(record)
        );
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AUTH_IDENTITY_MISMATCH", ex.getCode());
    }

    @Test
    void unknownGenerationFailClosed() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 99);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 99)).thenReturn(Optional.empty());
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AGENT_ASSIGNMENT_UNKNOWN", ex.getCode());
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void historicalRevokedGenerationAccepted() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T11:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", "sensor-infra-01", 2L,
                        AgentAssignmentStatus.REVOKED, created, created, revoked
                )));
        stubEntity();
        stubHistoricalEntity();
        List<CanonicalObservation> obs = validator.validateAndExtract("{}".getBytes(), batch, scope);
        assertEquals(1, obs.size());
        assertEquals("AGENT_HOST", obs.get(0).sourceProtocol());
        assertEquals("AGENT", obs.get(0).sourceType());
        assertEquals("agent-1", obs.get(0).agentId());
        assertEquals(2L, obs.get(0).assignmentGeneration());
        assertEquals(entityId.toString(), obs.get(0).entityId());
        assertTrue(obs.get(0).sequenceId().contains("agent-1:2:10:0:cpu.util"));
    }

    @Test
    void legacyRevokedAssignmentWithinAcceptanceIntervalCheckpointsOriginalEntity() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T11:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(UUID.randomUUID(), tenantId,
                        "agent-1", "sensor-infra-01", 2, AgentAssignmentStatus.REVOKED,
                        created, created, revoked)));
        when(agentRepo.findActiveEntityBinding(tenantId, "agent-1"))
                .thenReturn(Optional.of(new EntityAgentBinding(tenantId, entityId, "agent-1",
                        "a".repeat(64), "host-abc", "linux", created, revoked, "ACTIVE", 1)));
        stubEntity();
        when(identifierRepo.findHistoricalBinding(eq(tenantId), eq("platform.agent"), eq("HOST_ID"),
                eq("host-abc"), any(), any())).thenReturn(Optional.of(
                new EntityIdentifierRepository.HistoricalBinding(
                        UUID.fromString("018f0e0a-0000-7000-8000-000000000021"), entityId, 7,
                        created, revoked, "ENTITY_IDENTIFIER_WRITE_V021")));
        when(agentRepo.findHistoricalAgentEntityBinding(eq(tenantId), eq("agent-1"), any(), any()))
                .thenReturn(Optional.of(new AgentControlRepository.HistoricalAgentBinding(
                        entityId, "a".repeat(64), 3, "ACTIVE", 1, created, revoked,
                        "ENTITY_AGENT_BINDING_WRITE_V022")));
        AgentIngestionValidator.ValidatedBatch validated = validator.validateLegacyAndSnapshot(batch, scope);
        assertEquals(List.of(entityId), validated.bindings().stream().map(PendingCanonicalBindingV1::entityId).toList());
        assertEquals(1, validated.observations().size());
        assertEquals(entityId.toString(), validated.observations().get(0).entityId());
    }

    @Test
    void identifierRepointToEntityBDoesNotRewriteHistoricalEntityA() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T11:00:00Z");
        UUID entityB = UUID.fromString("018f0e0a-0000-7000-8000-000000000012");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(UUID.randomUUID(), tenantId,
                        "agent-1", "sensor-infra-01", 2, AgentAssignmentStatus.REVOKED,
                        created, created, revoked)));
        stubEntity();
        when(identifierRepo.findByResolutionKey(tenantId, "platform.agent", "HOST_ID", "host-abc"))
                .thenReturn(Optional.of(new EntityIdentifier(
                        UUID.randomUUID(), tenantId, entityB, "HOST_ID", "platform.agent", "host-abc",
                        BigDecimal.ONE, created, revoked)));
        when(identifierRepo.findHistoricalBinding(eq(tenantId), eq("platform.agent"), eq("HOST_ID"),
                eq("host-abc"), any(), any())).thenReturn(Optional.of(
                new EntityIdentifierRepository.HistoricalBinding(UUID.randomUUID(), entityId, 7,
                        created, revoked, "ENTITY_IDENTIFIER_WRITE_V021")));
        when(agentRepo.findHistoricalAgentEntityBinding(eq(tenantId), eq("agent-1"), any(), any()))
                .thenReturn(Optional.of(new AgentControlRepository.HistoricalAgentBinding(
                        entityId, "a".repeat(64), 3, "ACTIVE", 1, created, revoked,
                        "ENTITY_AGENT_BINDING_WRITE_V022")));
        var validated = validator.validateLegacyAndSnapshot(batch, scope);
        assertEquals(entityId, validated.bindings().get(0).entityId());
        verify(identifierRepo, never()).findByResolutionKey(tenantId, "platform.agent", "HOST_ID", "host-abc");
    }

    @Test
    void historicalHostIdOfForeignEntityWithoutAgentBindingIsDenied() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T11:00:00Z");
        UUID foreignEntity = UUID.fromString("018f0e0a-0000-7000-8000-000000000099");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(UUID.randomUUID(), tenantId,
                        "agent-1", "sensor-infra-01", 2, AgentAssignmentStatus.REVOKED,
                        created, created, revoked)));
        when(identifierRepo.findHistoricalBinding(eq(tenantId), eq("platform.agent"), eq("HOST_ID"),
                eq("host-abc"), any(), any())).thenReturn(Optional.of(
                new EntityIdentifierRepository.HistoricalBinding(UUID.randomUUID(), foreignEntity, 9,
                        created, revoked, "ENTITY_IDENTIFIER_WRITE_V021")));
        when(agentRepo.findHistoricalAgentEntityBinding(eq(tenantId), eq("agent-1"), any(), any()))
                .thenReturn(Optional.empty());
        IngestionException failure = assertThrows(IngestionException.class,
                () -> validator.validateLegacyAndSnapshot(batch, scope));
        assertEquals("ERR_AGENT_LEGACY_ENTITY_UNPROVEN", failure.getCode());
        verify(agentRepo).findHistoricalAgentEntityBinding(eq(tenantId), eq("agent-1"), any(), any());
    }

    @Test
    void historicalHostIdEntityMismatchingAgentBindingIsDenied() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T11:00:00Z");
        UUID foreignEntity = UUID.fromString("018f0e0a-0000-7000-8000-000000000099");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(UUID.randomUUID(), tenantId,
                        "agent-1", "sensor-infra-01", 2, AgentAssignmentStatus.REVOKED,
                        created, created, revoked)));
        when(identifierRepo.findHistoricalBinding(eq(tenantId), eq("platform.agent"), eq("HOST_ID"),
                eq("host-abc"), any(), any())).thenReturn(Optional.of(
                new EntityIdentifierRepository.HistoricalBinding(UUID.randomUUID(), foreignEntity, 9,
                        created, revoked, "ENTITY_IDENTIFIER_WRITE_V021")));
        when(agentRepo.findHistoricalAgentEntityBinding(eq(tenantId), eq("agent-1"), any(), any()))
                .thenReturn(Optional.of(new AgentControlRepository.HistoricalAgentBinding(
                        entityId, "a".repeat(64), 3, "ACTIVE", 1, created, revoked,
                        "ENTITY_AGENT_BINDING_WRITE_V022")));
        IngestionException failure = assertThrows(IngestionException.class,
                () -> validator.validateLegacyAndSnapshot(batch, scope));
        assertEquals("ERR_AGENT_LEGACY_ENTITY_UNPROVEN", failure.getCode());
    }

    @Test
    void legacyPendingWithoutHistoricalEntityProofRequiresReconciliation() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T11:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(UUID.randomUUID(), tenantId,
                        "agent-1", "sensor-infra-01", 2, AgentAssignmentStatus.REVOKED,
                        created, created, revoked)));
        when(agentRepo.findActiveEntityBinding(tenantId, "agent-1"))
                .thenReturn(Optional.of(new EntityAgentBinding(tenantId, entityId, "agent-1",
                        "a".repeat(64), "host-abc", "linux", revoked, revoked, "ACTIVE", 1)));
        stubEntity();
        when(identifierRepo.findByResolutionKey(tenantId, "platform.agent", "HOST_ID", "host-abc"))
                .thenReturn(Optional.of(new EntityIdentifier(
                        UUID.fromString("018f0e0a-0000-7000-8000-000000000021"), tenantId,
                        entityId, "HOST_ID", "platform.agent", "host-abc", BigDecimal.ONE,
                        revoked, revoked)));
        IngestionException failure = assertThrows(IngestionException.class,
                () -> validator.validateLegacyAndSnapshot(batch, scope));
        assertEquals("ERR_AGENT_LEGACY_ENTITY_UNPROVEN", failure.getCode());
    }

    @Test
    void legacyActiveAssignmentCreatedAfterAcceptanceCannotProveHistoricalAuthority() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T10:00:00.001Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(UUID.randomUUID(), tenantId,
                        "agent-1", "sensor-infra-01", 2, AgentAssignmentStatus.ACTIVE,
                        created, created, null)));
        stubEntity();
        IngestionException failure = assertThrows(IngestionException.class, () ->
                validator.validateLegacyAndSnapshot(batch, scope));
        assertEquals("ERR_AGENT_AUTHORITY_ORDER_UNCERTAIN", failure.getCode());
    }

    @Test
    void validatedSnapshotSurvivesCurrentBindingRevocationAndRetainsLogicalIdentity() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        List<CanonicalObservation> replay = validator.extractValidatedSnapshot(batch, scope,
                List.of(new PendingCanonicalBindingV1(1, "agent-1", 2, "host-abc",
                        UUID.fromString("018f0e0a-0000-7000-8000-000000000020"), entityId, 1)));
        assertEquals(1, replay.size());
        assertEquals(entityId.toString(), replay.get(0).entityId());
        assertTrue(replay.get(0).sequenceId().contains("agent-1:2:10:0:cpu.util"));
        verifyNoInteractions(agentRepo);
    }

    @Test
    void validatedSnapshotRejectsChangedSequenceAgentGenerationAndHost() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 2);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        UUID identifier = UUID.fromString("018f0e0a-0000-7000-8000-000000000020");
        for (PendingCanonicalBindingV1 binding : List.of(
                new PendingCanonicalBindingV1(2, "agent-1", 2, "host-abc", identifier, entityId, 1),
                new PendingCanonicalBindingV1(1, "agent-other", 2, "host-abc", identifier, entityId, 1),
                new PendingCanonicalBindingV1(1, "agent-1", 3, "host-abc", identifier, entityId, 1),
                new PendingCanonicalBindingV1(1, "agent-1", 2, "host-other", identifier, entityId, 1))) {
            IngestionException failure = assertThrows(IngestionException.class, () ->
                    validator.extractValidatedSnapshot(batch, scope, List.of(binding)));
            assertEquals("ERR_AGENT_AUTHORITY_CHECKPOINT_UNAVAILABLE", failure.getCode());
        }
        IngestionException missing = assertThrows(IngestionException.class, () ->
                validator.extractValidatedSnapshot(batch, scope, List.of()));
        assertEquals("ERR_AGENT_AUTHORITY_CHECKPOINT_UNAVAILABLE", missing.getCode());
        verifyNoInteractions(agentRepo, identifierRepo);
    }

    @Test
    void historicalRevokedGenerationAcceptedExactlyOnActivationBoundary() throws Exception {
        AgentIngressRecord record = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2, "2026-09-11T10:00:00Z");
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T10:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T11:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", "sensor-infra-01", 2L,
                        AgentAssignmentStatus.REVOKED, created, created, revoked
                )));
        stubEntity();
        stubHistoricalEntity();
        List<CanonicalObservation> obs = validator.validateAndExtract("{}".getBytes(), batch, scope);
        assertEquals(1, obs.size());
    }

    @Test
    void historicalRevokedGenerationRejectedExactlyOnRevocationBoundary() throws Exception {
        AgentIngressRecord record = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2, "2026-09-11T10:00:00Z");
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T10:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", "sensor-infra-01", 2L,
                        AgentAssignmentStatus.REVOKED, created, created, revoked
                )));
        stubEntity();
        IngestionException failure = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AGENT_AUTHORITY_ORDER_UNCERTAIN", failure.getCode());
    }

    @Test
    void historicalRevokedGenerationRejectedAcceptedAfterRevocation() throws Exception {
        AgentIngressRecord record = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2, "2026-09-11T10:00:01Z");
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T10:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", "sensor-infra-01", 2L,
                        AgentAssignmentStatus.REVOKED, created, created, revoked
                )));
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AGENT_AUTHORITY_ORDER_UNCERTAIN", ex.getCode());
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void historicalRevokedGenerationRejectedAcceptedBeforeActivation() throws Exception {
        AgentIngressRecord record = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2, "2026-09-11T08:59:59Z");
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T10:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", "sensor-infra-01", 2L,
                        AgentAssignmentStatus.REVOKED, created, created, revoked
                )));
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AGENT_AUTHORITY_ORDER_UNCERTAIN", ex.getCode());
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void historicalRevokedGenerationRejectedMissingAcceptanceTime() throws Exception {
        AgentIngressRecord record = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2, null);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T10:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", "sensor-infra-01", 2L,
                        AgentAssignmentStatus.REVOKED, created, created, revoked
                )));
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AGENT_AUTHORITY_ORDER_UNCERTAIN", ex.getCode());
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void historicalRevokedGenerationRejectedMalformedAcceptanceTime() throws Exception {
        AgentIngressRecord record = sampleRecordWithAcceptedAt(1, "sensor-infra-01", 2, "not-a-timestamp");
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        Instant created = Instant.parse("2026-09-11T09:00:00Z");
        Instant revoked = Instant.parse("2026-09-11T10:00:00Z");
        when(agentRepo.findAssignmentByGeneration(tenantId, "agent-1", 2))
                .thenReturn(Optional.of(new AgentSensorAssignment(
                        UUID.randomUUID(), tenantId, "agent-1", "sensor-infra-01", 2L,
                        AgentAssignmentStatus.REVOKED, created, created, revoked
                )));
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_SENSOR_ACCEPTANCE_EVIDENCE_INVALID", ex.getCode());
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void currentActiveAssignmentAccepted() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        List<CanonicalObservation> obs = validator.validateAndExtract("{}".getBytes(), batch, scope);
        assertEquals(1, obs.size());
        assertEquals("cpu.util", obs.get(0).metricId());
    }

    @Test
    void missingBindingCannotFallBackToHostResolution() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        when(identifierRepo.findByResolutionKey(any(), any(), any(), any())).thenReturn(Optional.empty());
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AGENT_ENTITY_BINDING_INACTIVE", ex.getCode());
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void tenantScopeMismatchFailClosed() throws Exception {
        UUID otherTenant = UUID.fromString("018f0e0a-0000-7000-8000-000000000099");
        // Nested delivery coverage remains valid so tenant scope is the discriminating failure.
        AgentIngressRecord base = sampleRecord(1, "sensor-infra-01", 1);
        AgentIngressRecord record = new AgentIngressRecord(
                base.sensorIngressSequence(), base.sensorIngressRecordId(), otherTenant.toString(),
                base.agentId(), base.acceptingSensorId(), base.assignmentGeneration(),
                base.agentFirstSequence(), base.agentLastSequence(), base.agentBatchId(),
                base.correlationId(), base.acceptedAt(), base.acceptanceEvidence(), base.records()
        );
        String checksum = AgentIngestionValidator.calculateStableChecksum(List.of(record));
        AgentTelemetryBatchRequest batch = new AgentTelemetryBatchRequest(
                2, "sensor-infra-01", STREAM, "batch-1", 1, 1, 1, checksum, "corr", List.of(record)
        );
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_TENANT_SCOPE_MISMATCH", ex.getCode());
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void unsupportedSchemaVersionRejected() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        String checksum = AgentIngestionValidator.calculateStableChecksum(List.of(record));
        AgentTelemetryBatchRequest batch = new AgentTelemetryBatchRequest(
                1, "sensor-infra-01", STREAM, "batch-1", 1, 1, 1, checksum, "corr", List.of(record)
        );
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_UNSUPPORTED_SCHEMA_VERSION", ex.getCode());
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void invalidAgentStreamIdRejected() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        String checksum = AgentIngestionValidator.calculateStableChecksum(List.of(record));
        AgentTelemetryBatchRequest batch = new AgentTelemetryBatchRequest(
                2, "sensor-infra-01", "not-a-stream", "batch-1", 1, 1, 1, checksum, "corr", List.of(record)
        );
        IngestionException ex = assertThrows(IngestionException.class, () ->
                validator.validateAndExtract("{}".getBytes(), batch, scope));
        assertEquals("ERR_AGENT_STREAM_ID_INVALID", ex.getCode());
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void entityResolveHappyPath() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        List<CanonicalObservation> obs = validator.validateAndExtract("{}".getBytes(), batch, scope);
        assertEquals(1, obs.size());
        assertEquals("cpu.util", obs.get(0).metricId());
        assertEquals(42.5, obs.get(0).value());
        assertEquals("sensor-infra-01", obs.get(0).sensorId());
    }

    @Test
    void agentCounter64PreservesApprovedInterfaceLabel() throws Exception {
        String payload = """
                {"hostId":"host-abc","collectedAt":"2026-09-11T10:00:00Z","observations":[{
                  "observationId":"obs-c64","metricKey":"system.network.rx.bytes",
                  "observationKind":"COUNTER64","counterValue":"9007199254740993",
                  "labels":{"interface":"eth0"},
                  "observedAt":"2026-09-11T10:00:00Z","hostId":"host-abc"
                }]}
                """;
        JsonNode delivery = objectMapper.readTree("""
                {"sequence":10,"id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        AgentIngressRecord record = new AgentIngressRecord(
                1, "ingress-1", tenantId.toString(), "agent-1",
                "sensor-infra-01", 1, 10, 10, "agent-batch-1", "corr-1",
                "2026-09-11T10:00:00Z",
                new com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1(
                        objectMapper.valueToTree(1), "2026-09-11T10:00:00Z", "QUALIFIED",
                        objectMapper.valueToTree(0), objectMapper.valueToTree(0),
                        "TEST_CLOCK", "sensor-instance-1", objectMapper.valueToTree(1)),
                List.of(delivery)
        );
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        AgentIngestionValidator.ValidatedBatch validated = validator.validateAndSnapshot(batch, scope);
        assertEquals(1, validated.counterObservations().size());
        assertEquals(Map.of("interface", "eth0"), validated.counterObservations().get(0).labels());
    }

    private AgentIngressRecord counterRecord(String counterValue) throws Exception {
        String payload = """
                {"hostId":"host-abc","collectedAt":"2026-09-11T10:00:00Z","observations":[{
                  "observationId":"obs-c64","metricKey":"system.network.rx.bytes",
                  "observationKind":"COUNTER64","counterValue":"%s",
                  "observedAt":"2026-09-11T10:00:00Z","hostId":"host-abc"
                }]}
                """.formatted(counterValue);
        JsonNode delivery = objectMapper.readTree("""
                {"sequence":10,"id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        return new AgentIngressRecord(
                1, "ingress-1", tenantId.toString(), "agent-1",
                "sensor-infra-01", 1, 10, 10, "agent-batch-1", "corr-1",
                "2026-09-11T10:00:00Z",
                new com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1(
                        objectMapper.valueToTree(1), "2026-09-11T10:00:00Z", "QUALIFIED",
                        objectMapper.valueToTree(0), objectMapper.valueToTree(0),
                        "TEST_CLOCK", "sensor-instance-1", objectMapper.valueToTree(1)),
                List.of(delivery)
        );
    }

    @Test
    void agentCounter64ExactBoundariesAcceptedAndPublished() throws Exception {
        String[] exact = {
                "0", "1", "4294967295", "9007199254740991", "9007199254740992",
                "9007199254740993", "18446744073709551614", "18446744073709551615"
        };
        for (String value : exact) {
            AgentIngressRecord record = counterRecord(value);
            AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
            stubAssignment(1, "sensor-infra-01");
            stubEntity();
            AgentIngestionValidator.ValidatedBatch validated = validator.validateAndSnapshot(batch, scope);
            assertTrue(validated.observations().isEmpty(), "value=" + value);
            assertEquals(1, validated.counterObservations().size(), "value=" + value);
            assertEquals(value, validated.counterObservations().get(0).counterValue(), "value=" + value);
            assertEquals("COUNTER64", validated.counterObservations().get(0).observationKind());
            assertEquals("system.network.rx.bytes", validated.counterObservations().get(0).metricId());
        }

        AgentIngressRecord record = counterRecord("18446744073709551615");
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        SensorAuthorityResolver authority = mock(SensorAuthorityResolver.class);
        X509Certificate cert = mock(X509Certificate.class);
        when(authority.resolve(cert)).thenReturn(scope);
        AgentIngestionValidator realValidator = new AgentIngestionValidator(
                objectMapper, authority, agentRepo, identifierRepo, metrics);
        AgentIngressWatermarkStore watermarks = mock(AgentIngressWatermarkStore.class);
        KafkaTelemetryProducer kafka = mock(KafkaTelemetryProducer.class);
        UUID owner = UUID.fromString("018f0e0a-0000-7000-8000-00000000beef");
        when(watermarks.reserveBatchWithBody(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0, UUID.randomUUID()));
        when(watermarks.checkpointAuthority(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(call -> ((java.util.function.Supplier<AgentIngressWatermarkStore.AuthorityCheckpoint>)
                        call.getArgument(10)).get());
        when(watermarks.claimPublisherLeaseExact(any(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(PublisherClaimResult.claimed(owner, 1L));
        AgentIngestionService service = new AgentIngestionService(realValidator, watermarks, kafka, metrics);
        var ack = service.ingestAgentTelemetry(objectMapper.writeValueAsBytes(batch), batch, batch.batchId(), cert);
        assertEquals("ACCEPTED", ack.status());
        var published = org.mockito.ArgumentCaptor.forClass(TelemetryObservationBatch.class);
        verify(kafka).publishBatchTransactionally(published.capture());
        assertTrue(published.getValue().numericObservations().isEmpty());
        assertEquals(1, published.getValue().counterObservations().size());
        assertEquals("18446744073709551615",
                published.getValue().counterObservations().get(0).counterValue());
    }

    @Test
    void agentCounter64JsonNumberRejectedBeforeAck() throws Exception {
        String payload = """
                {"hostId":"host-abc","collectedAt":"2026-09-11T10:00:00Z","observations":[{
                  "observationId":"obs-c64","metricKey":"system.network.rx.bytes",
                  "observationKind":"COUNTER64","counterValue":18446744073709551615,
                  "observedAt":"2026-09-11T10:00:00Z","hostId":"host-abc"
                }]}
                """;
        JsonNode delivery = objectMapper.readTree("""
                {"sequence":10,"id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        AgentIngressRecord record = new AgentIngressRecord(
                1, "ingress-1", tenantId.toString(), "agent-1",
                "sensor-infra-01", 1, 10, 10, "agent-batch-1", "corr-1",
                "2026-09-11T10:00:00Z",
                new com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1(
                        objectMapper.valueToTree(1), "2026-09-11T10:00:00Z", "QUALIFIED",
                        objectMapper.valueToTree(0), objectMapper.valueToTree(0),
                        "TEST_CLOCK", "sensor-instance-1", objectMapper.valueToTree(1)),
                List.of(delivery)
        );
        assertRejectedBeforeCoreAck(List.of(record), "ERR_COUNTER64_JSON_NUMBER");
    }

    @Test
    void agentCounter64WithNumericValueRejectedBeforeAck() throws Exception {
        String payload = """
                {"hostId":"host-abc","collectedAt":"2026-09-11T10:00:00Z","observations":[{
                  "observationId":"obs-c64","metricKey":"system.network.rx.bytes",
                  "observationKind":"COUNTER64","counterValue":"9007199254740993","value":1.0,
                  "observedAt":"2026-09-11T10:00:00Z","hostId":"host-abc"
                }]}
                """;
        JsonNode delivery = objectMapper.readTree("""
                {"sequence":10,"id":"rec-10","createdAt":"2026-09-11T10:00:00Z",
                 "checksum":"abc","payload":%s}
                """.formatted(payload));
        AgentIngressRecord record = new AgentIngressRecord(
                1, "ingress-1", tenantId.toString(), "agent-1",
                "sensor-infra-01", 1, 10, 10, "agent-batch-1", "corr-1",
                "2026-09-11T10:00:00Z",
                new com.platform.core.ingestion.agentingress.dto.SensorAcceptanceEvidenceV1(
                        objectMapper.valueToTree(1), "2026-09-11T10:00:00Z", "QUALIFIED",
                        objectMapper.valueToTree(0), objectMapper.valueToTree(0),
                        "TEST_CLOCK", "sensor-instance-1", objectMapper.valueToTree(1)),
                List.of(delivery)
        );
        assertRejectedBeforeCoreAck(List.of(record), "ERR_VALUE_KIND_MISMATCH");
    }

    @Test
    void existingHostDimensionsMixedWithScalarAndExactCounterKeepIdentity() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        var observations = (com.fasterxml.jackson.databind.node.ArrayNode)
                record.records().get(0).path("payload").path("observations");
        String[][] expected = {{"system.os.id", "id", "alpine"},
                {"system.os.version", "version", "3.24.1"},
                {"system.os.pretty_name", "name", "Alpine Linux v3.24"},
                {"system.kernel.release", "release", "7.0.0-44-generic"},
                {"system.kernel.sysname", "sysname", "Linux"},
                {"system.kernel.machine", "machine", "x86_64"}};
        for (int i=0; i<expected.length; i++) {
            var o = observations.addObject().put("observationId", "host-" + i)
                    .put("metricKey", expected[i][0]).put("value", 1.0)
                    .put("observedAt", "2026-09-11T10:00:00Z");
            o.putObject("labels").put(expected[i][1], expected[i][2]);
        }
        observations.addObject().put("observationId", "max-counter")
                .put("metricKey", "system.network.rx.bytes").put("observationKind", "COUNTER64")
                .put("counterValue", "18446744073709551615").put("observedAt", "2026-09-11T10:00:00Z")
                .putObject("labels").put("interface", "eth0");
        stubAssignment(1, "sensor-infra-01"); stubEntity();
        var result = validator.validateAndSnapshot(batchWith(record, "sensor-infra-01"), scope);
        assertEquals(7, result.observations().size());
        assertEquals(42.5, result.observations().get(0).value());
        for (int i=0; i<expected.length; i++) {
            var got = result.observations().get(i+1);
            assertEquals(expected[i][0], got.metricId());
            assertEquals(Map.of(expected[i][1], expected[i][2]), got.labels());
            assertEquals("host-" + i, got.agentObservationId());
            assertEquals(tenantId.toString(), got.tenantId());
            assertEquals(entityId.toString(), got.entityId());
            assertEquals(Instant.parse("2026-09-11T10:00:00Z"), got.timestamp());
            assertEquals(1.0, got.value());
            assertEquals(tenantId + ":sensor-infra-01:agent-1:1:10:" + (i+1) + ":" + expected[i][0], got.sequenceId());
        }
        assertEquals(1, result.counterObservations().size());
        assertEquals("18446744073709551615", result.counterObservations().get(0).counterValue());
    }


    @Test
    void producerUnitIsPreservedOnValidatedObservation() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        AgentTelemetryBatchRequest batch = batchWith(record, "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        var result = validator.validateAndSnapshot(batch, scope);
        assertEquals(1, result.observations().size());
        assertEquals("%", result.observations().get(0).unit());
        assertEquals(42.5, result.observations().get(0).value());
    }

    @Test
    void absentUnitRemainsNullForHistoricalCompatibility() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        JsonNode payload = record.records().get(0).path("payload").deepCopy();
        ((ObjectNode) payload.path("observations").get(0)).remove("unit");
        AgentTelemetryBatchRequest batch = batchWith(withPayload(record, payload), "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        var result = validator.validateAndSnapshot(batch, scope);
        assertNull(result.observations().get(0).unit());
    }

    @Test
    void blankUnitIsRejectedNotSilentlyConverted() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        JsonNode payload = record.records().get(0).path("payload").deepCopy();
        ((ObjectNode) payload.path("observations").get(0)).put("unit", "   ");
        AgentTelemetryBatchRequest batch = batchWith(withPayload(record, payload), "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        IngestionException ex = assertThrows(IngestionException.class,
                () -> validator.validateAndSnapshot(batch, scope));
        assertEquals("ERR_INVALID_UNIT", ex.getCode());
    }

    @Test
    void overlongUnitIsRejectedNotTruncated() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        JsonNode payload = record.records().get(0).path("payload").deepCopy();
        ((ObjectNode) payload.path("observations").get(0)).put("unit", "x".repeat(33));
        AgentTelemetryBatchRequest batch = batchWith(withPayload(record, payload), "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        IngestionException ex = assertThrows(IngestionException.class,
                () -> validator.validateAndSnapshot(batch, scope));
        assertEquals("ERR_INVALID_UNIT", ex.getCode());
    }

    @Test
    void nonTextUnitIsRejected() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        JsonNode payload = record.records().get(0).path("payload").deepCopy();
        ((ObjectNode) payload.path("observations").get(0)).put("unit", 12);
        AgentTelemetryBatchRequest batch = batchWith(withPayload(record, payload), "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        IngestionException ex = assertThrows(IngestionException.class,
                () -> validator.validateAndSnapshot(batch, scope));
        assertEquals("ERR_INVALID_UNIT", ex.getCode());
    }

    @Test
    void partialDiskAndNetworkDiagnosticsDoNotRejectLegitimateBatch() throws Exception {
        AgentIngressRecord record = sampleRecord(1, "sensor-infra-01", 1);
        ObjectNode payload = (ObjectNode) record.records().get(0).path("payload").deepCopy();
        var observations = (com.fasterxml.jackson.databind.node.ArrayNode) payload.path("observations");
        for (String metric : new String[]{"system.disk.collection.invalid_rows", "system.network.collection.invalid_rows",
                "system.disk.collection.truncated_devices", "system.network.collection.truncated_interfaces"}) {
            ObjectNode obs = observations.addObject().put("observationId", metric).put("metricKey", metric)
                    .put("value", 1).put("unit", "count").put("observedAt", "2026-09-11T10:00:00Z");
            obs.putObject("labels").put("quality", "PARTIAL");
        }
        AgentTelemetryBatchRequest batch = batchWith(withPayload(record, payload), "sensor-infra-01");
        stubAssignment(1, "sensor-infra-01");
        stubEntity();
        var result = validator.validateAndExtract("{}".getBytes(), batch, scope);
        assertEquals(5, result.size());
        assertEquals(4, result.stream().filter(o -> "PARTIAL".equals(o.labels().get("quality"))).count());
    }

}
