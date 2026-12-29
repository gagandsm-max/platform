package com.platform.core.domain.ncm;

import com.platform.core.api.NcmController;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityGroupService;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.inventory.TagService;
import com.platform.core.domain.ncm.NcmModels.CaptureResult;
import com.platform.core.domain.ncm.NcmModels.ConfigVersion;
import com.platform.core.domain.ncm.NcmModels.CredentialProfile;
import com.platform.core.domain.tenant.Tenant;
import com.platform.core.domain.tenant.TenantMode;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.tenant.TenantStatus;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.persistence.EntityAttributeRepository;
import com.platform.core.persistence.EntityGroupRepository;
import com.platform.core.persistence.EntityIdentifierRepository;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@Tag("postgres")
class NcmIntegrationTest {

    private static final String FINGERPRINT = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String PASSWORD = "pw-MARKER-1";

    @TempDir
    Path dir;

    private PostgresTestSupport pg;
    private TenantService tenants;
    private EntityService entities;
    private NcmService ncm;
    private MockMvc mvc;
    private Tenant tenantA;
    private Tenant tenantB;
    private Entity deviceA;
    private Entity deviceB;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        NamedParameterJdbcTemplate named = pg.namedJdbc();
        TenantRepository tenantRepo = new TenantRepository(named);
        SiteRepository siteRepo = new SiteRepository(named);
        EntityRepository entityRepo = new EntityRepository(named);
        tenants = new TenantService(tenantRepo);
        entities = new EntityService(entityRepo, new EntityIdentifierRepository(named),
                new EntityAttributeRepository(named), new MembershipRepository(named), siteRepo,
                new EntityGroupService(new EntityGroupRepository(named), tenants),
                new TagService(new TagRepository(named), tenants), tenants);
        Path key = dir.resolve("key");
        Files.write(key, "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        ncm = new NcmService(new NcmRepository(named), entityRepo, new SecretSealer(key.toString()),
                mock(SecurityAuditEmitter.class));
        mvc = MockMvcBuilders.standaloneSetup(new NcmController(ncm))
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new CorrelationIdFilter())
                .build();

        tenantA = tenants.create("NCM-A", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
        tenantB = tenants.create("NCM-B", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
        deviceA = device(tenantA, "edge-a");
        deviceB = device(tenantB, "edge-b");
        sensor(tenantA, "sensor-a");
        sensor(tenantB, "sensor-b");
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    private Entity device(Tenant tenant, String name) {
        return entities.create(tenant.tenantId(), "NETWORK_DEVICE", name, null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, "tester", List.of());
    }

    private void sensor(Tenant tenant, String sensorId) {
        pg.jdbc().update("""
                INSERT INTO platform.sensor
                    (sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at)
                VALUES (?, ?, 'NETWORK', 'ACTIVE', TRUE, NOW(), NOW())
                """, sensorId, tenant.tenantId());
    }

    private CredentialProfile profile(Tenant tenant) {
        return ncm.createProfile(tenant.tenantId(), "core-ssh", "netops", "PASSWORD", PASSWORD);
    }

    private void configure(Tenant tenant, Entity entity, UUID profileId, String sensorId) {
        ncm.configureDevice(tenant.tenantId(), entity.entityId(), "cisco_ios", null, profileId, sensorId, null,
                null, FINGERPRINT, null);
    }

    private CaptureResult capture(String text) {
        return ncm.recordCapture(tenantA.tenantId(), deviceA.entityId(), text.getBytes(StandardCharsets.UTF_8),
                "sensor-a", null);
    }

    @Test
    void secretsAndConfigurationsAreNotStoredOrReturnedInClearText() throws Exception {
        CredentialProfile profile = profile(tenantA);
        configure(tenantA, deviceA, profile.profileId(), "sensor-a");
        CaptureResult first = capture("hostname edge\nsnmp-server community COMMUNITY-MARKER RO\n");

        String stored = pg.jdbc().queryForObject("""
                SELECT string_agg(encode(secret_ciphertext, 'escape') || row_to_json(p)::text, '')
                  FROM platform.credential_profile p
                """, String.class);
        assertFalse(stored.contains(PASSWORD));
        String blob = pg.jdbc().queryForObject(
                "SELECT encode(ciphertext, 'escape') FROM platform.ncm_config_content", String.class);
        assertFalse(blob.contains("COMMUNITY-MARKER"));
        assertFalse(blob.contains("hostname"));

        String base = "/api/v1/tenants/" + tenantA.tenantId();
        String profiles = mvc.perform(get(base + "/credential-profiles")).andReturn()
                .getResponse().getContentAsString();
        assertTrue(profiles.contains("core-ssh"));
        assertFalse(profiles.contains(PASSWORD));
        String content = mvc.perform(get(base + "/entities/" + deviceA.entityId() + "/configs/"
                + first.configVersionId())).andReturn().getResponse().getContentAsString();
        assertTrue(content.contains("hostname edge"), content);
        assertTrue(content.contains("redacted:"), content);
        assertFalse(content.contains("COMMUNITY-MARKER"), content);
    }

    @Test
    void versionsAreRecordedOnlyOnChangeAndARevertIsAChange() throws Exception {
        configure(tenantA, deviceA, profile(tenantA).profileId(), "sensor-a");

        CaptureResult first = capture("! Last configuration change at 1\nhostname a\n");
        assertFalse(first.changed(), "the first version is a baseline, not a change");
        CaptureResult same = capture("! Last configuration change at 2\nhostname a\n");
        assertFalse(same.changed());
        assertEquals(first.configVersionId(), same.configVersionId());
        CaptureResult second = capture("hostname b\n");
        assertTrue(second.changed());
        CaptureResult reverted = capture("hostname a\n");
        assertTrue(reverted.changed(), "a revert must be recorded");

        List<ConfigVersion> versions = ncm.listVersions(tenantA.tenantId(), deviceA.entityId());
        assertEquals(3, versions.size());
        assertEquals(reverted.configVersionId(), versions.get(0).configVersionId());
        assertEquals(second.configVersionId(), versions.get(0).previousVersionId());
        assertEquals(2, ncm.listChanges(tenantA.tenantId()).size());

        String base = "/api/v1/tenants/" + tenantA.tenantId();
        String diff = mvc.perform(get(base + "/ncm/diffs").param("from", first.configVersionId().toString())
                .param("to", second.configVersionId().toString())).andReturn().getResponse().getContentAsString();
        assertTrue(diff.contains("-hostname a\\n+hostname b"), diff);
    }

    @Test
    void onlyTheNewestVersionsAreKept() {
        configure(tenantA, deviceA, profile(tenantA).profileId(), "sensor-a");
        for (int i = 0; i < NcmService.MAX_VERSIONS_PER_DEVICE + 3; i++) {
            capture("hostname n" + i + "\n");
        }
        assertEquals(NcmService.MAX_VERSIONS_PER_DEVICE,
                ncm.listVersions(tenantA.tenantId(), deviceA.entityId()).size());
        assertEquals(NcmService.MAX_VERSIONS_PER_DEVICE, pg.jdbc().queryForObject(
                "SELECT COUNT(*) FROM platform.ncm_config_content", Integer.class));
    }

    @Test
    void anotherTenantCanNeitherReadNorReference() throws Exception {
        CredentialProfile profileA = profile(tenantA);
        CredentialProfile profileB = profile(tenantB);
        configure(tenantA, deviceA, profileA.profileId(), "sensor-a");
        CaptureResult version = capture("hostname a\n");
        UUID b = tenantB.tenantId();

        assertEquals(List.of(), ncm.listChanges(b));
        assertThrows(DomainException.class, () -> ncm.getDevice(b, deviceA.entityId()));
        assertThrows(DomainException.class, () -> ncm.listVersions(b, deviceA.entityId()));
        assertThrows(DomainException.class,
                () -> ncm.getContent(b, deviceA.entityId(), version.configVersionId()));
        assertThrows(DomainException.class,
                () -> ncm.diff(b, version.configVersionId(), version.configVersionId()));
        // Own entity, foreign credential profile or foreign Sensor.
        assertThrows(DomainException.class, () -> configure(tenantB, deviceB, profileA.profileId(), "sensor-b"));
        assertThrows(DomainException.class, () -> configure(tenantB, deviceB, profileB.profileId(), "sensor-a"));
        mvc.perform(get("/api/v1/tenants/" + b + "/entities/" + deviceA.entityId() + "/configs/"
                        + version.configVersionId()))
                .andExpect(result -> assertEquals(404, result.getResponse().getStatus()));
    }

    @Test
    void deviceConfigurationAndJobRulesAreEnforced() throws Exception {
        UUID profileId = profile(tenantA).profileId();
        String base = "/api/v1/tenants/" + tenantA.tenantId();
        String strictWithoutKey = "{\"vendor\":\"cisco_ios\",\"credentialProfileId\":\"" + profileId
                + "\",\"sensorId\":\"sensor-a\"}";
        mvc.perform(put(base + "/entities/" + deviceA.entityId() + "/ncm")
                        .contentType(MediaType.APPLICATION_JSON).content(strictWithoutKey))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
        mvc.perform(post(base + "/ncm/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"entityId\":\"" + deviceA.entityId() + "\"}"))
                .andExpect(result -> assertEquals(404, result.getResponse().getStatus()));

        configure(tenantA, deviceA, profileId, "sensor-a");
        ncm.requestBackup(tenantA.tenantId(), deviceA.entityId(), "change review");
        assertEquals(1, ncm.listJobs(tenantA.tenantId()).size());
        assertEquals("PENDING", ncm.listJobs(tenantA.tenantId()).get(0).targetState());
        assertThrows(DataIntegrityViolationException.class,
                () -> pg.tx().execute(status -> ncm.requestBackup(tenantA.tenantId(), deviceA.entityId(), null)));
        assertEquals(1, ncm.listJobs(tenantA.tenantId()).size(), "the rejected job leaves no row");
    }

    @Test
    void sensorWithoutSshInItsRoleIsRefused() {
        UUID profileId = profile(tenantA).profileId();
        pg.jdbc().update("UPDATE platform.sensor SET role = 'SYNTHETIC' WHERE sensor_id = 'sensor-a'");
        assertThrows(DomainException.class, () -> configure(tenantA, deviceA, profileId, "sensor-a"));
        pg.jdbc().update("UPDATE platform.sensor SET role = 'INFRASTRUCTURE' WHERE sensor_id = 'sensor-a'");
        configure(tenantA, deviceA, profileId, "sensor-a");
    }

    @Test
    void sizeLimitAppliesToTheDecodedText() {
        configure(tenantA, deviceA, profile(tenantA).profileId(), "sensor-a");
        byte[] invalid = new byte[NcmService.MAX_CONFIG_BYTES / 2];
        java.util.Arrays.fill(invalid, (byte) 0xff);
        assertThrows(DomainException.class, () -> ncm.recordCapture(tenantA.tenantId(), deviceA.entityId(),
                invalid, "sensor-a", null));

        byte[] atLimit = new byte[NcmService.MAX_CONFIG_BYTES];
        java.util.Arrays.fill(atLimit, (byte) 'a');
        CaptureResult stored = ncm.recordCapture(tenantA.tenantId(), deviceA.entityId(), atLimit, "sensor-a", null);
        assertTrue(ncm.getContent(tenantA.tenantId(), deviceA.entityId(), stored.configVersionId())
                .redactedContent().startsWith("aaaa"));
    }

    @Test
    void storedDigestIsKeyedAndNeverSerialised() throws Exception {
        configure(tenantA, deviceA, profile(tenantA).profileId(), "sensor-a");
        byte[] config = "hostname a\nend\n".getBytes(StandardCharsets.UTF_8);
        ncm.recordCapture(tenantA.tenantId(), deviceA.entityId(), config, "sensor-a", null);
        String stored = pg.jdbc().queryForObject(
                "SELECT ENCODE(content_hash, 'hex') FROM platform.ncm_config_version", String.class);
        String unkeyed = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(config));
        org.junit.jupiter.api.Assertions.assertNotEquals(unkeyed, stored);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .writeValueAsString(ncm.listVersions(tenantA.tenantId(), deviceA.entityId()));
        assertFalse(json.contains(stored), json);
        assertFalse(json.contains("contentDigest"), json);
    }

    @Test
    void tenantStorageLimitRefusesANewVersion() {
        configure(tenantA, deviceA, profile(tenantA).profileId(), "sensor-a");
        byte[] first = "hostname a\nend\n".getBytes(StandardCharsets.UTF_8);
        ncm.recordCapture(tenantA.tenantId(), deviceA.entityId(), first, "sensor-a", null);
        ncm.setMaxStoredBytes(1);
        CaptureResult refused = ncm.recordCapture(tenantA.tenantId(), deviceA.entityId(),
                "hostname b\nend\n".getBytes(StandardCharsets.UTF_8), "sensor-a", null);
        assertNull(refused.configVersionId());
        assertFalse(refused.changed());
        assertEquals(1, ncm.listVersions(tenantA.tenantId(), deviceA.entityId()).size());
    }

    @Test
    void schemaRefusesStrictPolicyWithoutFingerprint() {
        configure(tenantA, deviceA, profile(tenantA).profileId(), "sensor-a");
        assertThrows(DataIntegrityViolationException.class,
                () -> pg.jdbc().update("UPDATE platform.ncm_device SET host_key_sha256 = NULL"));
    }
}
