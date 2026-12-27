package com.platform.core.sensorcontrol.pollgrant;

import com.platform.core.controller.SensorRecurringScheduleController;
import com.platform.core.domain.licensing.engineering.EngineeringRecurringDesiredStateFilter;
import com.platform.core.domain.onboarding.ProvisioningPreflightService;
import com.platform.core.domain.onboarding.ProvisioningRepository;
import com.platform.core.domain.provisioningprofile.EngineeringWorkloadCapacityAuthority;
import com.platform.core.domain.provisioningprofile.EngineeringWorkloadCapacityConfiguration;
import com.platform.core.domain.provisioningprofile.ProvisioningCapacityService;
import com.platform.core.domain.provisioningprofile.ProvisioningResourceBudgetService;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadModelService;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import com.platform.core.domain.recurring.SensorRecurringDesiredChecksum;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.persistence.OnboardingRepository;
import com.platform.core.persistence.SensorRecurringAssignmentRepository;
import com.platform.core.sensorcontrol.desiredstate.SensorControlDesiredChecksum;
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

/** Shared PostgreSQL fixture of the A1b engineering tests: real schema, real services, throwaway keys. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class A1bPostgresFixture {
    static final String MONITOR = "mon-snmp-if-in-octets";
    static final String ASSIGNMENT = "assign-a1b";
    static final String BINDING = "bind-e1-01";
    static final long CADENCE_MS = 3_600_000L;
    static final String PARAMS = "{\"target\":\"192.0.2.1\",\"port\":161,\"version\":\"2c\",\"operation\":\"GET\","
            + "\"oids\":[\".1.3.6.1.2.1.1.3.0\"],\"timeoutMs\":3000,\"limits\":{\"maxOids\":1,\"maxWalkEntries\":1,"
            + "\"maxBulkRepetitions\":1,\"maxResults\":1,\"maxResultBytes\":65536}}";
    static final String PROFILE = "{\"monitors\":[{\"monitorDefinitionId\":\"" + MONITOR + "\","
            + "\"schedulingClass\":\"OPERATIONAL_CRITICAL\",\"executionClass\":\"NETWORK_POLL\",\"cadenceMs\":30000,"
            + "\"freshnessMs\":60000,\"phaseVersion\":1,\"executionTimeoutMs\":5000,\"protocol\":\"SNMP\",\"snmp\":{"
            + "\"port\":161,\"version\":\"2c\",\"operation\":\"BULKWALK\",\"oids\":[\".1.3.6.1.2.1.2.2.1.10\"],"
            + "\"timeoutMs\":3000,\"limits\":{\"maxOids\":1,\"maxWalkEntries\":48,\"maxBulkRepetitions\":10,"
            + "\"maxResults\":48,\"maxResultBytes\":65536}},\"icmp\":null}],\"demand\":{\"coreResourceId\":\"core-vol\","
            + "\"coreBytes\":1024,\"sensorStorageResourceId\":\"sensor-vol\",\"sensorBytes\":2048,\"sensorUnits\":1.0,"
            + "\"costModelVersion\":\"v1\",\"uncertaintyMultiplier\":1.2},\"maximumPreflightAgeMs\":60000}";

    final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    PostgresTestSupport pg;
    NamedParameterJdbcTemplate jdbc;
    AnnotationConfigApplicationContext spring;
    TransactionTemplate tx;
    EngineeringContextService contexts;
    SensorPollGrantIssuer issuer;
    SensorBoundPollGrantService bound;
    SensorPollExecutionService execution;

    byte[] spki;
    String planSha;
    String desired;
    String profileDigest;

    UUID tenant;
    UUID deployment;
    UUID entity;
    UUID endpoint;
    UUID profile;
    UUID credentialProfile;
    UUID credential;
    UUID contextUuid;
    String sensor;
    String fingerprint;
    Instant trustValidFrom;
    long contextLifetimeSeconds;
    volatile Instant commercialLimit;
    String approvedControlChecksum;
    static final String APPROVED_PARAMS = "{\"target\":\"192.0.2.1\",\"port\":161,\"version\":\"2c\",\"operation\":\"BULKWALK\","
            + "\"oids\":[\".1.3.6.1.2.1.2.2.1.10\"],\"timeoutMs\":3000,\"limits\":{\"maxOids\":1,\"maxWalkEntries\":48,"
            + "\"maxBulkRepetitions\":10,\"maxResults\":48,\"maxResultBytes\":65536}}";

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

        var licensing = admission();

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
        registerA1bServices();
        spring.register(Transactions.class, SensorBoundPollGrantConfiguration.class, SensorPollExecutionConfiguration.class,
                EngineeringWorkloadCapacityConfiguration.class);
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
        // A lease also ends with its cadence slot. Take identities whose slot has minutes left, so that the
        // deadline tests always measure the context and commercial bounds, not a slot boundary.
        do {
            tenant = UUID.randomUUID();
            entity = UUID.randomUUID();
        } while (slotSecondsLeft() < 300);
        deployment = UUID.randomUUID();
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
        approvedControlChecksum = SensorControlDesiredChecksum.compute(QualifiedWorkloadFixtures.control());
        contextLifetimeSeconds = 4 * 86_400;
        commercialLimit = Instant.now().plus(1, ChronoUnit.DAYS);
    }

    static void lockRow(Connection connection, String statement, Object key) throws SQLException {
        try (var prepared = connection.prepareStatement(statement)) {
            prepared.setObject(1, key);
            try (var rows = prepared.executeQuery()) {
                assertTrue(rows.next(), statement);
            }
        }
    }

    /** True when the row can be locked right now, from a fresh autocommit connection. */
    boolean free(String statement, Object key) throws SQLException {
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

    void awaitLockWaiter() {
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

    Instant contextLimit() {
        return jdbc.queryForObject(
                "SELECT effective_valid_until FROM platform.eng_lab_context_revision WHERE context_uuid=:c",
                Map.of("c", contextUuid), Timestamp.class).toInstant();
    }

    /** Beans of the recurring filter and the capacity authority, wired by whatever the build compiled. */
    private void registerA1bServices() {
        spring.registerBean(ObjectMapper.class, () -> json);
        spring.registerBean(SensorAuthorityResolver.class, () -> {
            var resolver = mock(SensorAuthorityResolver.class);
            when(resolver.resolveAuthority(any())).thenAnswer(call -> authority());
            return resolver;
        });
        spring.registerBean(SensorRecurringAssignmentRepository.class, () -> new SensorRecurringAssignmentRepository(jdbc));
        spring.registerBean(SensorRecurringAssignmentService.class);
        spring.registerBean(EngineeringRecurringDesiredStateFilter.class);
        spring.registerBean(SensorRecurringScheduleController.class);
        spring.registerBean(QualifiedWorkloadModelService.class, () -> new QualifiedWorkloadModelService(jdbc, json));
        spring.registerBean(MonitoringProfileService.class, () -> new MonitoringProfileService(jdbc, json,
                spring.getBean(EngineeringWorkloadCapacityAuthority.class)));
        spring.registerBean(ProvisioningCapacityService.class, () -> new ProvisioningCapacityService(jdbc,
                spring.getBean(EngineeringWorkloadCapacityAuthority.class)));
        spring.registerBean(ProvisioningResourceBudgetService.class, () -> new ProvisioningResourceBudgetService(jdbc,
                spring.getBean(SensorControlRepository.class), java.time.Duration.ofMinutes(5),
                spring.getBean(EngineeringWorkloadCapacityAuthority.class)));
        spring.registerBean(OnboardingRepository.class, () -> new OnboardingRepository(jdbc));
        spring.registerBean(ProvisioningRepository.class, () -> new ProvisioningRepository(jdbc, json));
        spring.registerBean(ProvisioningPreflightService.class);
    }

    /**
     * Makes the persisted assignment the one the approved profile describes and records the checksum a
     * real Core computes for it.
     */
    String approveRow() {
        sql("UPDATE platform.sensor_recurring_assignment SET cadence_ms=30000, freshness_ms=60000, "
                + "execution_timeout_ms=5000, protocol_params_json=:p WHERE tenant_id=:t AND assignment_id=:a",
                Map.of("p", APPROVED_PARAMS, "t", tenant, "a", ASSIGNMENT));
        return storeChecksum();
    }

    String storeChecksum() {
        String checksum = SensorRecurringDesiredChecksum.compute(spring.getBean(SensorRecurringAssignmentRepository.class)
                .listAssignments(tenant, sensor).stream().map(SensorRecurringAssignmentRepository::toDigest).toList());
        desiredChecksum(checksum);
        return checksum;
    }

    private long slotSecondsLeft() {
        Instant now = Instant.now();
        var probe = new RecurringAssignment(tenant, "probe", ASSIGNMENT, entity.toString(), MONITOR,
                "OPERATIONAL_CRITICAL", "NETWORK_POLL", CADENCE_MS, CADENCE_MS * 2, 1, 60_000, "", "SNMP", PARAMS,
                "test", now);
        return java.time.Duration.between(now,
                SensorPollExecutionService.currentDue(probe, now).plusMillis(CADENCE_MS)).toSeconds();
    }

    /** The commercial admission stand-in; one test class replaces it with the product service. */
    EntitlementAdmissionService admission() {
        var licensing = mock(EntitlementAdmissionService.class);
        when(licensing.requirePolling(any(), any())).thenAnswer(call -> commercialLimit);
        return licensing;
    }

    // ---- product calls ----

    ResolvedSensorAuthority authority() {
        return new ResolvedSensorAuthority(new SensorScope(sensor, tenant, null, Set.of(), true), credential, fingerprint);
    }

    SensorPollGrantIssuer.IssueRequest issueRequest(String forSensor, UUID forEntity, UUID forEndpoint) {
        Instant now = Instant.now();
        return new SensorPollGrantIssuer.IssueRequest(tenant, forSensor, forEntity, forEndpoint,
                SensorPollGrant.Protocol.SNMP, 1, 1, MONITOR, desired, now.minusSeconds(5), now.plusSeconds(300), "test");
    }

    SensorPollLease claim(String planChecksum) {
        Instant now = jdbc.queryForObject("SELECT clock_timestamp()", Map.of(), Timestamp.class).toInstant();
        var assignment = new RecurringAssignment(tenant, sensor, ASSIGNMENT, entity.toString(), MONITOR,
                "OPERATIONAL_CRITICAL", "NETWORK_POLL", CADENCE_MS, CADENCE_MS * 2, 1, 60_000,
                credentialProfile.toString(), "SNMP", PARAMS, "test", now);
        return execution.claim(authority(), new SensorPollExecutionService.Claim(ASSIGNMENT, 1, planChecksum,
                UUID.randomUUID(), SensorPollExecutionService.currentDue(assignment, now)));
    }

    static void assertCode(String code, org.junit.jupiter.api.function.Executable call) {
        assertEquals(code, assertThrows(DomainException.class, call).getCode());
    }

    void assertNoGrantOrLease() {
        for (String table : List.of("sensor_poll_grant", "sensor_poll_execution_lease")) {
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM platform." + table + " WHERE tenant_id=:t",
                    Map.of("t", tenant), Integer.class), table);
        }
    }

    // ---- approval context ----

    record Fixture(LabApprovalContext context, Map<String, BoundedEvidenceReader.CapturedEvidence> evidence) {}

    void install(long revision, Long expectedCurrent, String desiredRecurring, String pin) throws Exception {
        install(fixture(revision, desiredRecurring), expectedCurrent, desiredRecurring, pin);
    }

    ContextInstallResult install(Fixture fixture, Long expectedCurrent, String desired, String pin) {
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
    Fixture fixture(long revision, String desiredRecurring) throws Exception {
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
        plan.put("desired_control_checksum", approvedControlChecksum);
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

    UUID seedEntity(UUID id, String address) {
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

    void seedSensor(String id, UUID credentialId, String print) {
        sql("INSERT INTO platform.sensor(sensor_id,tenant_id,role,status,allow_all_tenant_entities,created_at,updated_at) "
                + "VALUES (:s,:t,'NETWORK','ACTIVE',TRUE,clock_timestamp(),clock_timestamp())",
                Map.of("s", id, "t", tenant));
        sql("INSERT INTO platform.sensor_certificate_credential(credential_id,tenant_id,sensor_id,fingerprint_sha256,"
                + "serial_number,issuer_dn,not_before,not_after,status,activated_at,created_at,updated_at) VALUES "
                + "(:c,:t,:s,:f,'1','CN=a1b-test',now()-interval '1 hour',now()+interval '1 day','ACTIVE',now(),now(),now())",
                Map.of("c", credentialId, "t", tenant, "s", id, "f", print));
    }

    void seedAssignment(String onSensor, String assignmentId, UUID onEntity) {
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

    /** Null is what Core stores for a desired state with no assignments. */
    void desiredChecksum(String checksum) {
        jdbc.update("UPDATE platform.sensor_recurring_state SET desired_checksum=:c WHERE tenant_id=:t",
                new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("c", checksum).addValue("t", tenant));
    }

    void sql(String statement, Map<String, ?> values) {
        jdbc.update(statement, values);
    }

    Map<String, Object> one(String query, UUID grantId) {
        return jdbc.queryForMap(query, Map.of("g", grantId));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
