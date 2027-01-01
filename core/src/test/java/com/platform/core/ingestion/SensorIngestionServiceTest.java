package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.authority.TestSensorAuthorityResolver;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.dto.ValidatedTelemetryBatch;
import com.platform.core.ingestion.dto.TelemetryAckResponse;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.TelemetryWatermarkStore;
import com.platform.core.ingestion.replay.ReplayReservation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SensorIngestionServiceTest {

    private IngestionValidator validator;
    private SensorAuthorityResolver authorityResolver;
    private TelemetryWatermarkStore watermarkStore;
    private KafkaTelemetryProducer kafkaProducer;
    private IngestionMetrics metrics;
    private SensorIngestionService service;

    private final UUID tenantId = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private final UUID entityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000011");
    private final SensorScope testScope = new SensorScope("sensor-net-01", tenantId, null, Set.of(entityId), true);
    private final UUID ownerToken = UUID.fromString("018f0e0a-0000-7000-8000-00000000cafe");
    private static final long PUBLISHER_EPOCH = 1L;

    @BeforeEach
    void setUp() {
        validator = mock(IngestionValidator.class);
        authorityResolver = mock(SensorAuthorityResolver.class);
        watermarkStore = mock(TelemetryWatermarkStore.class);
        kafkaProducer = mock(KafkaTelemetryProducer.class);
        metrics = new IngestionMetrics();
        service = new SensorIngestionService(validator, authorityResolver, watermarkStore, kafkaProducer, metrics);
        when(watermarkStore.reserveBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0));
        when(watermarkStore.claimPublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(PublisherClaimResult.claimed(ownerToken, PUBLISHER_EPOCH));
    }

    private X509Certificate createMockCert(String cn) {
        X509Certificate cert = mock(X509Certificate.class);
        when(cert.getSubjectX500Principal()).thenReturn(new javax.security.auth.x500.X500Principal("CN=" + cn));
        return cert;
    }

    @Test
    void testClaimedSensorIdMismatchingCertCnDoesNotRejectInService() {
        // CN is not authority: mismatched CN must not produce ERR_AUTH_IDENTITY_MISMATCH in the service.
        X509Certificate cert = createMockCert("totally-different-cn");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-1", 100, 105, "sum-123", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "105", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        TelemetryAckResponse ack = service.ingestTelemetry(rawBody, req, "b-1", cert);
        assertEquals("ACCEPTED", ack.status());
        assertEquals("sensor-net-01", ack.sensorIdentity());
        verify(validator).resolveAuthority(cert);
    }

    @Test
    void testSuccessfulIngestionPublishesAtomicallyAndUpdatesDurableWatermark() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-1", 100, 105, "sum-123", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "105", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        TelemetryAckResponse ack = service.ingestTelemetry(rawBody, req, "b-1", cert);

        assertNotNull(ack);
        assertEquals("ACCEPTED", ack.status());
        assertEquals(105L, ack.acceptedThroughSequence());
        assertEquals("sensor-net-01", ack.sensorIdentity());

        verify(kafkaProducer, times(1)).publishSensorBatchTransactionally(new ValidatedTelemetryBatch(observations, List.of()));
        verify(watermarkStore, times(1)).reserveBatch(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-123"), eq("b-1")
        );
        verify(watermarkStore, times(1)).claimPublisherLease(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-123"), eq("b-1")
        );
        verify(watermarkStore, times(1)).finalizeReservedBatch(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-123"), eq("b-1"),
                eq(ownerToken), eq(PUBLISHER_EPOCH)
        );
        verify(watermarkStore, never()).releasePublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void expiredDrainWindowRejectsBeforeReservationOrPublication() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-1", 100, 100, "sum-123", List.of());
        byte[] rawBody = "{}".getBytes();
        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01",
                        Instant.now(), 42.0, 1, 0, "100", "snmp")));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));
        var fence = mock(com.platform.core.sensorcontrol.pollgrant.LabPollDrainFence.class);
        doThrow(new IngestionException(HttpStatus.FORBIDDEN,
                com.platform.core.sensorcontrol.pollgrant.LabPollDrainFence.ERROR_CODE, "expired"))
                .when(fence).check(testScope, observations);
        service.setDrainFence(fence);

        IngestionException error = assertThrows(IngestionException.class,
                () -> service.ingestTelemetry(rawBody, req, "b-1", cert));
        assertEquals("ERR_SENSOR_POLL_DRAIN_EXPIRED", error.getCode());
        verifyNoInteractions(watermarkStore, kafkaProducer);
    }

    @Test
    void testIdempotencyKeyMismatchRejectsBeforeReserve() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-1", 100, 105, "sum-123", List.of());
        when(validator.resolveAuthority(cert)).thenReturn(testScope);

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestTelemetry("{}".getBytes(), req, "other-key", cert));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        assertEquals("ERR_IDEMPOTENCY_KEY_MISMATCH", ex.getCode());

        verify(watermarkStore, never()).reserveBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
    }

    @Test
    void alertCheckFailureDoesNotStopAcceptedMeasurements() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-1", 100, 105, "sum-123", List.of());
        byte[] rawBody = "{}".getBytes();
        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "icmp.packet_loss_pct", "sensor-net-01", Instant.now(), 100.0, 2, 0, "105", "icmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        com.platform.core.domain.alert.ThresholdAlertService alerts =
                mock(com.platform.core.domain.alert.ThresholdAlertService.class);
        doThrow(new IllegalStateException("alert store unavailable")).when(alerts).evaluate(any());
        service.setThresholdAlerts(alerts);

        TelemetryAckResponse ack = service.ingestTelemetry(rawBody, req, "b-1", cert);

        assertEquals("ACCEPTED", ack.status());
        assertEquals(105L, ack.acceptedThroughSequence());
        verify(kafkaProducer).publishSensorBatchTransactionally(new ValidatedTelemetryBatch(observations, List.of()));
        verify(watermarkStore).finalizeReservedBatch(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-123"), eq("b-1"),
                eq(ownerToken), eq(PUBLISHER_EPOCH));
        verify(alerts).evaluate(observations.numericObservations());
    }

    @Test
    void testExactRetryReturnsCachedWatermarkWithoutRepublishing() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-1", 100, 105, "sum-123", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "105", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        when(watermarkStore.reserveBatch(
                tenantId, "sensor-net-01", "epoch-1", 100L, 105L, "sum-123", "b-1"))
                .thenReturn(ReplayReservation.alreadyAcked(105L));

        TelemetryAckResponse ack = service.ingestTelemetry(rawBody, req, "b-1", cert);

        assertNotNull(ack);
        assertEquals("ACCEPTED", ack.status());
        assertEquals(105L, ack.acceptedThroughSequence());
        assertEquals("sensor-net-01", ack.sensorIdentity());

        // Exact accepted replay does not claim, republish, or finalize again.
        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
        verify(watermarkStore, never()).claimPublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
        verify(watermarkStore, never()).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void testConflictingRetryRejectsWithConflict() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-1", 100, 105, "sum-DIFFERENT", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "105", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        when(watermarkStore.reserveBatch(
                tenantId, "sensor-net-01", "epoch-1", 100L, 105L, "sum-DIFFERENT", "b-1"))
                .thenReturn(ReplayReservation.rejected(
                        105L, "ERR_IDEMPOTENCY_CONFLICT",
                        "sequence range was accepted/reserved with a different checksum"));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestTelemetry(rawBody, req, "b-1", cert));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("ERR_IDEMPOTENCY_CONFLICT", ex.getCode());

        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
        verify(watermarkStore, never()).claimPublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
    }

    @Test
    void testSequenceRegressionRejects() {
        X509Certificate cert = createMockCert("sensor-net-01");
        // Regressed batch: firstSequence 95 is <= watermark 105
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-old", 95, 99, "sum-old", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "99", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        when(watermarkStore.reserveBatch(
                tenantId, "sensor-net-01", "epoch-1", 95L, 99L, "sum-old", "b-old"))
                .thenReturn(ReplayReservation.rejected(
                        105L, "ERR_SEQUENCE_REGRESSION", "sequence already accepted"));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestTelemetry(rawBody, req, "b-old", cert));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("ERR_SEQUENCE_REGRESSION", ex.getCode());

        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
    }

    @Test
    void testSequenceGapRejects() {
        X509Certificate cert = createMockCert("sensor-net-01");
        // Gapped batch: watermark is 105, but incoming firstSequence is 120 (expected 106)
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-gap", 120, 125, "sum-gap", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "125", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        when(watermarkStore.reserveBatch(
                tenantId, "sensor-net-01", "epoch-1", 120L, 125L, "sum-gap", "b-gap"))
                .thenReturn(ReplayReservation.rejected(
                        105L, "ERR_SEQUENCE_GAP", "unexpected sequence gap"));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestTelemetry(rawBody, req, "b-gap", cert));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        assertEquals("ERR_SEQUENCE_GAP", ex.getCode());

        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
    }

    @Test
    void testUnexpectedDurableStreamChangeRejectsBeforeKafka() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(
                1, "sensor-net-01", "stream-new", "b-stream-change",
                1, 1, "sum-stream-change", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(
                        tenantId.toString(), entityId.toString(), "cpu.util",
                        "sensor-net-01", Instant.now(), 42.0, 1, 0,
                        "stream-new:1", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));
        when(watermarkStore.reserveBatch(
                tenantId, "sensor-net-01", "stream-new",
                1L, 1L, "sum-stream-change", "b-stream-change"))
                .thenReturn(ReplayReservation.rejected(
                        105L, "ERR_SENSOR_STREAM_CHANGED",
                        "explicit continuity reset/re-enrollment is required"));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestTelemetry(rawBody, req, "b-stream-change", cert));

        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("ERR_SENSOR_STREAM_CHANGED", ex.getCode());
        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
        verify(watermarkStore, never()).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void testPublisherLeaseBusyRejectsWithoutKafka() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-busy", 1, 1, "sum-busy", List.of());
        byte[] rawBody = "{}".getBytes();
        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "1", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));
        when(watermarkStore.claimPublisherLease(
                tenantId, "sensor-net-01", "epoch-1", 1L, 1L, "sum-busy", "b-busy"))
                .thenReturn(PublisherClaimResult.busy());

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestTelemetry(rawBody, req, "b-busy", cert));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, ex.getStatus());
        assertEquals("ERR_BATCH_PUBLICATION_IN_PROGRESS", ex.getCode());
        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
        verify(watermarkStore, never()).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void testKafkaFailurePreventsWatermarkUpdateAndThrows() {
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-2", 1, 1, "sum-fail", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "1", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        doThrow(new IngestionException(HttpStatus.SERVICE_UNAVAILABLE, "ERR_KAFKA_PUBLICATION_FAILED", "Kafka down"))
                .when(kafkaProducer).publishSensorBatchTransactionally(new ValidatedTelemetryBatch(observations, List.of()));

        IngestionException ex = assertThrows(IngestionException.class, () ->
                service.ingestTelemetry(rawBody, req, "b-2", cert));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatus());
        assertEquals("ERR_KAFKA_PUBLICATION_FAILED", ex.getCode());

        // Reservation remains pending for exact retry; ACK watermark MUST NOT finalize.
        verify(watermarkStore, never()).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
        verify(watermarkStore, times(1)).releasePublisherLease(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(1L), eq(1L), eq("sum-fail"), eq("b-2"),
                eq(ownerToken), eq(PUBLISHER_EPOCH)
        );
    }

    @Test
    void testKafkaCommitSucceedsButPostgresWatermarkThrowsNoAckAndRetryRepublishesCleanly() {
        // Fault injection: the durable reservation is committed, Kafka publication succeeds,
        // but PostgreSQL finalize fails before ACK. The exact retry sees RETRY_PENDING,
        // republishes the same stable observation identity, then finalizes successfully.
        X509Certificate cert = createMockCert("sensor-net-01");
        TelemetryBatchRequest req = new TelemetryBatchRequest(1, "sensor-net-01", "epoch-1", "b-fault", 100, 105, "sum-fault", List.of());
        byte[] rawBody = "{}".getBytes();

        TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
                new CanonicalObservation(tenantId.toString(), entityId.toString(), "cpu.util", "sensor-net-01", Instant.now(), 42.0, 1, 0, "105", "snmp")
        ));
        when(validator.resolveAuthority(cert)).thenReturn(testScope);
        when(validator.validateAndExtractSensorBatch(rawBody, req, testScope)).thenReturn(new ValidatedTelemetryBatch(observations, List.of()));

        when(watermarkStore.reserveBatch(
                tenantId, "sensor-net-01", "epoch-1", 100L, 105L, "sum-fault", "b-fault"))
                .thenReturn(ReplayReservation.reserved(99L))
                .thenReturn(ReplayReservation.retryPending(99L));

        doThrow(new RuntimeException("PostgreSQL connection terminated unexpectedly"))
                .doNothing()
                .when(watermarkStore).finalizeReservedBatch(
                        eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L),
                        eq("sum-fault"), eq("b-fault"), eq(ownerToken), eq(PUBLISHER_EPOCH));

        // Ingestion call 1 fails -> NO ACK to Sensor!
        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                service.ingestTelemetry(rawBody, req, "b-fault", cert));
        assertTrue(ex.getMessage().contains("PostgreSQL connection terminated"));

        // Attempt 2 (Sensor retry of same batch):
        TelemetryAckResponse ack = service.ingestTelemetry(rawBody, req, "b-fault", cert);
        assertNotNull(ack);
        assertEquals("ACCEPTED", ack.status());
        assertEquals(105L, ack.acceptedThroughSequence());

        // Kafka published twice (at-least-once replay with identical deterministic observation IDs)
        verify(kafkaProducer, times(2)).publishSensorBatchTransactionally(new ValidatedTelemetryBatch(observations, List.of()));
        verify(watermarkStore, times(2)).reserveBatch(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-fault"), eq("b-fault")
        );
        verify(watermarkStore, times(2)).claimPublisherLease(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-fault"), eq("b-fault")
        );
        verify(watermarkStore, times(2)).finalizeReservedBatch(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-fault"), eq("b-fault"),
                eq(ownerToken), eq(PUBLISHER_EPOCH)
        );
        verify(watermarkStore, times(1)).releasePublisherLease(
                eq(tenantId), eq("sensor-net-01"), eq("epoch-1"), eq(100L), eq(105L), eq("sum-fault"), eq("b-fault"),
                eq(ownerToken), eq(PUBLISHER_EPOCH)
        );
    }

    @Test
    void testRejectedMixedContentBatchNoKafkaPublicationAndNoWatermarkUpdate() throws Exception {
        // MANDATORY P0 TEST 8 & 9:
        // Use a REAL IngestionValidator with real authority resolver to prove that a rejected
        // mixed-content batch causes ZERO Kafka publication and ZERO PostgreSQL watermark update.
        // Do not mock away the validator result.
        TestSensorAuthorityResolver realResolver = new TestSensorAuthorityResolver();
        realResolver.registerScope("sensor-net-01", testScope);
        IngestionValidator realValidator = new IngestionValidator(new ObjectMapper().findAndRegisterModules(), realResolver, metrics);
        SensorIngestionService serviceWithRealValidator = new SensorIngestionService(
                realValidator, realResolver, watermarkStore, kafkaProducer, metrics
        );

        X509Certificate cert = createMockCert("sensor-net-01");

        // Mixed observation record: 1 valid numeric observation, 1 non-numeric text observation
        String recordJson = "{\"sequence\":1,\"type\":\"SNMP_OBSERVATION_BATCH\",\"payload\":{" +
                "\"tenantId\":\"" + tenantId + "\"," +
                "\"entityId\":\"" + entityId + "\"," +
                "\"collectedAt\":\"2026-09-09T10:00:00Z\"," +
                "\"protocol\":\"SNMP\"," +
                "\"protocolPayload\":{\"observations\":[" +
                "{\"oid\":\".1.3.6.1.2.1.1.3.0\",\"status\":\"VALUE\",\"value\":{\"unsigned\":12345}}," +
                "{\"oid\":\".1.3.6.1.2.1.1.1.0\",\"status\":\"VALUE\",\"value\":{\"text\":\"Linux Router\"}}" +
                "]}}}";

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(recordJson.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) sb.append(String.format("%02x", b));

        String json = "{\"schemaVersion\":1,\"sensorId\":\"sensor-net-01\",\"bootEpoch\":\"epoch-1\",\"batchId\":\"b-mixed\",\"firstSequence\":1,\"lastSequence\":1,\"checksum\":\""
                + sb + "\",\"records\":[" + recordJson + "]}";
        TelemetryBatchRequest req = new ObjectMapper().readValue(json, TelemetryBatchRequest.class);
        byte[] rawBody = json.getBytes(StandardCharsets.UTF_8);

        IngestionException ex = assertThrows(IngestionException.class, () ->
                serviceWithRealValidator.ingestTelemetry(rawBody, req, "b-mixed", cert));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        assertEquals("ERR_NON_NUMERIC_RECORD", ex.getCode());

        // Prove 8: No Kafka publication
        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
        // Prove 9: invalid source data never reaches durable replay reservation/finalization.
        verify(watermarkStore, never()).reserveBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
        verify(watermarkStore, never()).claimPublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
        verify(watermarkStore, never()).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    // ISSUE #218 — BUILD-020 icmp_observation_v1 acceptance on the service path.
    private static final String GO_SPOOL_CREATED_AT = "2026-10-11T14:00:00Z";

    private SensorIngestionService serviceWithRealValidator() {
        TestSensorAuthorityResolver realResolver = new TestSensorAuthorityResolver();
        realResolver.registerScope("sensor-net-01", testScope);
        IngestionValidator realValidator = new IngestionValidator(
                new ObjectMapper().findAndRegisterModules(), realResolver, metrics);
        return new SensorIngestionService(realValidator, realResolver, watermarkStore, kafkaProducer, metrics);
    }

    /**
     * Source-faithful BUILD-020 Envelope+Evidence as produced by
     * sensor/internal/integration/icmp/executor.go (icmp_observation_v1).
     */
    private String build020IcmpObservationEnvelopePayload() {
        return "{"
                + "\"schemaVersion\":1,"
                + "\"batchId\":\"icmp-aabbccddeeff00112233445566778899\","
                + "\"recordType\":\"icmp_observation_v1\","
                + "\"collectedAt\":\"" + GO_SPOOL_CREATED_AT + "\","
                + "\"sensorId\":\"sensor-net-01\","
                + "\"tenantId\":\"" + tenantId + "\","
                + "\"entityId\":\"" + entityId + "\","
                + "\"job\":{\"jobId\":\"icmp-job-1\",\"assignmentKey\":\"icmp-assign-1\",\"assignmentVersion\":1,\"attempt\":1},"
                + "\"protocol\":\"ICMP\","
                + "\"protocolVersion\":\"4\","
                + "\"operation\":\"ECHO\","
                + "\"status\":\"COLLECTED\","
                + "\"quality\":\"GOOD\","
                + "\"protocolSchemaVersion\":1,"
                + "\"protocolPayload\":{"
                + "\"schemaVersion\":1,"
                + "\"target\":\"127.0.0.1\","
                + "\"ipVersion\":4,"
                + "\"source\":\"SENSOR_PING_SOCKET\","
                + "\"startedAt\":\"2026-10-11T13:59:59.900Z\","
                + "\"completedAt\":\"" + GO_SPOOL_CREATED_AT + "\","
                + "\"requestedSamples\":2,"
                + "\"received\":2,"
                + "\"packetLossPct\":0.0,"
                + "\"minRttMicros\":120,"
                + "\"avgRttMicros\":150,"
                + "\"maxRttMicros\":180,"
                + "\"samples\":["
                + "{\"sequence\":1,\"success\":true,\"rttMicros\":120},"
                + "{\"sequence\":2,\"success\":true,\"rttMicros\":180}"
                + "]"
                + "}"
                + "}";
    }

    private String snmpNumericObservationEnvelopePayload(long unsignedValue) {
        return "{"
                + "\"schemaVersion\":1,"
                + "\"batchId\":\"snmp-aabbccddeeff00112233445566778899\","
                + "\"recordType\":\"SNMP_OBSERVATION_BATCH\","
                + "\"collectedAt\":\"" + GO_SPOOL_CREATED_AT + "\","
                + "\"sensorId\":\"sensor-net-01\","
                + "\"tenantId\":\"" + tenantId + "\","
                + "\"entityId\":\"" + entityId + "\","
                + "\"job\":{\"jobId\":\"snmp-job-1\",\"assignmentKey\":\"snmp-assign-1\",\"assignmentVersion\":1,\"attempt\":1},"
                + "\"protocol\":\"SNMP\","
                + "\"protocolVersion\":\"2c\","
                + "\"operation\":\"GET\","
                + "\"status\":\"COLLECTED\","
                + "\"quality\":\"GOOD\","
                + "\"protocolSchemaVersion\":1,"
                + "\"protocolPayload\":{"
                + "\"schemaVersion\":1,"
                + "\"version\":\"2c\","
                + "\"operation\":\"GET\","
                + "\"collectedAt\":\"" + GO_SPOOL_CREATED_AT + "\","
                + "\"observations\":[{"
                + "\"oid\":\".1.3.6.1.2.1.1.3.0\","
                + "\"sourceOid\":\".1.3.6.1.2.1.1.3.0\","
                + "\"berType\":66,"
                + "\"berTypeName\":\"Gauge32\","
                + "\"collectedAt\":\"" + GO_SPOOL_CREATED_AT + "\","
                + "\"quality\":\"GOOD\","
                + "\"status\":\"VALUE\","
                + "\"value\":{\"kind\":\"UNSIGNED\",\"unsigned\":" + unsignedValue + "}"
                + "}]"
                + "}"
                + "}";
    }

    /**
     * Faithful Go spool.Record wire JSON. Payload is base64; checksum is SHA-256
     * of unencoded payload bytes; id follows rec-%020d-%s. Outer batch checksum
     * hashes these exact serialized record bytes (uploader.makeBatch).
     */
    private String goStyleSpoolRecordJson(long sequence, String recordType, String payloadUtf8)
            throws Exception {
        byte[] payloadBytes = payloadUtf8.getBytes(StandardCharsets.UTF_8);
        String payloadChecksum = sha256Hex(payloadBytes);
        String recordId = String.format("rec-%020d-%s", sequence, payloadChecksum.substring(0, 16));
        String payloadB64 = Base64.getEncoder().encodeToString(payloadBytes);
        return "{"
                + "\"schemaVersion\":1,"
                + "\"sequence\":" + sequence + ","
                + "\"id\":\"" + recordId + "\","
                + "\"class\":\"METRIC\","
                + "\"type\":\"" + recordType + "\","
                + "\"createdAt\":\"" + GO_SPOOL_CREATED_AT + "\","
                + "\"contentLength\":" + payloadBytes.length + ","
                + "\"checksum\":\"" + payloadChecksum + "\","
                + "\"payload\":\"" + payloadB64 + "\""
                + "}";
    }

    private String build020IcmpRecordJson(long sequence) throws Exception {
        return goStyleSpoolRecordJson(sequence, "icmp_observation_v1", build020IcmpObservationEnvelopePayload());
    }

    private String snmpNumericGoStyleRecordJson(long sequence, long unsignedValue) throws Exception {
        return goStyleSpoolRecordJson(
                sequence, "SNMP_OBSERVATION_BATCH", snmpNumericObservationEnvelopePayload(unsignedValue));
    }

    private String corruptBase64GoStyleRecordJson(long sequence) throws Exception {
        byte[] authenticPayload = build020IcmpObservationEnvelopePayload().getBytes(StandardCharsets.UTF_8);
        String payloadChecksum = sha256Hex(authenticPayload);
        String recordId = String.format("rec-%020d-%s", sequence, payloadChecksum.substring(0, 16));
        return "{"
                + "\"schemaVersion\":1,"
                + "\"sequence\":" + sequence + ","
                + "\"id\":\"" + recordId + "\","
                + "\"class\":\"METRIC\","
                + "\"type\":\"icmp_observation_v1\","
                + "\"createdAt\":\"" + GO_SPOOL_CREATED_AT + "\","
                + "\"contentLength\":" + authenticPayload.length + ","
                + "\"checksum\":\"" + payloadChecksum + "\","
                + "\"payload\":\"!!!not-valid-base64!!!\""
                + "}";
    }

    private String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(bytes);
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private String sha256Of(String... recordJsons) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String recordJson : recordJsons) {
            digest.update(recordJson.getBytes(StandardCharsets.UTF_8));
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private void assertNoDurableSideEffects() {
        // Zero PG reservation/finalization, zero Kafka publication, zero Core ACK path.
        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
        verify(watermarkStore, never()).reserveBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
        verify(watermarkStore, never()).claimPublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
        verify(watermarkStore, never()).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
        verify(watermarkStore, never()).releasePublisherLease(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void issue218_goStyleSnmpNumericControlAcceptedWithNoIcmpRegression() throws Exception {
        SensorIngestionService realService = serviceWithRealValidator();
        X509Certificate cert = createMockCert("sensor-net-01");

        String snmp = snmpNumericGoStyleRecordJson(1, 12345);
        String checksum = sha256Of(snmp);
        String json = "{\"schemaVersion\":1,\"sensorId\":\"sensor-net-01\",\"bootEpoch\":\"epoch-1\","
                + "\"batchId\":\"b-snmp-gostyle-svc\",\"firstSequence\":1,\"lastSequence\":1,\"checksum\":\""
                + checksum + "\",\"records\":[" + snmp + "]}";
        TelemetryBatchRequest req = new ObjectMapper().readValue(json, TelemetryBatchRequest.class);

        // @BeforeEach already stubs reserved()+claimed(); prove Go-style SNMP still reaches durable ACK.
        TelemetryAckResponse ack = realService.ingestTelemetry(
                json.getBytes(StandardCharsets.UTF_8), req, "b-snmp-gostyle-svc", cert);
        assertEquals("ACCEPTED", ack.status());
        verify(kafkaProducer, times(1)).publishSensorBatchTransactionally(any(ValidatedTelemetryBatch.class));
        verify(watermarkStore, times(1)).reserveBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
        verify(watermarkStore, times(1)).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void issue218_corruptBase64PayloadFailsDifferentlyFromUnsupportedIcmpOnServicePath() throws Exception {
        SensorIngestionService realService = serviceWithRealValidator();
        X509Certificate cert = createMockCert("sensor-net-01");

        String corrupt = corruptBase64GoStyleRecordJson(1);
        String checksum = sha256Of(corrupt);
        String json = "{\"schemaVersion\":1,\"sensorId\":\"sensor-net-01\",\"bootEpoch\":\"epoch-1\","
                + "\"batchId\":\"b-corrupt-b64-svc\",\"firstSequence\":1,\"lastSequence\":1,\"checksum\":\""
                + checksum + "\",\"records\":[" + corrupt + "]}";
        TelemetryBatchRequest req = new ObjectMapper().readValue(json, TelemetryBatchRequest.class);

        IngestionException ex = assertThrows(IngestionException.class, () ->
                realService.ingestTelemetry(json.getBytes(StandardCharsets.UTF_8), req, "b-corrupt-b64-svc", cert));
        assertEquals("ERR_MALFORMED_RECORD_PAYLOAD", ex.getCode());
        assertNotEquals("ERR_UNSUPPORTED_RECORD_TYPE", ex.getCode());
        assertNoDurableSideEffects();
    }

    private TelemetryAckResponse ingestIcmpTestBatch(SensorIngestionService realService, String batchId,
                                                     String... records) throws Exception {
        String json = "{\"schemaVersion\":1,\"sensorId\":\"sensor-net-01\",\"bootEpoch\":\"epoch-1\","
                + "\"batchId\":\"" + batchId + "\",\"firstSequence\":1,\"lastSequence\":" + records.length
                + ",\"checksum\":\"" + sha256Of(records) + "\",\"records\":["
                + String.join(",", records) + "]}";
        TelemetryBatchRequest req = new ObjectMapper().readValue(json, TelemetryBatchRequest.class);
        return realService.ingestTelemetry(json.getBytes(StandardCharsets.UTF_8), req, batchId,
                createMockCert("sensor-net-01"));
    }

    @Test
    void issue218_sourceFaithfulIcmpBatchPublishedAndAcknowledged() throws Exception {
        TelemetryAckResponse ack = ingestIcmpTestBatch(serviceWithRealValidator(), "b-icmp-svc",
                build020IcmpRecordJson(1));
        assertEquals("ACCEPTED", ack.status());
        assertEquals(1, ack.acceptedThroughSequence());
        var captor = org.mockito.ArgumentCaptor.forClass(ValidatedTelemetryBatch.class);
        verify(kafkaProducer, times(1)).publishSensorBatchTransactionally(captor.capture());
        assertEquals(3, captor.getValue().metrics().numericObservations().size());
        verify(watermarkStore, times(1)).finalizeReservedBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void issue218_mixedAndReverseOrderIcmpBatchesPublishedAtomically() throws Exception {
        SensorIngestionService realService = serviceWithRealValidator();
        assertEquals("ACCEPTED", ingestIcmpTestBatch(realService, "b-icmp-mixed",
                snmpNumericGoStyleRecordJson(1, 12345), build020IcmpRecordJson(2)).status());
        assertEquals("ACCEPTED", ingestIcmpTestBatch(realService, "b-icmp-rev",
                build020IcmpRecordJson(1), snmpNumericGoStyleRecordJson(2, 67890)).status());
        var captor = org.mockito.ArgumentCaptor.forClass(ValidatedTelemetryBatch.class);
        verify(kafkaProducer, times(2)).publishSensorBatchTransactionally(captor.capture());
        for (ValidatedTelemetryBatch batch : captor.getAllValues()) {
            assertEquals(4, batch.metrics().numericObservations().size());
        }
    }

    @Test
    void issue218_invalidIcmpInMixedBatchRejectedBeforeDurableSideEffects() throws Exception {
        String invalid = build020IcmpObservationEnvelopePayload().replace("\"packetLossPct\":0.0", "\"packetLossPct\":50.0");
        String record = goStyleSpoolRecordJson(2, "icmp_observation_v1", invalid);
        IngestionException ex = assertThrows(IngestionException.class, () ->
                ingestIcmpTestBatch(serviceWithRealValidator(), "b-icmp-invalid",
                        snmpNumericGoStyleRecordJson(1, 12345), record));
        assertEquals("ERR_ICMP_INCONSISTENT_SAMPLES", ex.getCode());
        assertNoDurableSideEffects();
    }
}
