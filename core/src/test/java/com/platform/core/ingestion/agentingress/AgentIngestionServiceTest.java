package com.platform.core.ingestion.agentingress;

import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.IngestionMetrics;
import com.platform.core.ingestion.KafkaTelemetryProducer;
import com.platform.core.ingestion.agentingress.dto.AgentTelemetryAckResponse;
import com.platform.core.ingestion.agentingress.dto.AgentTelemetryBatchRequest;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentIngestionServiceTest {

    private static final String STREAM = "stream-00112233445566778899aabbccddeeff";

    private AgentIngestionValidator validator;
    private AgentIngressWatermarkStore watermarkStore;
    private KafkaTelemetryProducer kafkaProducer;
    private IngestionMetrics metrics;
    private AgentIngestionService service;

    private final UUID tenantId = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private final UUID entityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000011");
    private final SensorScope scope = new SensorScope("sensor-infra-01", tenantId, null, Set.of(entityId), true);
    private final UUID ownerToken = UUID.fromString("018f0e0a-0000-7000-8000-00000000beef");
    private static final long PUBLISHER_EPOCH = 1L;
    private static final String BODY_SHA = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
    private static final UUID PENDING_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000cafe");

    @BeforeEach
    void setUp() {
        validator = mock(AgentIngestionValidator.class);
        watermarkStore = mock(AgentIngressWatermarkStore.class);
        kafkaProducer = mock(KafkaTelemetryProducer.class);
        metrics = new IngestionMetrics();
        service = new AgentIngestionService(validator, watermarkStore, kafkaProducer, metrics);
        when(watermarkStore.checkpointAuthority(any(), anyString(), anyString(), anyLong(),
                anyLong(), anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(call -> ((Supplier<AgentIngressWatermarkStore.AuthorityCheckpoint>) call.getArgument(10)).get());
        when(validator.canonicalBatchDigest(anyList())).thenReturn("d".repeat(64));
        when(validator.canonicalBatchDigest(anyList(), anyList())).thenReturn("d".repeat(64));
        when(watermarkStore.reserveBatchWithBody(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0, PENDING_ID));
        when(watermarkStore.claimPublisherLeaseExact(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(PublisherClaimResult.claimed(ownerToken, PUBLISHER_EPOCH));
    }

    private X509Certificate cert() {
        return mock(X509Certificate.class);
    }

    private AgentTelemetryBatchRequest req(long first, long last, String checksum) {
        return new AgentTelemetryBatchRequest(
                2, "sensor-infra-01", STREAM, "batch-1", first, last, (int) (last - first + 1),
                checksum, "corr-1", List.of()
        );
    }

    private List<CanonicalObservation> obs() {
        return List.of(new CanonicalObservation(
                tenantId.toString(), entityId.toString(), "cpu.util", "sensor-infra-01",
                Instant.now(), 1.0, 1, 0, "seq-1", "AGENT_HOST"
        ));
    }

    private PendingCanonicalBindingV1 binding(long sequence) {
        return new PendingCanonicalBindingV1(sequence, "agent-1", 1, "host-abc",
                UUID.fromString("018f0e0a-0000-7000-8000-000000000020"), entityId, 1);
    }

    @Test
    void exactValidatedRetryUsesPersistedEntityWithoutCurrentAgentAuthority() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(8, 8, "chk-validated");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(watermarkStore.reserveBatchWithBody(tenantId, "sensor-infra-01", STREAM,
                8L, 8L, "chk-validated", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.retryPending(7, PENDING_ID,
                        "AUTHORITY_VALIDATED", List.of(binding(8)),
                        CanonicalBindingDigest.combine(tenantId, "sensor-infra-01", PENDING_ID,
                                "d".repeat(64), List.of(binding(8)))));
        when(validator.extractLegacyValidatedBatch(request, scope, List.of(binding(8))))
                .thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(8))));
        when(validator.extractValidatedBatch(request, scope, List.of(binding(8))))
                .thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(8))));

        AgentTelemetryAckResponse ack = service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c);
        assertEquals("ACCEPTED", ack.status());
        verify(validator, never()).validateAndSnapshot(any(), any());
        verify(validator, never()).validateLegacyAndSnapshot(any(), any());
        verify(watermarkStore, never()).checkpointAuthority(any(), anyString(), anyString(),
                anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(), any());
        verify(kafkaProducer).publishBatchTransactionally(any(TelemetryObservationBatch.class));
    }

    @Test
    void exactValidatedRetryRejectsCanonicalDigestMismatchBeforeClaim() {
        X509Certificate certificate = cert();
        AgentTelemetryBatchRequest request = req(8, 8, "chk-validated");
        when(validator.resolveAuthority(certificate)).thenReturn(scope);
        when(watermarkStore.reserveBatchWithBody(tenantId, "sensor-infra-01", STREAM,
                8L, 8L, "chk-validated", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.retryPending(7, PENDING_ID,
                        "AUTHORITY_VALIDATED", List.of(binding(8)), "e".repeat(64)));
        when(validator.extractLegacyValidatedBatch(request, scope, List.of(binding(8))))
                .thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(8))));
        when(validator.extractValidatedBatch(request, scope, List.of(binding(8))))
                .thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(8))));
        IngestionException failure = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", certificate));
        assertEquals("ERR_AGENT_CANONICAL_DIGEST_MISMATCH", failure.getCode());
        verify(watermarkStore, never()).claimPublisherLeaseExact(any(), anyString(), anyString(),
                anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any());
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void legacyUnknownUnprovenAuthorityRetainsPendingWithoutAckOrPublication() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(8, 8, "chk-legacy");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(watermarkStore.reserveBatchWithBody(tenantId, "sensor-infra-01", STREAM,
                8L, 8L, "chk-legacy", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.retryPending(7, PENDING_ID,
                        "LEGACY_UNKNOWN", null, null));
        when(validator.validateLegacyAndSnapshot(request, scope))
                .thenThrow(new IngestionException(HttpStatus.FORBIDDEN,
                        "ERR_AGENT_LEGACY_ENTITY_UNPROVEN", "no historical entity"));

        IngestionException failure = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.getStatus());
        assertEquals("ERR_AGENT_LEGACY_PENDING_RECONCILIATION_REQUIRED", failure.getCode());
        verify(watermarkStore, never()).releaseUnpublishedPending(any(), anyString(), anyString(),
                anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any());
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void deterministicAssignmentRejectionReleasesExactUnpublishedPending() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(6, 6, "chk-stale");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(watermarkStore.reserveBatchWithBody(tenantId, "sensor-infra-01", STREAM,
                6L, 6L, "chk-stale", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.reserved(5, PENDING_ID));
        when(watermarkStore.releaseUnpublishedPending(tenantId, "sensor-infra-01", STREAM,
                6L, 6L, "chk-stale", "batch-1", "corr-1", BODY_SHA, PENDING_ID))
                .thenReturn(true);
        when(validator.validateAndSnapshot(eq(request), eq(scope)))
                .thenThrow(new IngestionException(HttpStatus.FORBIDDEN,
                        "ERR_AGENT_ASSIGNMENT_UNKNOWN", "stale assignment"));

        IngestionException failure = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertEquals("ERR_AGENT_ASSIGNMENT_UNKNOWN", failure.getCode());
        verify(watermarkStore).releaseUnpublishedPending(tenantId, "sensor-infra-01", STREAM,
                6L, 6L, "chk-stale", "batch-1", "corr-1", BODY_SHA, PENDING_ID);
        verify(watermarkStore, never()).claimPublisherLeaseExact(any(), anyString(), anyString(),
                anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any());
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void unprovenPendingReleaseReturnsRetryableFailure() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(6, 6, "chk-stale");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(watermarkStore.reserveBatchWithBody(tenantId, "sensor-infra-01", STREAM,
                6L, 6L, "chk-stale", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.reserved(5, PENDING_ID));
        when(validator.validateAndSnapshot(eq(request), eq(scope)))
                .thenThrow(new IngestionException(HttpStatus.FORBIDDEN,
                        "ERR_AGENT_ASSIGNMENT_UNKNOWN", "stale assignment"));

        IngestionException failure = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.getStatus());
        assertEquals("ERR_AGENT_PENDING_RELEASE_UNCERTAIN", failure.getCode());
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void pendingReleaseTransactionFailureDoesNotReturnFinalRejection() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(6, 6, "chk-stale");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(watermarkStore.reserveBatchWithBody(tenantId, "sensor-infra-01", STREAM,
                6L, 6L, "chk-stale", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.reserved(5, PENDING_ID));
        when(validator.validateAndSnapshot(eq(request), eq(scope)))
                .thenThrow(new IngestionException(HttpStatus.FORBIDDEN,
                        "ERR_AGENT_ASSIGNMENT_UNKNOWN", "stale assignment"));
        when(watermarkStore.releaseUnpublishedPending(tenantId, "sensor-infra-01", STREAM,
                6L, 6L, "chk-stale", "batch-1", "corr-1", BODY_SHA, PENDING_ID))
                .thenThrow(new IllegalStateException("injected PostgreSQL failure"));

        IngestionException failure = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.getStatus());
        assertEquals("ERR_AGENT_PENDING_RELEASE_UNCERTAIN", failure.getCode());
        assertNotNull(failure.getCause());
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void repeatedCounterOnlyOrOlderAgentBatchIsAcceptedAgain() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest counterOnly = req(10, 12, "chk-abc");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 10L, 12L, "chk-abc", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.alreadyAcked(12L));
        when(validator.validateAndExtract("{}".getBytes(), counterOnly, scope))
                .thenThrow(new IngestionException(HttpStatus.BAD_REQUEST,
                        "ERR_NO_CANONICAL_OBSERVATIONS", "counter-only batch"));
        when(validator.validateAndSnapshot(eq(counterOnly), eq(scope)))
                .thenReturn(new AgentIngestionValidator.ValidatedBatch(List.of(), List.of(), List.of()));
        com.platform.core.domain.alert.ThresholdAlertService alerts =
                mock(com.platform.core.domain.alert.ThresholdAlertService.class);
        service.setThresholdAlerts(alerts);

        AgentTelemetryAckResponse counterAck =
                service.ingestAgentTelemetry("{}".getBytes(), counterOnly, "batch-1", c);
        assertEquals("ACCEPTED", counterAck.status());
        assertEquals(12L, counterAck.acceptedThroughIngressSequence());
        verify(validator, never()).validateAndExtract(any(), any(), any());
        verify(kafkaProducer, never()).publishBatchTransactionally(any(TelemetryObservationBatch.class));

        AgentTelemetryBatchRequest older = req(10, 12, "chk-old");
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 10L, 12L, "chk-old", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.alreadyAcked(12L));
        when(validator.validateAndSnapshot(eq(older), eq(scope)))
                .thenThrow(new IngestionException(HttpStatus.FORBIDDEN,
                        "ERR_AGENT_ENTITY_BINDING_INACTIVE", "accepted batch is now older than current binding"));

        AgentTelemetryAckResponse olderAck =
                service.ingestAgentTelemetry("{}".getBytes(), older, "batch-1", c);
        assertEquals("ACCEPTED", olderAck.status());
        assertEquals(12L, olderAck.acceptedThroughIngressSequence());
        verify(kafkaProducer, never()).publishBatchTransactionally(any(TelemetryObservationBatch.class));
    }

    @Test
    void exactReplayReturnsAckWithoutRepublish() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(10, 12, "chk-abc");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(validator.validateAndSnapshot(eq(request), eq(scope))).thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(request.firstIngressSequence()))));
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 10L, 12L, "chk-abc", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.alreadyAcked(12L));

        AgentTelemetryAckResponse ack = service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c);
        assertEquals("ACCEPTED", ack.status());
        assertEquals(12L, ack.acceptedThroughIngressSequence());
        assertEquals("batch-1", ack.batchId());
        assertEquals("corr-1", ack.correlationId());
        verify(kafkaProducer, never()).publishBatchTransactionally(any(TelemetryObservationBatch.class));
        verify(watermarkStore, never()).claimPublisherLeaseExact(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString(),
                anyString(), any());
        verify(watermarkStore, never()).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString(),
                any(), anyLong());
    }

    @Test
    void idempotencyKeyMismatchRejectsBeforeReserve() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(10, 12, "chk-abc");
        when(validator.resolveAuthority(c)).thenReturn(scope);

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "wrong-key", c));
        assertEquals("ERR_IDEMPOTENCY_KEY_MISMATCH", ex.getCode());
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        verify(watermarkStore, never()).reserveBatchWithBody(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void checksumConflictOnSameRange() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(10, 12, "chk-new");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(validator.validateAndSnapshot(eq(request), eq(scope))).thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(request.firstIngressSequence()))));
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 10L, 12L, "chk-new", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.rejected(
                        12L, "ERR_IDEMPOTENCY_CONFLICT",
                        "sequence range was accepted/reserved with a different checksum"));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertEquals("ERR_IDEMPOTENCY_CONFLICT", ex.getCode());
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        verify(kafkaProducer, never()).publishBatchTransactionally(any(TelemetryObservationBatch.class));
    }

    @Test
    void sequenceRegressionRejected() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(5, 8, "chk");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(validator.validateAndSnapshot(eq(request), eq(scope))).thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(request.firstIngressSequence()))));
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 5L, 8L, "chk", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.rejected(
                        12L, "ERR_SEQUENCE_REGRESSION", "sequence already accepted"));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertEquals("ERR_SEQUENCE_REGRESSION", ex.getCode());
    }

    @Test
    void sequenceGapRejected() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(20, 22, "chk");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(validator.validateAndSnapshot(eq(request), eq(scope))).thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(request.firstIngressSequence()))));
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 20L, 22L, "chk", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.rejected(
                        12L, "ERR_SEQUENCE_GAP", "unexpected sequence gap"));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertEquals("ERR_SEQUENCE_GAP", ex.getCode());
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void happyPathPublishesAndFinalizesWatermark() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(13, 15, "chk-new");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(validator.validateAndSnapshot(eq(request), eq(scope))).thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(request.firstIngressSequence()))));
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 13L, 15L, "chk-new", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.reserved(12L, PENDING_ID));

        AgentTelemetryAckResponse ack = service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c);
        assertEquals(15L, ack.acceptedThroughIngressSequence());
        assertEquals("sensor-infra-01", ack.sensorId());
        verify(kafkaProducer).publishBatchTransactionally(any(TelemetryObservationBatch.class));
        verify(watermarkStore).claimPublisherLeaseExact(
                tenantId, "sensor-infra-01", STREAM, 13L, 15L, "chk-new", "batch-1", "corr-1", BODY_SHA, PENDING_ID);
        verify(watermarkStore).finalizeReservedBatch(
                tenantId, "sensor-infra-01", STREAM, 13L, 15L, "chk-new", "batch-1", "corr-1",
                ownerToken, PUBLISHER_EPOCH);
        verify(watermarkStore, never()).releasePublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString(),
                any(), anyLong());
    }

    @Test
    void kafkaCommitThenWatermarkFailureAllowsRetryRepublish() {
        X509Certificate c = cert();
        AgentTelemetryBatchRequest request = req(13, 15, "chk-new");
        when(validator.resolveAuthority(c)).thenReturn(scope);
        when(validator.validateAndSnapshot(eq(request), eq(scope))).thenReturn(new AgentIngestionValidator.ValidatedBatch(obs(), List.of(binding(request.firstIngressSequence()))));
        when(watermarkStore.reserveBatchWithBody(
                tenantId, "sensor-infra-01", STREAM, 13L, 15L, "chk-new", "batch-1", "corr-1", BODY_SHA))
                .thenReturn(ReplayReservation.reserved(12L, PENDING_ID))
                .thenReturn(ReplayReservation.retryPending(12L, PENDING_ID));

        doThrow(new RuntimeException("PostgreSQL connection terminated unexpectedly"))
                .doNothing()
                .when(watermarkStore).finalizeReservedBatch(
                        eq(tenantId), eq("sensor-infra-01"), eq(STREAM), eq(13L), eq(15L),
                        eq("chk-new"), eq("batch-1"), eq("corr-1"), eq(ownerToken), eq(PUBLISHER_EPOCH));

        RuntimeException first = assertThrows(RuntimeException.class, () ->
                service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c));
        assertTrue(first.getMessage().contains("PostgreSQL connection terminated"));

        AgentTelemetryAckResponse ack = service.ingestAgentTelemetry("{}".getBytes(), request, "batch-1", c);
        assertEquals("ACCEPTED", ack.status());
        assertEquals(15L, ack.acceptedThroughIngressSequence());
        verify(kafkaProducer, times(2)).publishBatchTransactionally(any(TelemetryObservationBatch.class));
        verify(watermarkStore, times(2)).claimPublisherLeaseExact(
                tenantId, "sensor-infra-01", STREAM, 13L, 15L, "chk-new", "batch-1", "corr-1", BODY_SHA, PENDING_ID);
        verify(watermarkStore, times(1)).releasePublisherLease(
                eq(tenantId), eq("sensor-infra-01"), eq(STREAM), eq(13L), eq(15L),
                eq("chk-new"), eq("batch-1"), eq("corr-1"), eq(ownerToken), eq(PUBLISHER_EPOCH));
    }
}
