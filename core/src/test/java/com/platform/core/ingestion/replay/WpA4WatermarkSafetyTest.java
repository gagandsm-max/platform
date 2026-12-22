package com.platform.core.ingestion.replay;

import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** WP-A4 / AVL-02F durable pending safety, not terminal settlement or recovery. POC / NOT_CERTIFIED. */
@Tag("postgres")
class WpA4WatermarkSafetyTest {
    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private static final String STREAM = "stream-00112233445566778899aabbccddeeff";
    private static final String SENSOR = "sensor-wp-a4-pending";
    private PostgresTestSupport pg;
    private PostgresTelemetryWatermarkStore store;

    @BeforeEach void setup() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        store = new PostgresTelemetryWatermarkStore(pg.jdbc(), new DataSourceTransactionManager(pg.dataSource()));
        pg.jdbc().update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'Test Tenant', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                ON CONFLICT (tenant_id) DO NOTHING
                """, TENANT);
    }

    @AfterEach void tearDown() {
        if (pg != null) pg.stop();
    }

    private Map<String, Object> row() {
        return pg.jdbc().queryForMap("""
                SELECT acked_through_sequence, pending_first_sequence, pending_last_sequence,
                       pending_checksum, pending_batch_id, pending_publisher_owner
                  FROM platform.sensor_telemetry_watermark WHERE tenant_id=? AND sensor_id=?
                """, TENANT, SENSOR);
    }

    @Test void failedPublicationReleaseCannotAdvanceOrSkipPendingRange() {
        assertEquals(ReplayReservation.Status.RESERVED,
                store.reserveBatch(TENANT, SENSOR, STREAM, 1L, 1L, "sum-1", "batch-1").status());
        var first = store.claimPublisherLease(TENANT, SENSOR, STREAM, 1L, 1L, "sum-1", "batch-1");
        assertEquals(PublisherClaimResult.Status.CLAIMED, first.status());
        store.finalizeReservedBatch(TENANT, SENSOR, STREAM, 1L, 1L, "sum-1", "batch-1",
                first.ownerToken(), first.publisherEpoch());
        assertEquals(1L, ((Number) row().get("acked_through_sequence")).longValue());

        assertEquals(ReplayReservation.Status.RESERVED,
                store.reserveBatch(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2").status());
        var claim = store.claimPublisherLease(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2");
        assertEquals(PublisherClaimResult.Status.CLAIMED, claim.status());
        // Failed publication path: lease release does not settle the batch.
        store.releasePublisherLease(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2",
                claim.ownerToken(), claim.publisherEpoch());
        var original = row();
        assertEquals(1L, ((Number) original.get("acked_through_sequence")).longValue());
        assertEquals(2L, ((Number) original.get("pending_first_sequence")).longValue());
        assertEquals(3L, ((Number) original.get("pending_last_sequence")).longValue());
        assertEquals("sum-2", original.get("pending_checksum"));
        assertEquals("batch-2", original.get("pending_batch_id"));
        assertNull(original.get("pending_publisher_owner"));

        var later = store.reserveBatch(TENANT, SENSOR, STREAM, 4L, 4L, "sum-4", "batch-4");
        assertEquals(ReplayReservation.Status.REJECTED, later.status());
        assertEquals("ERR_PREVIOUS_BATCH_PENDING", later.rejectionCode());
        assertEquals(1L, later.ackedThroughSequence());
        assertEquals(original, row());

        var changed = store.reserveBatch(TENANT, SENSOR, STREAM, 2L, 3L, "changed", "batch-2");
        assertEquals(ReplayReservation.Status.REJECTED, changed.status());
        assertEquals("ERR_IDEMPOTENCY_CONFLICT", changed.rejectionCode());
        assertEquals(original, row());

        assertThrows(IllegalStateException.class, () ->
                store.finalizeReservedBatch(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2",
                        claim.ownerToken(), claim.publisherEpoch()));
        assertEquals(original, row(), "released publisher must not advance durable watermark");
        var exact = store.reserveBatch(TENANT, SENSOR, STREAM, 2L, 3L, "sum-2", "batch-2");
        assertEquals(ReplayReservation.Status.RETRY_PENDING, exact.status());
        assertEquals(1L, exact.ackedThroughSequence());
        assertEquals(original, row());
        // Deliberately no finalize, no terminal rejection settlement, and no skip/recovery requirement.
    }
}
