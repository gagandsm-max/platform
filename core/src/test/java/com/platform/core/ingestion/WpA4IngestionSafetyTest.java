package com.platform.core.ingestion;

import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import com.platform.core.ingestion.replay.TelemetryWatermarkStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** WP-A4 / AVL-02F characterization of Core failure/ACK boundaries. POC / NOT_CERTIFIED. */
class WpA4IngestionSafetyTest {
    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-000000000011");
    private static final UUID OWNER = UUID.fromString("018f0e0a-0000-7000-8000-00000000cafe");
    private static final String SENSOR = "sensor-net-01";
    private static final String STREAM = "stream-00112233445566778899aabbccddeeff";
    private static final byte[] RAW = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private final IngestionValidator validator = mock(IngestionValidator.class);
    private final TelemetryWatermarkStore store = mock(TelemetryWatermarkStore.class);
    private final KafkaTelemetryProducer kafka = mock(KafkaTelemetryProducer.class);
    private final X509Certificate cert = mock(X509Certificate.class);
    private final IngestionMetrics metrics = new IngestionMetrics();
    private final SensorScope scope = new SensorScope(SENSOR, TENANT, null, Set.of(ENTITY), true);
    private final SensorIngestionService service = new SensorIngestionService(validator,
            mock(SensorAuthorityResolver.class), store, kafka, metrics);
    private final TelemetryBatchRequest request = new TelemetryBatchRequest(
            1, SENSOR, STREAM, "batch-2", 2, 3, "sum-2", List.of());
    private final TelemetryObservationBatch observations = TelemetryObservationBatch.ofNumeric(List.of(
            new CanonicalObservation(TENANT.toString(), ENTITY.toString(), "cpu.util", SENSOR,
                    Instant.parse("2026-12-12T08:00:00Z"), 42.0, 1, 0, "2", "snmp")));

    @BeforeEach void setup() {
        when(validator.resolveAuthority(cert)).thenReturn(scope);
        when(validator.validateAndExtract(RAW, request, scope)).thenReturn(observations);
        when(store.reserveBatch(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2"))
                .thenReturn(ReplayReservation.reserved(1L));
        when(store.claimPublisherLease(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2"))
                .thenReturn(PublisherClaimResult.claimed(OWNER, 1L));
    }

    private void noFinalize() {
        verify(store, never()).finalizeReservedBatch(any(), anyString(), anyString(),
                anyLong(), anyLong(), anyString(), anyString(), any(), anyLong());
    }

    @Test void rejectionBeforePublicationReturnsErrorAndNeverFinalizes() {
        when(store.reserveBatch(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2"))
                .thenReturn(ReplayReservation.rejected(1L, "ERR_PREVIOUS_BATCH_PENDING", "previous batch unsettled"));
        var failure = assertThrows(IngestionException.class,
                () -> service.ingestTelemetry(RAW, request, "batch-2", cert));
        assertEquals("ERR_PREVIOUS_BATCH_PENDING", failure.getCode());
        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertEquals(1L, metrics.getPreviousBatchPending());
        assertEquals(1L, metrics.getBatchesRejected());
        assertEquals("ERR_PREVIOUS_BATCH_PENDING", metrics.getLastError());
        verifyNoInteractions(kafka);
        verify(store, never()).claimPublisherLease(any(), anyString(), anyString(),
                anyLong(), anyLong(), anyString(), anyString());
        noFinalize();
    }

    @Test void busyPublisherReturnsVisibleRetryableErrorAndNoAckOrFinalize() {
        when(store.claimPublisherLease(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2"))
                .thenReturn(PublisherClaimResult.busy());
        var failure = assertThrows(IngestionException.class,
                () -> service.ingestTelemetry(RAW, request, "batch-2", cert));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, failure.getStatus());
        assertEquals("ERR_BATCH_PUBLICATION_IN_PROGRESS", failure.getCode());
        assertEquals(1L, metrics.getPublisherLeaseContentions());
        verifyNoInteractions(kafka);
        noFinalize();
    }

    @Test void failedPublicationNeverReturnsAckAndPreservesPendingReservation() {
        doThrow(new IngestionException(HttpStatus.SERVICE_UNAVAILABLE, "ERR_KAFKA_PUBLICATION_FAILED", "fixture"))
                .when(kafka).publishBatchTransactionally(observations);
        var failure = assertThrows(IngestionException.class,
                () -> service.ingestTelemetry(RAW, request, "batch-2", cert));
        assertEquals("ERR_KAFKA_PUBLICATION_FAILED", failure.getCode());
        assertEquals(1L, metrics.getKafkaFailures());
        assertFalse(metrics.getLastError().isBlank());
        noFinalize();
        verify(store).releasePublisherLease(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2", OWNER, 1L);
    }

    @Test void uncertainFinalizeNeverReturnsAckEvenIfLeaseReleaseAlsoFails() {
        var finalizeFailure = new IllegalStateException("fixture finalize failure");
        doThrow(finalizeFailure).when(store).finalizeReservedBatch(
                TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2", OWNER, 1L);
        doThrow(new IllegalStateException("fixture lease release failure")).when(store).releasePublisherLease(
                TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2", OWNER, 1L);
        assertSame(finalizeFailure, assertThrows(IllegalStateException.class,
                () -> service.ingestTelemetry(RAW, request, "batch-2", cert)));
        assertEquals(1L, metrics.getFinalizeFailures());
        assertFalse(metrics.getLastError().isBlank());
        var order = inOrder(kafka, store);
        order.verify(kafka).publishBatchTransactionally(observations);
        order.verify(store).finalizeReservedBatch(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2", OWNER, 1L);
        order.verify(store).releasePublisherLease(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2", OWNER, 1L);
    }
}
