package com.platform.core.persistence;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Isolated fixture-backed repository readback for membership-sensitive collectionRevision.
 * Independently computes expected revision from SQL aggregates — not mocked service mapping.
 * Not alert-production E2E.
 */
@Tag("postgres")
class AlertCurrentRepositoryIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-03T12:05:00Z");

    private PostgresTestSupport pg;
    private JdbcTemplate jdbc;
    private AlertCurrentRepository repo;
    private final UUID tenant = UUID.fromString("018f0e11-0000-7000-8000-00000000a101");
    private final UUID entity = UUID.fromString("018f0e11-0000-7000-8000-00000000e101");
    private final UUID alertA = UUID.fromString("018f0e11-0000-7000-8000-00000000c901");
    private final UUID alertB = UUID.fromString("018f0e11-0000-7000-8000-00000000c902");
    private final UUID policy = UUID.fromString("018f0e11-0000-7000-8000-00000000f101");
    private boolean fixtureOwned;

    @BeforeEach
    void start() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        jdbc = pg.jdbc();
        repo = new AlertCurrentRepository(pg.namedJdbc());
        pg.tx().executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                    VALUES (?, 'alert-fixture', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                    """, tenant);
            jdbc.update("""
                    INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name,
                        lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at)
                    VALUES (?, ?, 'NETWORK_DEVICE', 'fixture-router', 'ACTIVE', ?, ?, 'fixture', ?, ?)
                    """, entity, tenant, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));
        });
        fixtureOwned = true;
    }

    @AfterEach
    void stop() {
        try {
            if (fixtureOwned) {
                pg.tx().executeWithoutResult(tx -> {
                    jdbc.update("DELETE FROM platform.alert_current WHERE tenant_id = ?", tenant);
                    jdbc.update("DELETE FROM platform.entity WHERE tenant_id = ? AND entity_id = ?", tenant, entity);
                    jdbc.update("DELETE FROM platform.tenant WHERE tenant_id = ?", tenant);
                });
            }
        } finally {
            if (pg != null) {
                pg.stop();
            }
        }
    }

    @Test
    void emptyStoreRevisionIsIndependentlyC0V0U0() {
        assertEquals("c0-v0-u0", repo.collectionRevision(tenant));
        assertEquals(expectedRevision(tenant), repo.collectionRevision(tenant));
        assertEquals(0L, repo.countFiltered(tenant, null, null, null, null, null, null, null));
    }

    @Test
    void membershipAndContentChangesMoveCollectionRevision() {
        repo.insert(row(alertA, "fixture/a", 1L, T0));
        String afterInsertA = repo.collectionRevision(tenant);
        assertEquals(expectedRevision(tenant), afterInsertA);
        assertTrue(afterInsertA.startsWith("c1-v1-u"), afterInsertA);
        assertEquals(1, repo.listFiltered(tenant, null, null, null, null, null, null, null, 50, 0).size());

        repo.insert(row(alertB, "fixture/b", 1L, T1));
        String afterInsertB = repo.collectionRevision(tenant);
        assertEquals(expectedRevision(tenant), afterInsertB);
        assertTrue(afterInsertB.startsWith("c2-v1-u"), afterInsertB);
        assertTrue(Long.parseLong(afterInsertB.substring(afterInsertB.lastIndexOf('u') + 1))
                > Long.parseLong(afterInsertA.substring(afterInsertA.lastIndexOf('u') + 1)));

        jdbc.update("UPDATE platform.alert_current SET version = 3, updated_at = ? WHERE alert_id = ?",
                Timestamp.from(T1.plusSeconds(30)), alertA);
        String afterBump = repo.collectionRevision(tenant);
        assertEquals(expectedRevision(tenant), afterBump);
        assertTrue(afterBump.startsWith("c2-v3-u"), afterBump);

        jdbc.update("DELETE FROM platform.alert_current WHERE alert_id = ?", alertB);
        String afterDelete = repo.collectionRevision(tenant);
        assertEquals(expectedRevision(tenant), afterDelete);
        assertTrue(afterDelete.startsWith("c1-v3-u"), afterDelete);
    }

    private String expectedRevision(UUID tenantId) {
        Map<String, Object> row = pg.namedJdbc().queryForMap(
                """
                SELECT COUNT(*)::bigint AS row_count,
                       COALESCE(MAX(version), 0)::bigint AS max_version,
                       COALESCE(EXTRACT(EPOCH FROM MAX(updated_at)) * 1000, 0)::bigint AS max_updated_ms
                  FROM platform.alert_current
                 WHERE tenant_id = :tenantId
                """,
                Map.of("tenantId", tenantId)
        );
        long count = ((Number) row.get("row_count")).longValue();
        long maxVersion = ((Number) row.get("max_version")).longValue();
        long maxUpdatedMs = ((Number) row.get("max_updated_ms")).longValue();
        return "c" + count + "-v" + maxVersion + "-u" + maxUpdatedMs;
    }

    private AlertCurrent row(UUID alertId, String key, long version, Instant at) {
        return new AlertCurrent(
                alertId, tenant, key, entity, policy, 1,
                "DEGRADED", "MAJOR", "HIGH", "NEW", null, null, null, List.of(),
                1, at, at, "fixture-ev", null, version, at, at
        );
    }
}
