package com.platform.core.domain.ncm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.controller.NcmSensorController;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityGroupService;
import com.platform.core.domain.inventory.EntityManagementEndpointService;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.inventory.ManagementEndpointAddressType;
import com.platform.core.domain.inventory.TagService;
import com.platform.core.domain.ncm.NcmModels.Job;
import com.platform.core.domain.tenant.Tenant;
import com.platform.core.domain.tenant.TenantMode;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.tenant.TenantStatus;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.persistence.EntityAttributeRepository;
import com.platform.core.persistence.EntityGroupRepository;
import com.platform.core.persistence.EntityIdentifierRepository;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.persistence.EntityRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.NcmRepository;
import com.platform.core.persistence.SiteRepository;
import com.platform.core.persistence.TagRepository;
import com.platform.core.persistence.TenantRepository;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@Tag("postgres")
class NcmSensorHandoffIntegrationTest {

    private static final String PASSWORD = "pw-MARKER-2";

    @TempDir
    Path dir;

    private final ObjectMapper json = new ObjectMapper();

    private PostgresTestSupport pg;
    private EntityManagementEndpointService endpoints;
    private NcmService ncm;
    private MockMvc mvc;
    private Tenant tenant;
    private Entity device;
    private X509Certificate certificate;
    private SensorScope scope;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        NamedParameterJdbcTemplate named = pg.namedJdbc();
        EntityRepository entityRepo = new EntityRepository(named);
        TenantService tenants = new TenantService(new TenantRepository(named));
        EntityService entities = new EntityService(entityRepo, new EntityIdentifierRepository(named),
                new EntityAttributeRepository(named), new MembershipRepository(named), new SiteRepository(named),
                new EntityGroupService(new EntityGroupRepository(named), tenants),
                new TagService(new TagRepository(named), tenants), tenants);
        endpoints = new EntityManagementEndpointService(
                entityRepo, new EntityManagementEndpointRepository(named), mock(SecurityAuditEmitter.class));
        Path key = dir.resolve("key");
        Files.write(key, "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        SecretSealer sealer = new SecretSealer(key.toString());
        NcmRepository repository = new NcmRepository(named);
        ncm = new NcmService(repository, entityRepo, sealer, mock(SecurityAuditEmitter.class));
        NcmSensorService sensors = new NcmSensorService(repository, ncm, endpoints, sealer,
                mock(SecurityAuditEmitter.class));

        tenant = tenants.create("NCM-H", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
        device = entities.create(tenant.tenantId(), "NETWORK_DEVICE", "edge", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, "tester", List.of());
        endpoints.createManual(tenant.tenantId(), device.entityId(), ManagementEndpointAddressType.IPV4,
                "192.0.2.10", true);
        pg.jdbc().update("""
                INSERT INTO platform.sensor
                    (sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at)
                VALUES ('sensor-h', ?, 'NETWORK', 'ACTIVE', TRUE, NOW(), NOW())
                """, tenant.tenantId());
        ncm.configureDevice(tenant.tenantId(), device.entityId(), "cisco_ios", null,
                ncm.createProfile(tenant.tenantId(), "ssh", "netops", "PASSWORD", PASSWORD).profileId(),
                "sensor-h", null, "ACCEPT_NEW", null, null);

        certificate = mock(X509Certificate.class);
        scope = new SensorScope("sensor-h", tenant.tenantId(), null, Set.of(), true);
        mvc = MockMvcBuilders.standaloneSetup(new NcmSensorController(sensors, c -> scope, json))
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new CorrelationIdFilter())
                .build();
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    private MvcResult call(String path, String body) throws Exception {
        return mvc.perform(post("/api/v1/sensor/ncm/" + path)
                .requestAttr("jakarta.servlet.request.X509Certificate", new X509Certificate[]{certificate})
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private JsonNode claim() throws Exception {
        MvcResult result = call("tasks", "");
        assertEquals(200, result.getResponse().getStatus());
        return json.readTree(result.getResponse().getContentAsString());
    }

    private String succeeded(JsonNode task, String config) {
        return "{\"job_id\":\"" + task.get("job_id").asText() + "\",\"entity_id\":\""
                + task.get("entity_id").asText() + "\",\"lease_generation\":" + task.get("lease_generation").asLong()
                + ",\"status\":\"SUCCEEDED\",\"host_key_sha256\":\"SHA256:" + "B".repeat(43)
                + "\",\"content_b64\":\"" + Base64.getEncoder().encodeToString(config.getBytes(StandardCharsets.UTF_8))
                + "\"}";
    }

    private Job latestJob() {
        return ncm.listJobs(tenant.tenantId()).get(0);
    }

    @Test
    void dueDeviceIsBackedUpThroughTheSensorAndTheFirstKeyIsRecorded() throws Exception {
        JsonNode task = claim();
        assertTrue(task.get("has_task").asBoolean());
        List<String> keys = new ArrayList<>();
        task.fieldNames().forEachRemaining(keys::add);
        // The Go client's field names (sensor/internal/coreclient/ncm.go).
        assertEquals(List.of("has_task", "job_id", "entity_id", "lease_generation", "vendor", "address", "port",
                "username", "auth_kind", "secret_b64", "host_key_policy"), keys);
        assertEquals("192.0.2.10", task.get("address").asText());
        assertEquals(PASSWORD, new String(Base64.getDecoder().decode(task.get("secret_b64").asText()),
                StandardCharsets.UTF_8));
        assertEquals("SCHEDULED", latestJob().mode());
        assertEquals("RUNNING", latestJob().state());
        assertFalse(claim().get("has_task").asBoolean(), "a claimed job is not handed out twice");

        MvcResult accepted = call("results", succeeded(task, "hostname a\nend\n"));
        assertEquals(200, accepted.getResponse().getStatus(), accepted.getResponse().getContentAsString());
        assertEquals("STORED", latestJob().targetState());
        assertEquals("SUCCEEDED", latestJob().state());
        assertEquals("SHA256:" + "B".repeat(43),
                ncm.getDevice(tenant.tenantId(), device.entityId()).hostKeySha256());
        assertTrue(call("results", succeeded(task, "hostname z\nend\n")).getResponse().getContentAsString()
                .contains("ALREADY_ACCEPTED"));
        assertEquals(1, ncm.listVersions(tenant.tenantId(), device.entityId()).size());
        assertFalse(claim().get("has_task").asBoolean(), "not due again until the interval passes");
    }

    @Test
    void unchangedFailedAndOnDemandOutcomes() throws Exception {
        call("results", succeeded(claim(), "hostname a\nend\n"));
        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        JsonNode again = claim();
        call("results", succeeded(again, "hostname a\nend\n"));
        assertEquals("UNCHANGED", latestJob().targetState());

        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        JsonNode failing = claim();
        String failed = "{\"job_id\":\"" + failing.get("job_id").asText() + "\",\"entity_id\":\""
                + failing.get("entity_id").asText() + "\",\"lease_generation\":1,\"status\":\"FAILED\","
                + "\"error_code\":\"NCM_AUTH_FAILED\"}";
        assertEquals(200, call("results", failed).getResponse().getStatus());
        assertEquals("FAILED", latestJob().state());
        assertEquals("NCM_AUTH_FAILED", latestJob().errorCode());
        assertTrue(ncm.listChanges(tenant.tenantId()).isEmpty());
    }

    @Test
    void expiredLeaseWrongSensorAndBadBodiesAreRefused() throws Exception {
        JsonNode task = claim();
        String body = succeeded(task, "hostname a\nend\n");

        SensorScope own = scope;
        scope = new SensorScope("sensor-other", tenant.tenantId(), null, Set.of(), true);
        assertEquals(404, call("results", body).getResponse().getStatus());
        scope = new SensorScope("sensor-h", UUID.randomUUID(), null, Set.of(), true);
        assertEquals(404, call("results", body).getResponse().getStatus());
        scope = new SensorScope("sensor-h", tenant.tenantId(), null, Set.of(), false);
        assertEquals(404, call("results", body).getResponse().getStatus(), "entity not allowed to this Sensor");
        scope = own;

        assertEquals(400, call("results", body.replace("\"status\"", "\"tenant_id\":\"x\",\"status\""))
                .getResponse().getStatus());
        assertEquals(409, call("results", body.replace("\"lease_generation\":1", "\"lease_generation\":2"))
                .getResponse().getStatus());
        pg.jdbc().update("UPDATE platform.ncm_job_target SET lease_expires_at = NOW() - INTERVAL '1 second'");
        assertEquals(409, call("results", body).getResponse().getStatus());
        claim();
        assertEquals("TIMED_OUT", latestJob().state());
        assertEquals(409, call("results", body).getResponse().getStatus(), "a late result is not accepted");
        assertTrue(ncm.listVersions(tenant.tenantId(), device.entityId()).isEmpty());
    }

    @Test
    void roleWithoutSshGetsNoTaskAndOversizedTextFailsTheJob() throws Exception {
        JsonNode task = claim();
        // Within the limit as bytes, but every invalid byte becomes three bytes of text.
        byte[] invalid = new byte[NcmService.MAX_CONFIG_BYTES / 2];
        java.util.Arrays.fill(invalid, (byte) 0xff);
        String body = succeeded(task, "").replace("\"content_b64\":\"\"",
                "\"content_b64\":\"" + Base64.getEncoder().encodeToString(invalid) + "\"");
        assertEquals(200, call("results", body).getResponse().getStatus());
        assertEquals("NCM_OUTPUT_TOO_LARGE", latestJob().errorCode());

        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        pg.jdbc().update("UPDATE platform.sensor SET role = 'SYNTHETIC'");
        assertFalse(claim().get("has_task").asBoolean());
        assertEquals("NCM_SENSOR_NOT_ALLOWED", latestJob().errorCode());
    }

    private String failed(JsonNode task, String code) {
        return "{\"job_id\":\"" + task.get("job_id").asText() + "\",\"entity_id\":\""
                + task.get("entity_id").asText() + "\",\"lease_generation\":" + task.get("lease_generation").asLong()
                + ",\"status\":\"FAILED\",\"error_code\":\"" + code + "\",\"host_key_sha256\":\"SHA256:"
                + "C".repeat(43) + "\"}";
    }

    private String pinnedKey() {
        return ncm.getDevice(tenant.tenantId(), device.entityId()).hostKeySha256();
    }

    @Test
    void firstKeyIsPinnedWhenLoginFailsButNotOnAMismatch() throws Exception {
        assertEquals(200, call("results", failed(claim(), "NCM_HOST_KEY_MISMATCH")).getResponse().getStatus());
        assertEquals(null, pinnedKey());
        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        assertEquals(200, call("results", failed(claim(), "NCM_AUTH_FAILED")).getResponse().getStatus());
        assertEquals("SHA256:" + "C".repeat(43), pinnedKey());
        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        assertEquals(pinnedKey(), claim().get("host_key_sha256").asText());
    }

    @Test
    void resultIsRefusedAfterTheDeviceIsReassigned() throws Exception {
        JsonNode task = claim();
        pg.jdbc().update("""
                INSERT INTO platform.sensor
                    (sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at)
                VALUES ('sensor-new', ?, 'NETWORK', 'ACTIVE', TRUE, NOW(), NOW())
                """, tenant.tenantId());
        pg.jdbc().update("UPDATE platform.ncm_device SET sensor_id = 'sensor-new'");
        assertEquals(409, call("results", succeeded(task, "hostname a\nend\n")).getResponse().getStatus());
        assertTrue(ncm.listVersions(tenant.tenantId(), device.entityId()).isEmpty());
        assertEquals(null, pinnedKey());
    }

    @Test
    void storageLimitFailsTheJob() throws Exception {
        ncm.setMaxStoredBytes(1);
        assertEquals(200, call("results", succeeded(claim(), "hostname a\nend\n")).getResponse().getStatus());
        assertEquals("NCM_STORAGE_LIMIT", latestJob().errorCode());
    }

    private NcmModels.DeviceStatus status() {
        NcmModels.DeviceStatusPage page = ncm.listDeviceStatus(tenant.tenantId(), 1, 50);
        assertEquals(1, page.total());
        assertFalse(page.hasMore());
        return page.items().get(0);
    }

    @Test
    void deviceStatusFollowsTheBackups() throws Exception {
        assertEquals("NEVER_BACKED_UP", status().status());
        assertEquals("edge", status().displayName());

        call("results", succeeded(claim(), "hostname a\nend\n"));
        assertEquals("CURRENT", status().status());
        assertEquals(1, status().versionCount());
        assertEquals(null, status().lastChangeAt(), "a first backup is not a change");
        assertTrue(status().hostKeyPinned());

        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        call("results", succeeded(claim(), "hostname b\nend\n"));
        assertEquals(2, status().versionCount());
        assertTrue(status().lastChangeAt() != null);

        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        call("results", failed(claim(), "NCM_AUTH_FAILED"));
        assertEquals("FAILING", status().status());
        assertEquals("NCM_AUTH_FAILED", status().lastErrorCode());
        assertTrue(status().lastSuccessAt() != null);

        pg.jdbc().update("DELETE FROM platform.ncm_job_target WHERE state = 'FAILED'");
        pg.jdbc().update("UPDATE platform.ncm_job_target SET updated_at = NOW() - INTERVAL '40 days'");
        assertEquals("STALE", status().status());
        pg.jdbc().update("UPDATE platform.ncm_device SET enabled = FALSE");
        assertEquals("DISABLED", status().status());
        assertTrue(ncm.listDeviceStatus(UUID.randomUUID(), 1, 50).items().isEmpty());
    }

    @Test
    void credentialIsNotReleasedIfTheDeviceMovesDuringTheClaim() throws Exception {
        pg.jdbc().update("""
                INSERT INTO platform.sensor
                    (sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at)
                VALUES ('sensor-new', ?, 'NETWORK', 'ACTIVE', TRUE, NOW(), NOW())
                """, tenant.tenantId());
        // Reassigns the device at the moment the target is claimed.
        pg.jdbc().execute("""
                CREATE FUNCTION platform.ncm_test_move() RETURNS trigger AS $$
                BEGIN UPDATE platform.ncm_device SET sensor_id = 'sensor-new'; RETURN NEW; END $$ LANGUAGE plpgsql
                """);
        pg.jdbc().execute("""
                CREATE TRIGGER ncm_test_move AFTER UPDATE ON platform.ncm_job_target
                FOR EACH ROW WHEN (NEW.state = 'CAPTURING') EXECUTE FUNCTION platform.ncm_test_move()
                """);
        MvcResult result = call("tasks", "");
        assertEquals(200, result.getResponse().getStatus());
        assertFalse(result.getResponse().getContentAsString().contains("secret_b64"));
        assertEquals("NCM_SENSOR_NOT_ALLOWED", latestJob().errorCode());
        pg.jdbc().execute("DROP TRIGGER ncm_test_move ON platform.ncm_job_target");
        pg.jdbc().execute("DROP FUNCTION platform.ncm_test_move()");
    }

    @Test
    void resultIsRefusedAfterTheSettingsChange() throws Exception {
        JsonNode task = claim();
        ncm.configureDevice(tenant.tenantId(), device.entityId(), "arista_eos", null,
                ncm.getDevice(tenant.tenantId(), device.entityId()).credentialProfileId(), "sensor-h", null,
                "ACCEPT_NEW", null, null);
        assertEquals(409, call("results", succeeded(task, "hostname a\nend\n")).getResponse().getStatus());
        assertEquals(null, pinnedKey());
        assertTrue(ncm.listVersions(tenant.tenantId(), device.entityId()).isEmpty());
    }

    @Test
    void resultIsRefusedAfterTheEndpointChanges() throws Exception {
        JsonNode task = claim();
        endpoints.createManual(tenant.tenantId(), device.entityId(), ManagementEndpointAddressType.IPV4,
                "192.0.2.20", true);
        assertEquals(409, call("results", succeeded(task, "hostname a\nend\n")).getResponse().getStatus());
        assertTrue(ncm.listVersions(tenant.tenantId(), device.entityId()).isEmpty());
    }

    @Test
    void anAbandonedLeaseDoesNotBlockANewRequest() throws Exception {
        claim();
        pg.jdbc().update("UPDATE platform.ncm_job_target SET lease_expires_at = NOW() - INTERVAL '1 second'");
        ncm.requestBackup(tenant.tenantId(), device.entityId(), null);
        assertTrue(claim().get("has_task").asBoolean());
    }

    @Test
    void noCertificateIsUnauthorized() throws Exception {
        mvc.perform(post("/api/v1/sensor/ncm/tasks"))
                .andExpect(result -> assertEquals(401, result.getResponse().getStatus()));
    }
}
