package com.platform.core.migration;

import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Real PostgreSQL catalogue, transactional migration and budget constraint checks. */
@Tag("postgres")
class QualifiedWorkloadMigrationIntegrationTest {
    private static final String ORIGINAL_DROP =
            "DROP CONSTRAINT provisioning_resource_budget_used_check;";
    private static final String CORRECTED_DROP =
            "DROP CONSTRAINT provisioning_resource_budget_check;";
    private static final String ORIGINAL_V036_SHA256 =
            "c0e3d0f1d154943ed9ca8d5bcf1653e00cde1f20fd4acd92a8a49179ee165e65";
    private final MigrationCatalog catalog = new MigrationCatalog();
    private PostgresTestSupport pg;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        // External Compose mode retains its private fixture DB between methods.
        pg.jdbc().execute("DROP SCHEMA IF EXISTS platform CASCADE");
        pg.jdbc().execute("CREATE SCHEMA platform");
        pg.runner(throughV035()).applyPendingMigrations();
    }

    @AfterEach
    void tearDown() {
        if (pg != null) pg.stop();
    }

    @Test
    void catalogueOnlyVerifiesV034Constraint() {
        assertV034Constraint();
        assertEquals(35, history().size());
        assertNull(pg.jdbc().queryForObject(
                "SELECT to_regclass('platform.qualified_workload_model')::text", String.class));
    }

    @Test
    void unchangedOriginalV036FailsAndRollsBackEveryStatement() {
        assertV034Constraint();
        List<Map<String, Object>> before = history();
        MigrationDefinition v036 = v036();
        String original = catalog.loadSql(v036).replace(CORRECTED_DROP, ORIGINAL_DROP);
        // Pin the exact failed migration, not a weakened or invented failing DDL.
        assertEquals(ORIGINAL_V036_SHA256, MigrationCatalog.sha256(original));
        MigrationCatalog originalCatalog = new MigrationCatalog() {
            @Override public List<MigrationDefinition> load() {
                return catalog.load().stream().filter(d -> d.version().compareTo("V036") <= 0)
                        .map(d -> d.version().equals("V036")
                                ? new MigrationDefinition(d.version(), d.description(), d.resourcePath(),
                                        MigrationCatalog.sha256(original)) : d).toList();
            }
            @Override public String loadSql(MigrationDefinition definition) {
                return definition.version().equals("V036") ? original : catalog.loadSql(definition);
            }
        };
        MigrationException failure = assertThrows(MigrationException.class,
                () -> pg.runner(originalCatalog).applyPendingMigrations());
        assertEquals("MIGRATION_SQL_FAILED", failure.getCode());
        assertEquals("42704", sqlState(failure));
        assertEquals(before, history());
        assertNull(pg.jdbc().queryForObject(
                "SELECT to_regclass('platform.qualified_workload_model')::text", String.class));
        assertEquals(0, pg.jdbc().queryForObject("""
                SELECT count(*) FROM information_schema.columns
                 WHERE table_schema='platform' AND table_name='provisioning_resource_budget'
                   AND column_name IN ('recurring_generation','recurring_checksum',
                       'control_generation','control_checksum','qualification_sha256')
                """, Integer.class));
        assertEquals(0, pg.jdbc().queryForObject("""
                SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
                 WHERE n.nspname='platform' AND p.proname='reject_qualified_workload_model_change'
                """, Integer.class));
        assertV034Constraint();
    }

    @Test
    void correctedFullManifestAppliesAndRepeatPreservesExactHistory() {
        assertV034Constraint();
        assertOnlyAuthorizedDropChanged();
        List<Map<String, Object>> prefix = history();
        pg.migrate();
        List<Map<String, Object>> complete = history();
        assertEquals(catalog.load().size(), complete.size());
        assertEquals(prefix, complete.subList(0, prefix.size()));
        for (MigrationDefinition definition : catalog.load()) {
            assertEquals(definition.checksum(), pg.jdbc().queryForObject(
                    "SELECT checksum FROM platform.schema_history WHERE version=?",
                    String.class, definition.version()));
        }
        assertEquals(5, pg.jdbc().queryForObject("""
                SELECT count(*) FROM information_schema.columns
                 WHERE table_schema='platform' AND table_name='provisioning_resource_budget'
                   AND column_name IN ('recurring_generation','recurring_checksum',
                       'control_generation','control_checksum','qualification_sha256')
                """, Integer.class));
        assertNotNull(pg.jdbc().queryForObject(
                "SELECT to_regclass('platform.qualified_workload_model')::text", String.class));
        pg.migrate();
        assertEquals(complete, history());
    }

    @Test
    void appliedV036ChecksumMismatchIsRejectedWithoutChangingHistory() {
        assertV034Constraint();
        assertOnlyAuthorizedDropChanged();
        pg.migrate();
        List<Map<String, Object>> before = history();
        MigrationCatalog drift = new MigrationCatalog() {
            @Override public List<MigrationDefinition> load() {
                return catalog.load().stream().map(d -> d.version().equals("V036")
                        ? new MigrationDefinition(d.version(), d.description(), d.resourcePath(),
                                "0".repeat(64)) : d).toList();
            }
        };
        MigrationException failure = assertThrows(MigrationException.class,
                () -> pg.runner(drift).applyPendingMigrations());
        assertEquals("MIGRATION_CHECKSUM_MISMATCH", failure.getCode());
        assertEquals(before, history());
    }

    @Test
    void correctedBudgetRetainsSensorOverloadButRejectsStorageOverflowAndNegativeUse() {
        assertV034Constraint();
        assertOnlyAuthorizedDropChanged();
        UUID tenant = UUID.randomUUID();
        String sensor = "migration-" + UUID.randomUUID();
        pg.jdbc().update("INSERT INTO platform.tenant VALUES "
                + "(?,'Migration fixture','SINGLE','ACTIVE','UTC',now(),now())", tenant);
        pg.jdbc().update("INSERT INTO platform.sensor"
                + "(sensor_id,tenant_id,role,status,created_at,updated_at) "
                + "VALUES (?,?,'NETWORK','ACTIVE',now(),now())", sensor, tenant);
        insertBudget("SENSOR_CAPACITY", tenant, sensor, "retained", 5);
        pg.migrate();
        assertEquals(5, pg.jdbc().queryForObject("SELECT used::int FROM "
                + "platform.provisioning_resource_budget WHERE resource_id='retained'", Integer.class));
        insertBudget("SENSOR_CAPACITY", tenant, sensor, "overload", 11);
        assertEquals(11, pg.jdbc().queryForObject("SELECT used::int FROM "
                + "platform.provisioning_resource_budget WHERE resource_id='overload'", Integer.class));
        for (String kind : List.of("SENSOR_STORAGE", "CORE_STORAGE")) {
            assertEquals("23514", sqlState(assertThrows(DataAccessException.class,
                    () -> insertBudget(kind, tenant, sensor, "overflow", 11))));
            insertBudget(kind, tenant, sensor, "at-capacity", 10);
        }
        for (String kind : List.of("SENSOR_CAPACITY", "SENSOR_STORAGE", "CORE_STORAGE")) {
            assertEquals("23514", sqlState(assertThrows(DataAccessException.class,
                    () -> insertBudget(kind, tenant, sensor, "negative", -1))));
        }
    }

    private void assertV034Constraint() {
        List<Map<String, Object>> constraints = pg.jdbc().queryForList("""
                SELECT conname, pg_get_constraintdef(oid) AS definition, convalidated
                  FROM pg_constraint
                 WHERE conrelid='platform.provisioning_resource_budget'::regclass AND contype='c'
                 ORDER BY conname
                """);
        System.out.println("V034_ACTUAL_POSTGRES_CONSTRAINTS=" + constraints);
        List<Map<String, Object>> used = constraints.stream().filter(c ->
                normalized(c.get("definition").toString()).equals("used>=0andused<=capacity")).toList();
        assertEquals(1, used.size(), "Must positively identify exact pre-existing used/capacity CHECK");
        assertEquals("provisioning_resource_budget_check", used.get(0).get("conname"));
        assertEquals(Boolean.TRUE, used.get(0).get("convalidated"));
    }

    private static String normalized(String definition) {
        return definition.toLowerCase(Locale.ROOT).replace("::numeric", "")
                .replaceAll("[()\\s]", "").replaceFirst("^check", "");
    }

    private MigrationCatalog throughV035() {
        return new MigrationCatalog() {
            @Override public List<MigrationDefinition> load() {
                return catalog.load().stream().filter(d -> d.version().compareTo("V035") <= 0).toList();
            }
        };
    }

    private MigrationDefinition v036() {
        return catalog.load().stream().filter(d -> d.version().equals("V036")).findFirst().orElseThrow();
    }

    private void assertOnlyAuthorizedDropChanged() {
        String corrected = catalog.loadSql(v036());
        assertEquals(1, corrected.split(CORRECTED_DROP, -1).length - 1);
        assertEquals(ORIGINAL_V036_SHA256,
                MigrationCatalog.sha256(corrected.replace(CORRECTED_DROP, ORIGINAL_DROP)));
    }

    private List<Map<String, Object>> history() {
        return pg.jdbc().queryForList("SELECT * FROM platform.schema_history ORDER BY version");
    }

    private void insertBudget(String kind, UUID tenant, String sensor, String id, int used) {
        boolean core = kind.equals("CORE_STORAGE");
        String key = kind + ":" + (core ? "CORE" : tenant + ":" + sensor) + ":" + id;
        pg.jdbc().update("""
                INSERT INTO platform.provisioning_resource_budget
                  (resource_key,tenant_id,sensor_id,resource_id,kind,capacity,used,
                   model_version,source_reference,observed_at,valid_until)
                VALUES (?,?,?,?,?,10,?,'synthetic-test-model','engineering-fixture',
                        clock_timestamp(),clock_timestamp()+interval '1 hour')
                """, key, core ? null : tenant, core ? null : sensor, id, kind, used);
    }

    private static String sqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) return sql.getSQLState();
        }
        fail("Expected actual PostgreSQL SQLSTATE", failure);
        return null;
    }
}
