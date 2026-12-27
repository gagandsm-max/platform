package com.platform.core.sensorcontrol.pollgrant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EntitlementAdmissionService;
import com.platform.core.domain.licensing.engineering.BoundedEvidenceReader;
import com.platform.core.domain.licensing.engineering.ContextInstallMetadata;
import com.platform.core.domain.licensing.engineering.ContextInstallResult;
import com.platform.core.domain.licensing.engineering.EngineeringContextSchema;
import com.platform.core.domain.licensing.engineering.EngineeringContextService;
import com.platform.core.domain.licensing.engineering.LabApprovalContext;
import com.platform.core.domain.licensing.engineering.PostgresEngineeringContextService;
import com.platform.core.domain.provisioningprofile.MonitoringProfileService;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadFixtures;
import com.platform.core.domain.recurring.RecurringAssignment;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A1b hooks on issue, bind and lease against real PostgreSQL, through the selected Spring
 * configurations with real transaction proxies and the real #484 store.
 *
 * <p>TEST_ONLY. Signed commercial licensing is NOT exercised: EntitlementAdmissionService is a
 * stand-in. Keys are thrown away in memory. In the wiring tests the Sensor desired-state checksum is
 * deliberately set equal to the plan digest because of finding CC484-08; the last test pins what
 * happens with the two values different, as a real Sensor sends them.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class A1bGrantLeaseAssociationPostgresTest {
    private static final String MONITOR = "mon-snmp-if-in-octets";
    private static final String ASSIGNMENT = "assign-a1b";
    private static final String BINDING = "bind-e1-01";
    private static final long CADENCE_MS = 3_600_000L;
    private static final String PARAMS = "{\"target\":\"192.0.2.1\",\"port\":161,\"version\":\"2c\",\"operation\":\"GET\","
            + "\"oids\":[\".1.3.6.1.2.1.1.3.0\"],\"timeoutMs\":3000,\"limits\":{\"maxOids\":1,\"maxWalkEntries\":1,"
            + "\"maxBulkRepetitions\":1,\"maxResults\":1,\"maxResultBytes\":65536}}";
    private static final String PROFILE = "{\"monitors\":[{\"monitorDefinitionId\":\"" + MONITOR + "\","
            + "\"schedulingClass\":\"OPERATIONAL_CRITICAL\",\"executionClass\":\"NETWORK_POLL\",\"cadenceMs\":30000,"
            + "\"freshnessMs\":60000,\"phaseVersion\":1,\"executionTimeoutMs\":5000,\"protocol\":\"SNMP\",\"snmp\":{"
            + "\"port\":161,\"version\":\"2c\",\"operation\":\"BULKWALK\",\"oids\":[\".1.3.6.1.2.1.2.2.1.10\"],"
            + "\"timeoutMs\":3000,\"limits\":{\"maxOids\":1,\"maxWalkEntries\":48,\"maxBulkRepetitions\":10,"
            + "\"maxResults\":48,\"maxResultBytes\":65536}},\"icmp\":null}],\"demand\":{\"coreResourceId\":\"core-vol\","
            + "\"coreBytes\":1024,\"sensorStorageResourceId\":\"sensor-vol\",\"sensorBytes\":2048,\"sensorUnits\":1.0,"
            + "\"costModelVersion\":\"v1\",\"uncertaintyMultiplier\":1.2},\"maximumPreflightAgeMs\":60000}";

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private PostgresTestSupport pg;
    private NamedParameterJdbcTemplate jdbc;
    private AnnotationConfigApplicationContext spring;
    private TransactionTemplate tx;
    private EngineeringContextService contexts;
    private SensorPollGrantIssuer issuer;
    private SensorBoundPollGrantService bound;
    private SensorPollExecutionService execution;

    private byte[] spki;
    private String planSha;
    private String desired;
    private String profileDigest;

    private UUID tenant;
    private UUID deployment;
    private UUID entity;
    private UUID endpoint;
    private UUID profile;
    private UUID credentialProfile;
    private UUID credential;
    private UUID contextUuid;
    private String sensor;
    private String fingerprint;
    private Instant trustValidFrom;
    private long contextLifetimeSeconds;
    private volatile Instant commercialLimit;

    @Configuration
    @EnableTransactionManagement
    static class Transactions {}

    @BeforeAll
    void start() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        var dataSource = pg.dataSource();
        jdbc = new NamedParameterJdbcTemplate(dataSource);
        EngineeringContextSchema.ensureSchema(jdbc);

        var licensing = mock(EntitlementAdmissionService.class);
        when(licensing.requirePolling(any(), any())).thenAnswer(call -> commercialLimit);

        spring = new AnnotationConfigApplicationContext();
        spring.registerBean(NamedParameterJdbcTemplate.class, () -> jdbc);
        spring.registerBean("transactionManager", PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        spring.registerBean(SensorControlRepository.class, () -> new SensorControlRepository(jdbc));
        spring.registerBean(EntityManagementEndpointRepository.class, () -> new EntityManagementEndpointRepository(jdbc));
        spring.registerBean(SensorPollGrantRepository.class, () -> new SensorPollGrantRepository(jdbc));
        spring.registerBean(SensorPollGrantAccess.class, () -> new SensorPollGrantAccess(
                spring.getBean(SensorControlRepository.class), spring.getBean(SensorPollGrantRepository.class)));
        spring.registerBean(SecurityAuditEmitter.class, () -> mock(SecurityAuditEmitter.class));
        spring.registerBean(EntitlementAdmissionService.class, () -> licensing);
        spring.registerBean(PostgresEngineeringContextService.class, () -> new PostgresEngineeringContextService(jdbc));
        spring.register(Transactions.class, SensorBoundPollGrantConfiguration.class, SensorPollExecutionConfiguration.class);
        spring.refresh();

        tx = new TransactionTemplate(spring.getBean(PlatformTransactionManager.class));
        contexts = spring.getBean(EngineeringContextService.class);
        issuer = spring.getBean(SensorPollGrantIssuer.class);
        bound = spring.getBean(SensorBoundPollGrantService.class);
        execution = spring.getBean(SensorPollExecutionService.class);

        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        spki = generator.generateKeyPair().getPublic().getEncoded();

        var definition = json.readValue(PROFILE, MonitoringProfileService.ProfileDefinition.class);
        planSha = sha256(json.writeValueAsBytes(new TreeMap<>(Map.of(
                "coreResourceId", definition.demand().coreResourceId(),
                "monitors", definition.monitors(),
                "schema", 1,
                "sensorStorageResourceId", definition.demand().sensorStorageResourceId()))));
        profileDigest = sha256(PROFILE.getBytes(StandardCharsets.UTF_8));
        desired = sha256("desired-recurring-state".getBytes(StandardCharsets.UTF_8));
    }

    @AfterAll
    void stop() {
        if (spring != null) {
            spring.close();
        }
        if (pg != null) {
            try {
                pg.jdbc().execute("DROP TRIGGER IF EXISTS trg_eng_require_grant_context ON platform.sensor_poll_grant");
                pg.jdbc().execute("DROP TABLE IF EXISTS platform.eng_lab_poll_lease_context, "
                        + "platform.eng_lab_poll_grant_binding_context, platform.eng_lab_poll_grant_context, "
                        + "platform.eng_lab_context_revocation, platform.eng_lab_context_artifact, "
                        + "platform.eng_lab_context_alternative_group, platform.eng_lab_context_plan_binding, "
                        + "platform.eng_lab_context_entity, platform.eng_lab_context_head, "
                        + "platform.eng_lab_context_revision CASCADE");
            } finally {
                pg.stop();
            }
        }
    }

    @BeforeEach
    void seed() {
        tenant = UUID.randomUUID();
        deployment = UUID.randomUUID();
        entity = UUID.randomUUID();
        profile = UUID.randomUUID();
        credentialProfile = UUID.randomUUID();
        credential = UUID.randomUUID();
        sensor = "a1b-" + tenant.toString().substring(0, 8);
        fingerprint = sha256(sensor.getBytes(StandardCharsets.UTF_8));
        trustValidFrom = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3600);
        sql("UPDATE platform.licence_deployment SET active = FALSE WHERE active", Map.of());
        sql("INSERT INTO platform.tenant(tenant_id,name,mode,status,timezone,created_at,updated_at) "
                + "VALUES (:t,:n,'SINGLE','ACTIVE','UTC',clock_timestamp(),clock_timestamp())",
                Map.of("t", tenant, "n", "a1b-" + tenant));
        endpoint = seedEntity(entity, "192.0.2.1");
        seedSensor(sensor, credential, fingerprint);
        sql("INSERT INTO platform.monitoring_profile_revision(tenant_id,profile_id,version,definition,content_sha256,"
                + "created_by,reason,created_at) VALUES (:t,:p,1,CAST(:d AS jsonb),:s,'test','a1b',clock_timestamp())",
                Map.of("t", tenant, "p", profile, "d", PROFILE, "s", profileDigest));
        UUID secret = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            sql("INSERT INTO platform.credential_profile(tenant_id,profile_id,type,display_name,status,revision,"
                    + "encrypted_secret_ref,allowed_sensor_ids,nonsecret_parameters,created_by,updated_at) VALUES "
                    + "(:t,:c,'SNMP','a1b','ACTIVE',1,:s,CAST(:ids AS jsonb),CAST('{}' AS jsonb),'test',clock_timestamp())",
                    Map.of("t", tenant, "c", credentialProfile, "s", secret, "ids", "[\"" + sensor + "\"]"));
            sql("INSERT INTO platform.credential_secret(tenant_id,profile_id,secret_id,secret_revision,key_id,nonce,"
                    + "ciphertext) VALUES (:t,:c,:s,1,:k,:n,:x)",
                    Map.of("t", tenant, "c", credentialProfile, "s", secret, "k", "a".repeat(64),
                            "n", new byte[12], "x", new byte[17]));
        });
        seedAssignment(sensor, ASSIGNMENT, entity);
        desiredChecksum(desired);
        contextUuid = null;
        contextLifetimeSeconds = 4 * 86_400;
        commercialLimit = Instant.now().plus(1, ChronoUnit.DAYS);
    }

    // ---- API-R2-02 ----

    @Test
    void standaloneIssueRecordsItsAssociationInTheSameTransaction() throws Exception {
        install(1L, null, desired, null);
        SensorPollGrant grant = tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint)));

        var row = one("SELECT * FROM platform.eng_lab_poll_grant_context WHERE grant_id=:g", grant.grantId());
        assertEquals(tenant, row.get("tenant_id"));
        assertEquals(sensor, row.get("sensor_id"));
        assertEquals(deployment, row.get("deployment_id"));
        assertEquals(contextUuid, row.get("context_uuid"));
        assertEquals(1L, row.get("context_revision"));
        assertEquals(BINDING, row.get("binding_id"));
        assertEquals(entity, row.get("entity_id"));
        assertEquals("SNMP", row.get("protocol"));
        assertEquals(MONITOR, row.get("monitor_definition_id"));
        assertEquals(1L, row.get("assignment_generation"));
        assertEquals(desired, row.get("plan_checksum"));
    }

    // ---- API-R2-01 ----

    @Test
    void claimRecordsIssuedBoundAndLeaseTuplesAndTheLeaseStaysUsable() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);

        var issued = one("SELECT * FROM platform.eng_lab_poll_grant_context WHERE grant_id=:g", lease.grantId());
        var binding = one("SELECT * FROM platform.eng_lab_poll_grant_binding_context WHERE grant_id=:g", lease.grantId());
        var leased = one("SELECT * FROM platform.eng_lab_poll_lease_context WHERE grant_id=:g", lease.grantId());
        for (var row : List.of(issued, binding, leased)) {
            assertEquals(tenant, row.get("tenant_id"));
            assertEquals(sensor, row.get("sensor_id"));
            assertEquals(contextUuid, row.get("context_uuid"));
            assertEquals(1L, row.get("context_revision"));
        }
        assertEquals(BINDING, issued.get("binding_id"));
        assertEquals(BINDING, binding.get("binding_id"));
        assertEquals(ASSIGNMENT, binding.get("assignment_id"));
        assertEquals(desired, binding.get("plan_checksum"));
        assertEquals(lease.leaseId(), leased.get("lease_id"));

        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());
        assertEquals(lease.grantId(), execution.authorize(authority(), lease.grantId(), lease.leaseId(), proof).lease().grantId());
        assertEquals(lease.leaseId(), execution.renew(authority(), lease.leaseId(), proof).leaseId());
        assertEquals(lease.grantId(), execution.view(authority(), lease.leaseId(), proof).grantId());
        assertEquals(lease.grantId(), bound.requireBoundGrant(authority(), lease.grantId()).grant().grantId());
    }

    @Test
    void supersededContextRefusesEveryLiveUseAndStillAllowsCancel() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);
        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());
        install(2L, 1L, desired, null);

        assertCode("ENG_CONTEXT_STALE_REVISION", () -> bound.requireBoundGrant(authority(), lease.grantId()));
        assertCode("ENG_CONTEXT_STALE_REVISION",
                () -> execution.authorize(authority(), lease.grantId(), lease.leaseId(), proof));
        assertCode("ENG_CONTEXT_STALE_REVISION", () -> execution.renew(authority(), lease.leaseId(), proof));
        assertCode("ENG_CONTEXT_STALE_REVISION", () -> execution.view(authority(), lease.leaseId(), proof));
        // Disposal path: no live context required.
        assertEquals("CANCELLED", execution.cancel(authority(), lease.leaseId(), proof).status());
    }

    @Test
    void aLeaseWithoutItsOwnAssociationIsRefused() throws Exception {
        install(1L, null, desired, null);
        sql("INSERT INTO platform.sensor_execution_incarnation(incarnation_id,tenant_id,sensor_id,incarnation_generation,"
                + "status,activated_at,created_at,updated_at) VALUES (:i,:t,:s,1,'ACTIVE',clock_timestamp(),"
                + "clock_timestamp(),clock_timestamp())", Map.of("i", UUID.randomUUID(), "t", tenant, "s", sensor));
        SensorPollGrant grant = tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint)));
        bound.bindIssuedGrant(authority(), grant.grantId(), ASSIGNMENT, desired);
        var lease = new SensorPollLease(UUID.randomUUID(), tenant, sensor, entity, MONITOR, "SNMP", grant.grantId(),
                UUID.randomUUID(), UUID.randomUUID(), 1, grant.windowStart(), grant.windowEnd(), "HELD");
        var leases = spring.getBean(SensorPollLeaseRepository.class);
        tx.executeWithoutResult(status -> {
            leases.lockTenant(tenant);
            leases.insert(lease);
        });

        assertCode("ENG_CONTEXT_ASSOCIATION_MISSING", () -> execution.authorize(authority(), grant.grantId(),
                lease.leaseId(), new SensorPollExecutionService.Proof(lease.ownerId(), lease.token())));
    }

    @Test
    void revokedContextRefusesIssueAndClaimAndLeavesNoRows() throws Exception {
        install(1L, null, desired, null);
        tx.executeWithoutResult(status -> contexts.revokeContext(deployment, tenant, 1L, "a1b", "tester"));

        assertCode("ENG_CONTEXT_REVOKED",
                () -> tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint))));
        assertCode("ENG_CONTEXT_REVOKED", () -> claim(desired));
        assertNoGrantOrLease();
    }

    @Test
    void anotherSensorOfTheSameTenantIsRefused() throws Exception {
        install(1L, null, desired, null);
        String other = sensor + "-x";
        seedSensor(other, UUID.randomUUID(), sha256(other.getBytes(StandardCharsets.UTF_8)));

        assertCode("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                () -> tx.execute(status -> issuer.issue(issueRequest(other, entity, endpoint))));
        assertNoGrantOrLease();
    }

    @Test
    void anEntityOutsideTheApprovalIsRefused() throws Exception {
        install(1L, null, desired, null);
        UUID outside = UUID.randomUUID();
        UUID outsideEndpoint = seedEntity(outside, "192.0.2.2");

        assertCode("ENG_CONTEXT_PLAN_MISMATCH",
                () -> tx.execute(status -> issuer.issue(issueRequest(sensor, outside, outsideEndpoint))));
        assertNoGrantOrLease();
    }

    /** CC484-05: a replay does not compare binding pins. The consumer must keep using the stored pin. */
    @Test
    void cc48405ReplayWithADifferentPinIsReportedAsReplayAndTheStoredPinStillGoverns() throws Exception {
        Fixture approved = fixture(1L, desired);
        ContextInstallResult first = install(approved, null, desired, "assign-other");
        assertFalse(first.idempotentReplay());
        ContextInstallResult replay = install(approved, null, desired, ASSIGNMENT);
        assertTrue(replay.idempotentReplay());

        assertCode("ENG_CONTEXT_ASSOCIATION_CONFLICT", () -> claim(desired));
        assertNoGrantOrLease();
    }

    /** CC484-08: a claim carries the Sensor's desired-state checksum, never the plan digest. */
    @Test
    void cc48408ClaimCarriesTheDesiredStateChecksumAndThePlanDigestStaysPinned() throws Exception {
        assertNotEquals(planSha, desired);
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);

        var stored = one("SELECT pb.plan_sha256, pb.desired_recurring_checksum, pgc.plan_checksum "
                + "FROM platform.eng_lab_poll_grant_context pgc JOIN platform.eng_lab_context_plan_binding pb "
                + "ON pb.context_uuid=pgc.context_uuid AND pb.binding_id=pgc.binding_id WHERE pgc.grant_id=:g",
                lease.grantId());
        assertEquals(planSha, stored.get("plan_sha256"));
        assertEquals(desired, stored.get("desired_recurring_checksum"));
        assertEquals(desired, stored.get("plan_checksum"));
    }

    @Test
    void cc48408ADesiredStateTheContextDidNotApproveIsRefused() throws Exception {
        install(1L, null, desired, null);
        String changed = sha256("changed-recurring-state".getBytes(StandardCharsets.UTF_8));
        desiredChecksum(changed);

        assertCode("ENG_CONTEXT_ASSOCIATION_CONFLICT", () -> claim(changed));
        assertNoGrantOrLease();
    }

    // ---- API-R2-03: the context bound is an earlier cutoff with no grace ----

    @Test
    void claimAndRenewNeverSetADeadlinePastTheContext() throws Exception {
        contextLifetimeSeconds = 45;
        install(1L, null, desired, null);
        Instant limit = contextLimit();

        SensorPollLease lease = claim(desired);
        var grant = bound.requireBoundGrant(authority(), lease.grantId()).grant();
        assertEquals(limit, grant.windowEnd());
        assertEquals(limit, lease.expiresAt(), "the 60 s execution timeout must be cut to the context limit");
        var renewed = execution.renew(authority(), lease.leaseId(),
                new SensorPollExecutionService.Proof(lease.ownerId(), lease.token()));
        assertEquals(limit, renewed.expiresAt());
    }

    @Test
    void aStandaloneGrantWindowThatOutlivesTheContextIsRefused() throws Exception {
        contextLifetimeSeconds = 45;
        install(1L, null, desired, null);

        assertCode("ENG_CONTEXT_EXPIRED",
                () -> tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint))));
        assertNoGrantOrLease();
    }

    @Test
    void renewalNeverPassesTheCommercialBoundThatAppliesNow() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);
        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());

        commercialLimit = lease.expiresAt();
        assertEquals(lease.expiresAt(), execution.renew(authority(), lease.leaseId(), proof).expiresAt(),
                "renewal must not extend past the current commercial bound");

        commercialLimit = lease.expiresAt().minusSeconds(10);
        var refused = assertThrows(com.platform.core.sensorcontrol.SensorControlException.class,
                () -> execution.renew(authority(), lease.leaseId(), proof));
        assertEquals("ERR_POLL_LEASE_UNAVAILABLE", refused.getCode());
    }

    // ---- API-R2-05: the context boundary comes before any tenant or Sensor lock ----

    @Test
    void noEntrypointHoldsATenantOrSensorLockWhileWaitingForTheDeployment() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);
        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());
        Map<String, org.junit.jupiter.api.function.Executable> entrypoints = new LinkedHashMap<>();
        entrypoints.put("issue", () -> tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint))));
        entrypoints.put("bind", () -> bound.bindIssuedGrant(authority(), lease.grantId(), ASSIGNMENT, desired));
        entrypoints.put("requireBoundGrant", () -> bound.requireBoundGrant(authority(), lease.grantId()));
        entrypoints.put("claim", () -> claim(desired));
        entrypoints.put("authorize", () -> execution.authorize(authority(), lease.grantId(), lease.leaseId(), proof));
        entrypoints.put("renew", () -> execution.renew(authority(), lease.leaseId(), proof));
        entrypoints.put("view", () -> execution.view(authority(), lease.leaseId(), proof));

        var broken = new ArrayList<String>();
        for (var entrypoint : entrypoints.entrySet()) {
            var pool = Executors.newSingleThreadExecutor();
            try (var holder = pg.dataSource().getConnection()) {
                holder.setAutoCommit(false);
                lockRow(holder, "SELECT 1 FROM platform.licence_deployment WHERE deployment_id=? FOR UPDATE", deployment);
                Future<?> call = pool.submit(() -> {
                    try {
                        entrypoint.getValue().execute();
                    } catch (Throwable ignored) {
                        // The outcome is not under test (bind and claim refuse duplicates); lock order is.
                    }
                });
                awaitLockWaiter();
                if (!free("SELECT 1 FROM platform.tenant WHERE tenant_id=? FOR UPDATE NOWAIT", tenant)) {
                    broken.add(entrypoint.getKey() + " holds the tenant row");
                }
                if (!free("SELECT 1 FROM platform.sensor WHERE sensor_id=? FOR UPDATE NOWAIT", sensor)) {
                    broken.add(entrypoint.getKey() + " holds the Sensor row");
                }
                holder.rollback();
                call.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }
        assertEquals(List.of(), broken);
    }

    // ---- O1 / O2 ----

    @Test
    void aClaimWaitingBehindARevokeIsRefusedAndWritesNothing() throws Exception {
        install(1L, null, desired, null);
        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<SensorPollLease> claiming = tx.execute(status -> {
                contexts.revokeContext(deployment, tenant, 1L, "a1b-o2", "tester");
                Future<SensorPollLease> waiting = pool.submit(() -> claim(desired));
                awaitLockWaiter();
                return waiting;
            });
            var failure = assertThrows(ExecutionException.class, () -> claiming.get(20, TimeUnit.SECONDS));
            assertEquals("ENG_CONTEXT_REVOKED", ((DomainException) failure.getCause()).getCode());
            assertNoGrantOrLease();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aClaimWaitingBehindASupersedeRunsUnderTheNewRevision() throws Exception {
        install(1L, null, desired, null);
        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<SensorPollLease> claiming = tx.execute(status -> {
                try {
                    install(2L, 1L, desired, null);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
                Future<SensorPollLease> waiting = pool.submit(() -> claim(desired));
                awaitLockWaiter();
                return waiting;
            });
            SensorPollLease lease = claiming.get(20, TimeUnit.SECONDS);
            var row = one("SELECT * FROM platform.eng_lab_poll_lease_context WHERE grant_id=:g", lease.grantId());
            assertEquals(2L, row.get("context_revision"));
            assertEquals(contextUuid, row.get("context_uuid"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aRevokeWaitingBehindAnIssueDoesNotUndoItButStopsItsUse() throws Exception {
        install(1L, null, desired, null);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var revoke = new AtomicReference<Future<?>>();
            SensorPollGrant grant = tx.execute(status -> {
                SensorPollGrant issued = issuer.issue(issueRequest(sensor, entity, endpoint));
                revoke.set(pool.submit(() -> tx.execute(inner ->
                        contexts.revokeContext(deployment, tenant, 1L, "a1b-o1", "tester"))));
                awaitLockWaiter();
                return issued;
            });
            revoke.get().get(20, TimeUnit.SECONDS);
            assertNotNull(one("SELECT * FROM platform.eng_lab_poll_grant_context WHERE grant_id=:g", grant.grantId()));
            assertCode("ENG_CONTEXT_REVOKED", () -> bound.requireBoundGrant(authority(), grant.grantId()));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void lockRow(Connection connection, String statement, Object key) throws SQLException {
        try (var prepared = connection.prepareStatement(statement)) {
            prepared.setObject(1, key);
            try (var rows = prepared.executeQuery()) {
                assertTrue(rows.next(), statement);
            }
        }
    }

    /** True when the row can be locked right now, from a fresh autocommit connection. */
    private boolean free(String statement, Object key) throws SQLException {
        try (var probe = pg.dataSource().getConnection()) {
            lockRow(probe, statement, key);
            return true;
        } catch (SQLException ex) {
            if ("55P03".equals(ex.getSQLState())) {
                return false;
            }
            throw ex;
        }
    }

    private void awaitLockWaiter() {
        try (var probe = pg.dataSource().getConnection(); var query = probe.prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'")) {
            for (int attempt = 0; attempt < 200; attempt++) {
                try (var rows = query.executeQuery()) {
                    rows.next();
                    if (rows.getInt(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(50);
            }
            throw new AssertionError("no session started waiting for a lock");
        } catch (SQLException | InterruptedException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Instant contextLimit() {
        return jdbc.queryForObject(
                "SELECT effective_valid_until FROM platform.eng_lab_context_revision WHERE context_uuid=:c",
                Map.of("c", contextUuid), Timestamp.class).toInstant();
    }

    // ---- product calls ----

    private ResolvedSensorAuthority authority() {
        return new ResolvedSensorAuthority(new SensorScope(sensor, tenant, null, Set.of(), true), credential, fingerprint);
    }

    private SensorPollGrantIssuer.IssueRequest issueRequest(String forSensor, UUID forEntity, UUID forEndpoint) {
        Instant now = Instant.now();
        return new SensorPollGrantIssuer.IssueRequest(tenant, forSensor, forEntity, forEndpoint,
                SensorPollGrant.Protocol.SNMP, 1, 1, MONITOR, desired, now.minusSeconds(5), now.plusSeconds(300), "test");
    }

    private SensorPollLease claim(String planChecksum) {
        Instant now = jdbc.queryForObject("SELECT clock_timestamp()", Map.of(), Timestamp.class).toInstant();
        var assignment = new RecurringAssignment(tenant, sensor, ASSIGNMENT, entity.toString(), MONITOR,
                "OPERATIONAL_CRITICAL", "NETWORK_POLL", CADENCE_MS, CADENCE_MS * 2, 1, 60_000,
                credentialProfile.toString(), "SNMP", PARAMS, "test", now);
        return execution.claim(authority(), new SensorPollExecutionService.Claim(ASSIGNMENT, 1, planChecksum,
                UUID.randomUUID(), SensorPollExecutionService.currentDue(assignment, now)));
    }

    private static void assertCode(String code, org.junit.jupiter.api.function.Executable call) {
        assertEquals(code, assertThrows(DomainException.class, call).getCode());
    }

    private void assertNoGrantOrLease() {
        for (String table : List.of("sensor_poll_grant", "sensor_poll_execution_lease")) {
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM platform." + table + " WHERE tenant_id=:t",
                    Map.of("t", tenant), Integer.class), table);
        }
    }

    // ---- approval context ----

    private record Fixture(LabApprovalContext context, Map<String, BoundedEvidenceReader.CapturedEvidence> evidence) {}

    private void install(long revision, Long expectedCurrent, String desiredRecurring, String pin) throws Exception {
        install(fixture(revision, desiredRecurring), expectedCurrent, desiredRecurring, pin);
    }

    private ContextInstallResult install(Fixture fixture, Long expectedCurrent, String desired, String pin) {
        UUID candidate = contextUuid != null && pin != null && expectedCurrent == null ? contextUuid : UUID.randomUUID();
        var metadata = new ContextInstallMetadata(candidate, expectedCurrent, expectedCurrent == null ? 0L : 1L, desired,
                null, null, Map.of(BINDING, new ContextInstallMetadata.BindingPinOverride(credentialProfile.toString(), pin)));
        ContextInstallResult result = tx.execute(status -> contexts.installOrSupersede(fixture.context(),
                Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"), true, false,
                sha256("a1b-proof".getBytes(StandardCharsets.UTF_8)), fixture.evidence(), metadata));
        contextUuid = candidate;
        return result;
    }

    @SuppressWarnings("unchecked")
    private Fixture fixture(long revision, String desiredRecurring) throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant expires = now.plusSeconds(contextLifetimeSeconds);
        var definition = json.readValue(PROFILE, MonitoringProfileService.ProfileDefinition.class);
        var c4 = new TreeMap<String, Object>(Map.of("modelVersion", "v1",
                "controlConfiguration", QualifiedWorkloadFixtures.control(), "executionCapacity", 100,
                "baselineUnits", 1, "activeJobUnits", 1, "queuedJobUnits", 1, "trackedAssignmentUnits", 1,
                "validUntil", now.plusSeconds(86_400).toString(), "synthetic", true));
        c4.put("plans", List.of(Map.of("planSha256", planSha, "coreBytes", 1024, "sensorBytes", 2048,
                "sensorUnits", 1.0, "evidence", Map.of(), "monitors", definition.monitors(),
                "coreResourceId", "core-vol", "sensorStorageResourceId", "sensor-vol")));
        byte[] c4Bytes = json.writeValueAsBytes(c4);
        byte[] basis = ("{\"basis\":\"r" + revision + "\"}").getBytes(StandardCharsets.UTF_8);
        byte[] aggregate = ("{\"aggregate\":\"r" + revision + "\"}").getBytes(StandardCharsets.UTF_8);

        // Reuse #484's approval-context template; its helpers are private.
        var helper = Class.forName("com.platform.core.domain.licensing.engineering.EngineeringInstallerTest");
        var template = helper.getDeclaredMethod("validContextMap", String.class, String.class);
        template.setAccessible(true);
        var canonical = helper.getDeclaredMethod("canonicalBytes", Map.class);
        canonical.setAccessible(true);

        String approval = "a1b-" + tenant + "-r" + revision;
        var m = (Map<String, Object>) template.invoke(null,
                sha256("a1b-proof".getBytes(StandardCharsets.UTF_8)), sha256(spki));
        m.put("approval_id", approval);
        m.put("deployment_id", deployment.toString());
        m.put("tenant_id", tenant.toString());
        m.put("sensor_id", sensor);
        m.put("trust_revision", revision);
        m.put("issued_utc", now.minusSeconds(60).toString());
        m.put("expires_utc", expires.toString());
        m.put("clock_evidence", Map.of("observed_utc", now.minusSeconds(10).toString(),
                "clock_verified_until", now.plusSeconds(3 * 86_400).toString(), "source", "postgres_clock_timestamp",
                "evidence_sha256", sha256(("clock-r" + revision).getBytes(StandardCharsets.UTF_8))));
        m.put("trust_keys", List.of(Map.of("kid", "lab-key-01", "issuer_id", "lab-issuer", "purpose", "issuer.grant",
                "spki_sha256", sha256(spki), "trust_revision", revision, "synthetic", true,
                "valid_from", trustValidFrom.toString(), "valid_until", now.plusSeconds(6 * 86_400).toString())));
        m.put("catalogue_bindings", List.of(Map.of("module_id", "mod-net", "meter_key", "devices", "unit", "COUNT",
                "accounting_basis", "CANONICAL_ENTITY_COUNT", "revision", 1L, "approval_reference", approval)));
        m.put("entity_ids", List.of(entity.toString()));
        m.put("profile_bindings", List.of(Map.of("tenant_id", tenant.toString(), "profile_id", profile.toString(),
                "profile_version", 1L)));
        var plan = new TreeMap<>(((List<Map<String, Object>>) m.get("plan_bindings")).get(0));
        plan.put("binding_id", BINDING);
        plan.put("entity_id", entity.toString());
        plan.put("sensor_id", sensor);
        plan.put("profile_id", profile.toString());
        plan.put("profile_digest_sha256", profileDigest);
        plan.put("plan_sha256", planSha);
        plan.put("desired_recurring_checksum", desiredRecurring);
        m.put("plan_bindings", new ArrayList<>(List.of(plan)));
        var refs = new ArrayList<Map<String, Object>>();
        var contents = new LinkedHashMap<String, byte[]>();
        contents.put("c4_artifact", c4Bytes);
        contents.put("formula_basis", basis);
        contents.put("aggregate_fit_report", aggregate);
        contents.forEach((kind, bytes) -> refs.add(Map.of("filename", kind + ".json", "byte_size", bytes.length,
                "sha256", sha256(bytes), "artifact_kind", kind)));
        m.put("evidence_refs", refs);
        String digest = sha256((byte[]) canonical.invoke(null, m));
        m.put("approval_digest_sha256", digest);
        var context = LabApprovalContext.parseAndValidate((byte[]) canonical.invoke(null, m), digest,
                (String) m.get("source_manifest_sha256"), now);
        var evidence = new LinkedHashMap<String, BoundedEvidenceReader.CapturedEvidence>();
        for (var ref : context.evidenceRefs()) {
            evidence.put(ref.artifactKind(), new BoundedEvidenceReader.CapturedEvidence(ref, contents.get(ref.artifactKind())));
        }
        return new Fixture(context, evidence);
    }

    // ---- product rows ----

    private UUID seedEntity(UUID id, String address) {
        UUID endpointId = UUID.randomUUID();
        sql("INSERT INTO platform.entity(entity_id,tenant_id,entity_type,display_name,lifecycle_state,first_seen_at,"
                + "last_seen_at,created_at,updated_at) VALUES (:e,:t,'ROUTER',:n,'ACTIVE',now(),now(),now(),now())",
                Map.of("e", id, "t", tenant, "n", "a1b-" + id));
        sql("INSERT INTO platform.entity_management_endpoint(endpoint_id,tenant_id,entity_id,address_type,address,state,"
                + "source,is_primary,created_by,created_at,updated_by,updated_at) VALUES (:id,:t,:e,'IPV4',:a,'ACTIVE',"
                + "'MANUAL',TRUE,'test',clock_timestamp(),'test',clock_timestamp())",
                Map.of("id", endpointId, "t", tenant, "e", id, "a", address));
        return endpointId;
    }

    private void seedSensor(String id, UUID credentialId, String print) {
        sql("INSERT INTO platform.sensor(sensor_id,tenant_id,role,status,allow_all_tenant_entities,created_at,updated_at) "
                + "VALUES (:s,:t,'NETWORK','ACTIVE',TRUE,clock_timestamp(),clock_timestamp())",
                Map.of("s", id, "t", tenant));
        sql("INSERT INTO platform.sensor_certificate_credential(credential_id,tenant_id,sensor_id,fingerprint_sha256,"
                + "serial_number,issuer_dn,not_before,not_after,status,activated_at,created_at,updated_at) VALUES "
                + "(:c,:t,:s,:f,'1','CN=a1b-test',now()-interval '1 hour',now()+interval '1 day','ACTIVE',now(),now(),now())",
                Map.of("c", credentialId, "t", tenant, "s", id, "f", print));
    }

    private void seedAssignment(String onSensor, String assignmentId, UUID onEntity) {
        sql("INSERT INTO platform.sensor_recurring_state(tenant_id,sensor_id,desired_generation,desired_checksum,"
                + "applied_generation,updated_by,updated_at) VALUES (:t,:s,1,:c,0,'test',clock_timestamp())",
                Map.of("t", tenant, "s", onSensor, "c", "0".repeat(64)));
        sql("INSERT INTO platform.sensor_recurring_assignment(tenant_id,sensor_id,assignment_id,entity_id,"
                + "monitor_definition_id,scheduling_class,execution_class,cadence_ms,freshness_ms,phase_version,"
                + "execution_timeout_ms,credential_profile_ref,protocol,protocol_params_json,assigned_by,assigned_at) "
                + "VALUES (:t,:s,:a,:e,:m,'OPERATIONAL_CRITICAL','NETWORK_POLL',:cad,:fresh,1,60000,:cp,'SNMP',:p,"
                + "'test',clock_timestamp())",
                Map.of("t", tenant, "s", onSensor, "a", assignmentId, "e", onEntity.toString(), "m", MONITOR,
                        "cad", CADENCE_MS, "fresh", CADENCE_MS * 2, "cp", credentialProfile.toString(), "p", PARAMS));
    }

    private void desiredChecksum(String checksum) {
        sql("UPDATE platform.sensor_recurring_state SET desired_checksum=:c WHERE tenant_id=:t",
                Map.of("c", checksum, "t", tenant));
    }

    private void sql(String statement, Map<String, ?> values) {
        jdbc.update(statement, values);
    }

    private Map<String, Object> one(String query, UUID grantId) {
        return jdbc.queryForMap(query, Map.of("g", grantId));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
