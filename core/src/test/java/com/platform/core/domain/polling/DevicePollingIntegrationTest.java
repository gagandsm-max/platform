package com.platform.core.domain.polling;

import com.platform.core.api.DevicePollingController;
import com.platform.core.api.SnmpCredentialController;
import com.platform.core.api.TenantSensorController;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.controller.ProductionSensorPollAssignmentController;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.EntityGroupService;
import com.platform.core.domain.inventory.EntityManagementEndpointService;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.TagService;
import com.platform.core.persistence.NcmRepository;
import com.platform.core.domain.ncm.NcmService;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.domain.polling.DevicePollingService.PollDeviceSummary;
import com.platform.core.domain.polling.DevicePollingService.UpsertPollDeviceCommand;
import com.platform.core.domain.polling.SnmpCredentialProfileService.SnmpCredentialMetadata;
import com.platform.core.domain.tenant.Tenant;
import com.platform.core.domain.tenant.TenantMode;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.tenant.TenantStatus;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.persistence.EntityAttributeRepository;
import com.platform.core.persistence.EntityGroupRepository;
import com.platform.core.persistence.EntityIdentifierRepository;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.persistence.EntityRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.SiteRepository;
import com.platform.core.persistence.TagRepository;
import com.platform.core.persistence.TenantRepository;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.*;
import com.platform.core.security.identity.*;
import org.springframework.security.core.context.SecurityContextHolder;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Tag("postgres")
class DevicePollingIntegrationTest {

    private static final String COMMUNITY_MARKER = "v2c-secret-MARKER";
    private static final String V3_AUTH_MARKER = "v3-auth-MARKER-99";
    private static final String V3_PRIV_MARKER = "v3-priv-MARKER-88";

    @TempDir
    Path dir;

    private PostgresTestSupport pg;
    private SnmpCredentialProfileService credentials;
    private DevicePollingService polling;
    private NcmService ncm;
    private MockMvc mvc;
    private MockMvc sensorMvc;
    private Tenant tenantA;
    private Tenant tenantB;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();

        NamedParameterJdbcTemplate named = pg.namedJdbc();
        TenantRepository tenantRepo = new TenantRepository(named);
        SiteRepository siteRepo = new SiteRepository(named);
        EntityRepository entityRepo = new EntityRepository(named);
        EntityManagementEndpointRepository endpointRepo = new EntityManagementEndpointRepository(named);
        TenantService tenants = new TenantService(tenantRepo);
        EntityService entityService = new EntityService(
                entityRepo,
                new EntityIdentifierRepository(named),
                new EntityAttributeRepository(named),
                new MembershipRepository(named),
                siteRepo,
                new EntityGroupService(new EntityGroupRepository(named), tenants),
                new TagService(new TagRepository(named), tenants),
                tenants);
        SecurityAuditEmitter audit = mock(SecurityAuditEmitter.class);
        EntityManagementEndpointService endpointService = new EntityManagementEndpointService(entityRepo, endpointRepo, audit);

        Path keyFile = dir.resolve("secret.key");
        Files.writeString(keyFile, "0123456789abcdef0123456789abcdef", StandardCharsets.US_ASCII);
        SecretSealer sealer = new SecretSealer(keyFile.toString());

        DataSourceTransactionManager txManager = new DataSourceTransactionManager(pg.dataSource());
        NcmRepository ncmRepo = new NcmRepository(named);
        ncm = new NcmService(ncmRepo, entityRepo, sealer, audit);
        credentials = new SnmpCredentialProfileService(named, sealer, audit);
        polling = new DevicePollingService(
                named,
                txManager,
                entityService,
                endpointService,
                endpointRepo,
                new SensorControlRepository(named),
                credentials,
                audit);

        tenantA = tenants.create("Poll-A", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
        tenantB = tenants.create("Poll-B", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
        insertSensor(tenantA.tenantId(), "sensor-net-1");
        insertSensor(tenantA.tenantId(), "sensor-net-2");
        insertSensor(tenantB.tenantId(), "sensor-net-b");
        login(grant(tenantA, PlatformPermissions.CREDENTIAL_USE, ResourceScope.tenantWide(ResourceType.CREDENTIAL)),
                grant(tenantB, PlatformPermissions.CREDENTIAL_USE, ResourceScope.tenantWide(ResourceType.CREDENTIAL)));

        mvc = MockMvcBuilders.standaloneSetup(
                        new SnmpCredentialController(credentials),
                        new TenantSensorController(named),
                        new DevicePollingController(polling))
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new CorrelationIdFilter())
                .build();

        SensorAuthorityResolver resolver = cert -> {
            String cn = cert.getSubjectX500Principal().getName();
            if (cn.contains("sensor-net-2")) {
                return new SensorScope("sensor-net-2", tenantA.tenantId(), null, Set.of(), false);
            }
            if (cn.contains("sensor-net-b")) {
                return new SensorScope("sensor-net-b", tenantB.tenantId(), null, Set.of(), false);
            }
            return new SensorScope("sensor-net-1", tenantA.tenantId(), null, Set.of(), false);
        };
        sensorMvc = MockMvcBuilders.standaloneSetup(new ProductionSensorPollAssignmentController(resolver, polling))
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void snmpCredentialsAreWriteOnlySealedAndIsolatedFromNcmAndOtherTenants() throws Exception {
        String body = mvc.perform(post("/api/v1/tenants/{t}/snmp-credentials", tenantA.tenantId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "displayName": "branch-v2c",
                                  "profileType": "SNMP_V2C",
                                  "authKind": "COMMUNITY",
                                  "secret": "%s"
                                }
                                """.formatted(COMMUNITY_MARKER)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.secretConfigured").value(true))
                .andExpect(jsonPath("$.profileType").value("SNMP_V2C"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertFalse(body.contains(COMMUNITY_MARKER), "create response must never echo secret");

        mvc.perform(get("/api/v1/tenants/{t}/snmp-credentials", tenantA.tenantId()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$[0].displayName").value("branch-v2c"))
                .andExpect(jsonPath("$[0].secretConfigured").value(true))
                .andExpect(jsonPath("$[0].secret").doesNotExist())
                .andExpect(jsonPath("$[0]").value(not(containsString(COMMUNITY_MARKER))));

        // NCM listing must ignore SNMP profiles completely.
        assertTrue(ncm.listProfiles(tenantA.tenantId()).isEmpty());

        // Request DTO redacts secret values in toString().
        var req = new SnmpCredentialController.CreateSnmpCredentialRequest(
                "x", "SNMP_V3", "V3_AUTH_PRIV", "netops", "SHA256", "AES128", V3_AUTH_MARKER, V3_PRIV_MARKER);
        assertFalse(req.toString().contains(V3_AUTH_MARKER));
        assertFalse(req.toString().contains(V3_PRIV_MARKER));

        // Tenant B cannot see Tenant A's credentials.
        mvc.perform(get("/api/v1/tenants/{t}/snmp-credentials", tenantB.tenantId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void fullDevicePollingLifecycleAddEditReassignDisableAndEnableDrivesMtlsDelivery() throws Exception {
        SnmpCredentialMetadata v3 = credentials.create(
                tenantA.tenantId(),
                "core-v3",
                "SNMP_V3",
                "V3_AUTH_PRIV",
                "snmp-mon",
                "SHA256",
                "AES128",
                V3_AUTH_MARKER,
                V3_PRIV_MARKER);

        // Tenant Sensor list shows only Tenant A sensors.
        mvc.perform(get("/api/v1/tenants/{t}/sensors", tenantA.tenantId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].sensorId").value("sensor-net-1"));

        // Add device -> issues V015 grant + sensor_allowed_entity + config row.
        PollDeviceSummary created = polling.createDevice(
                tenantA.tenantId(),
                new UpsertPollDeviceCommand(
                        "core-sw-01",
                        "NETWORK_DEVICE",
                        "192.0.2.10",
                        "IPV4",
                        "sensor-net-1",
                        "SNMP",
                        1161,
                        30,
                        v3.profileId(),
                        true,
                        null));
        assertEquals("sensor-net-1", created.sensorId());
        assertEquals(1161, created.snmpPort());
        assertEquals(30, created.intervalSeconds());
        assertTrue(created.icmpEnabled());
        assertNotNull(created.activeGrantId());
        assertNotNull(created.activeIcmpGrantId());
        assertTrue(created.enabled());

        // In-use credential cannot be deleted while referenced.
        mvc.perform(delete("/api/v1/tenants/{t}/snmp-credentials/{id}", tenantA.tenantId(), v3.profileId()))
                .andExpect(status().isConflict());

        // mTLS Sensor 1 receives both SNMP (with unsealed SNMPv3 credentials) and companion ICMP assignment.
        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-1")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.assignments.length()").value(2))
                .andExpect(jsonPath("$.assignments[0].protocol").value("SNMP"))
                .andExpect(jsonPath("$.assignments[0].address").value("192.0.2.10"))
                .andExpect(jsonPath("$.assignments[0].port").value(1161))
                .andExpect(jsonPath("$.assignments[0].intervalSeconds").value(30))
                .andExpect(jsonPath("$.assignments[0].snmpCredentials.version").value("v3"))
                .andExpect(jsonPath("$.assignments[0].snmpCredentials.securityLevel").value("authPriv"))
                .andExpect(jsonPath("$.assignments[0].snmpCredentials.authPassword").value(V3_AUTH_MARKER))
                .andExpect(jsonPath("$.assignments[0].snmpCredentials.privPassword").value(V3_PRIV_MARKER))
                .andExpect(jsonPath("$.assignments[1].protocol").value("ICMP"))
                .andExpect(jsonPath("$.assignments[1].address").value("192.0.2.10"))
                .andExpect(jsonPath("$.assignments[1].port").value(0))
                .andExpect(jsonPath("$.assignments[1].intervalSeconds").value(30));

        // Cross-tenant Sensor receives 204.
        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-b")))
                .andExpect(status().isNoContent());

        // Edit device interval, address, and reassign to sensor-net-2 (preserves icmpEnabled=true).
        PollDeviceSummary edited = polling.editDevice(
                tenantA.tenantId(),
                created.entityId(),
                new UpsertPollDeviceCommand(
                        "core-sw-01-renamed",
                        null,
                        "192.0.2.11",
                        null,
                        "sensor-net-2",
                        "SNMP",
                        161,
                        60,
                        v3.profileId(),
                        true,
                        null));
        assertEquals("sensor-net-2", edited.sensorId());
        assertEquals("192.0.2.11", edited.address());
        assertEquals(60, edited.intervalSeconds());
        assertTrue(edited.icmpEnabled());
        assertTrue(edited.assignmentGeneration() > created.assignmentGeneration());

        // Sensor 1 now gets 204; Sensor 2 gets both SNMP and companion ICMP assignments.
        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-1")))
                .andExpect(status().isNoContent());
        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignments.length()").value(2))
                .andExpect(jsonPath("$.assignments[0].address").value("192.0.2.11"))
                .andExpect(jsonPath("$.assignments[0].intervalSeconds").value(60))
                .andExpect(jsonPath("$.assignments[1].protocol").value("ICMP"));

        // Explicitly disabling companion ICMP supersedes both prior grants and leaves only SNMP.
        PollDeviceSummary snmpOnly = polling.editDevice(
                tenantA.tenantId(),
                created.entityId(),
                new UpsertPollDeviceCommand(
                        null, null, null, null, null, null, null, null, null, null, false));
        assertFalse(snmpOnly.icmpEnabled());
        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignments.length()").value(1))
                .andExpect(jsonPath("$.assignments[0].protocol").value("SNMP"));

        // Disable device -> revokes grant, Sensor 2 gets 204.
        PollDeviceSummary disabled = polling.setEnabled(tenantA.tenantId(), created.entityId(), false);
        assertFalse(disabled.enabled());
        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-2")))
                .andExpect(status().isNoContent());

        // Re-enable -> issues new grant, Sensor 2 receives assignment again.
        PollDeviceSummary reenabled = polling.setEnabled(tenantA.tenantId(), created.entityId(), true);
        assertTrue(reenabled.enabled());
        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignments.length()").value(1));

        // Cross-tenant credential assignment fails closed.
        DomainException crossTenantEx = assertThrows(DomainException.class, () -> polling.createDevice(
                tenantB.tenantId(),
                new UpsertPollDeviceCommand(
                        "bad-cross",
                        "NETWORK_DEVICE",
                        "192.0.2.12",
                        "IPV4",
                        "sensor-net-b",
                        "SNMP",
                        161,
                        30,
                        v3.profileId(),
                        true,
                        true)));
        assertEquals("CREDENTIAL_PROFILE_NOT_FOUND", crossTenantEx.getCode());
    }

    @Test
    void snmpV1CredentialAndDefaultCompanionIcmpCheckWorkEndToEnd() throws Exception {
        String v1Create = mvc.perform(post("/api/v1/tenants/{t}/snmp-credentials", tenantA.tenantId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "displayName": "legacy-v1",
                                  "profileType": "SNMP_V1",
                                  "authKind": "COMMUNITY",
                                  "secret": "%s"
                                }
                                """.formatted(COMMUNITY_MARKER)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.profileType").value("SNMP_V1"))
                .andExpect(jsonPath("$.secretConfigured").value(true))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertFalse(v1Create.contains(COMMUNITY_MARKER));
        assertTrue(ncm.listProfiles(tenantA.tenantId()).isEmpty());

        UUID v1CredId = credentials.list(tenantA.tenantId()).stream()
                .filter(c -> "legacy-v1".equals(c.displayName()))
                .findFirst()
                .orElseThrow()
                .profileId();

        PollDeviceSummary v1Device = polling.createDevice(
                tenantA.tenantId(),
                new UpsertPollDeviceCommand(
                        "legacy-sw-v1",
                        "SWITCH",
                        "192.0.2.50",
                        "IPV4",
                        "sensor-net-1",
                        "SNMP",
                        161,
                        20,
                        v1CredId,
                        true,
                        null));
        assertTrue(v1Device.icmpEnabled());

        sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignments.length()").value(2))
                .andExpect(jsonPath("$.assignments[0].protocol").value("SNMP"))
                .andExpect(jsonPath("$.assignments[0].snmpCredentials.version").value("v1"))
                .andExpect(jsonPath("$.assignments[0].snmpCredentials.community").value(COMMUNITY_MARKER))
                .andExpect(jsonPath("$.assignments[1].protocol").value("ICMP"))
                .andExpect(jsonPath("$.assignments[1].address").value("192.0.2.50"));
    }

    @Test
    void entityRightsAloneCannotDirectAStoredCredential() throws Exception {
        UUID t = tenantA.tenantId();
        UUID cred = community("shared");
        UUID other = community("other");
        PollDeviceSummary device = polling.createDevice(t, snmp("sw-1", "192.0.2.20", cred));
        PermissionGrant create = grant(tenantA, PlatformPermissions.ENTITY_CREATE, ResourceScope.tenantWide(ResourceType.ENTITY));
        PermissionGrant update = grant(tenantA, PlatformPermissions.ENTITY_UPDATE, ResourceScope.tenantWide(ResourceType.ENTITY));
        login(create, update,
                grant(tenantA, PlatformPermissions.CREDENTIAL_USE, ResourceScope.named(ResourceType.CREDENTIAL, List.of(other))),
                grant(tenantB, PlatformPermissions.CREDENTIAL_USE, ResourceScope.tenantWide(ResourceType.CREDENTIAL)));

        mvc.perform(post("/api/v1/tenants/{t}/poll-devices", t).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\":\"evil\",\"address\":\"198.51.100.9\","
                                + "\"sensorId\":\"sensor-net-1\",\"credentialProfileId\":\"" + cred + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CREDENTIAL_USE_DENIED"));
        for (UpsertPollDeviceCommand edit : List.of(
                edit("198.51.100.9", null, null, null),
                edit(null, null, 9999, null),
                edit(null, "sensor-net-2", null, null))) {
            assertEquals("CREDENTIAL_USE_DENIED", assertThrows(DomainException.class,
                    () -> polling.editDevice(t, device.entityId(), edit)).getCode());
        }
        var delivered = polling.forSensor(t, "sensor-net-1");
        assertEquals(2, delivered.size());
        assertEquals("192.0.2.20", delivered.get(0).address());
        assertEquals(161, delivered.get(0).port());
        assertEquals(1, polling.list(t).size());

        // Stopping needs no credential right; starting again does.
        assertFalse(polling.setEnabled(t, device.entityId(), false).enabled());
        assertEquals("CREDENTIAL_USE_DENIED", assertThrows(DomainException.class,
                () -> polling.setEnabled(t, device.entityId(), true)).getCode());

        // An ICMP device needs no credential right, but cannot gain a credential without one.
        PollDeviceSummary ping = polling.createDevice(t, new UpsertPollDeviceCommand(
                "ping-1", null, "192.0.2.21", null, "sensor-net-1", "ICMP", null, null, null, null, null));
        assertEquals("CREDENTIAL_USE_DENIED", assertThrows(DomainException.class, () -> polling.editDevice(t,
                ping.entityId(), new UpsertPollDeviceCommand(null, null, null, null, null, "SNMP", null, null,
                        cred, null, null))).getCode());

        SecurityContextHolder.clearContext();
        assertThrows(UnauthorizedAccessException.class, () -> polling.createDevice(t, snmp("anon", "192.0.2.22", cred)));

        login(update, grant(tenantA, PlatformPermissions.CREDENTIAL_USE,
                ResourceScope.named(ResourceType.CREDENTIAL, List.of(cred))));
        assertTrue(polling.setEnabled(t, device.entityId(), true).enabled());
    }

    @Test
    void deliveryFollowsSensorScopeAndSurvivesOneUnreadableCredential() {
        UUID t = tenantA.tenantId();
        UUID good = community("good");
        UUID bad = community("bad");
        PollDeviceSummary a = polling.createDevice(t, snmp("a", "192.0.2.30", good));
        polling.createDevice(t, snmp("b", "192.0.2.31", bad));
        pg.jdbc().update("UPDATE platform.credential_profile SET key_id = 'other' WHERE profile_id = ?", bad);
        assertEquals(3, polling.forSensor(t, "sensor-net-1").size(), "only the unreadable SNMP assignment is skipped");

        pg.jdbc().update("DELETE FROM platform.sensor_allowed_entity WHERE entity_id = ?", a.entityId());
        assertTrue(polling.forSensor(t, "sensor-net-1").stream().noneMatch(x -> x.entityId().equals(a.entityId())));

        pg.jdbc().update("UPDATE platform.sensor SET status = 'REVOKED' WHERE sensor_id = 'sensor-net-1'");
        assertFalse(polling.setEnabled(t, a.entityId(), false).enabled());

        pg.jdbc().update("UPDATE platform.sensor SET role = 'INFRASTRUCTURE' WHERE sensor_id = 'sensor-net-2'");
        assertThrows(DomainException.class, () -> polling.createDevice(t, new UpsertPollDeviceCommand(
                "c", null, "192.0.2.32", null, "sensor-net-2", "ICMP", null, null, null, null, null)));
        for (String target : List.of("127.0.0.1", "169.254.169.254", "0.0.0.0", "224.0.0.1", "::1", "fe80::1")) {
            assertThrows(DomainException.class, () -> polling.createDevice(t, snmp("d", target, good)), target);
        }
        assertThrows(DomainException.class, () -> credentials.create(t, "short", "SNMP_V3", "V3_AUTH_PRIV",
                "u", "SHA256", "AES128", "short", V3_PRIV_MARKER));
    }

    @Test
    void oneSensorTakesFiveHundredDevicesWithCompanionPing() throws Exception {
        UUID t = tenantA.tenantId();
        UUID cred = community("fleet");
        for (int i = 0; i < 500; i++) {
            polling.createDevice(t, snmp("dev-" + i, "10.1." + (i / 250) + "." + (i % 250 + 1), cred));
        }
        assertEquals("RESOURCE_CONFLICT", assertThrows(DomainException.class,
                () -> polling.createDevice(t, snmp("one-too-many", "10.2.0.1", cred))).getCode());
        byte[] body = sensorMvc.perform(get("/api/v1/sensor/control/poll-assignments")
                        .requestAttr("jakarta.servlet.request.X509Certificate", fakeCert("sensor-net-1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignments.length()").value(1000))
                .andReturn().getResponse().getContentAsByteArray();
        assertTrue(body.length < 2 * 1024 * 1024, "response size " + body.length);
    }

    private UUID community(String name) {
        return credentials.create(tenantA.tenantId(), name, "SNMP_V2C", null, null, null, null,
                COMMUNITY_MARKER, null).profileId();
    }

    private static UpsertPollDeviceCommand snmp(String name, String address, UUID cred) {
        return new UpsertPollDeviceCommand(name, null, address, null, "sensor-net-1", "SNMP", null, null, cred, null, null);
    }

    private static UpsertPollDeviceCommand edit(String address, String sensor, Integer port, UUID cred) {
        return new UpsertPollDeviceCommand(null, null, address, null, sensor, null, port, null, cred, null, null);
    }

    private static PermissionGrant grant(Tenant tenant, Permission permission, ResourceScope scope) {
        return new PermissionGrant(tenant.tenantId(), permission, scope);
    }

    private void login(PermissionGrant... grants) {
        UUID subject = UUID.randomUUID();
        PrincipalContext principal = new PrincipalContext(subject.toString(), AuthenticationState.AUTHENTICATED,
                Set.of(tenantA.tenantId(), tenantB.tenantId()), List.of(grants));
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(
                ResolvedAuthenticatedIdentity.current(
                        new PlatformSubject(subject),
                        new AuthenticatedExternalIdentity(IdentityProviderType.OIDC,
                                new ProviderInstanceId("platform-oidc"), new ExternalSubject("user-1"),
                                java.time.Instant.parse("2026-01-01T00:00:00Z"),
                                AuthenticationAssurance.withoutVerifiedMfa(),
                                java.time.Instant.parse("2099-01-01T00:00:00Z")),
                        java.time.Instant.parse("2026-06-01T00:00:00Z")),
                principal));
    }

    private void insertSensor(UUID tenantId, String sensorId) {
        pg.jdbc().update("""
                INSERT INTO platform.sensor
                    (sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at)
                VALUES (?, ?, 'NETWORK', 'ACTIVE', FALSE, NOW(), NOW())
                """, sensorId, tenantId);
    }

    private static X509Certificate[] fakeCert(String cn) {
        X509Certificate cert = mock(X509Certificate.class);
        org.mockito.Mockito.when(cert.getSubjectX500Principal())
                .thenReturn(new javax.security.auth.x500.X500Principal("CN=" + cn));
        return new X509Certificate[]{cert};
    }
}
