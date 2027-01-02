package com.platform.core.domain.hypervisor;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityGroupService;
import com.platform.core.domain.inventory.EntityManagementEndpointService;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.inventory.ManagementEndpointAddressType;
import com.platform.core.domain.inventory.TagService;
import com.platform.core.domain.ncm.NcmService;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.domain.hypervisor.HypervisorService.Item;
import com.platform.core.domain.hypervisor.HypervisorService.Result;
import com.platform.core.domain.hypervisor.HypervisorService.Settings;
import com.platform.core.domain.hypervisor.HypervisorService.Task;
import com.platform.core.domain.tenant.Tenant;
import com.platform.core.domain.tenant.TenantMode;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.tenant.TenantStatus;
import com.platform.core.ingestion.KafkaTelemetryProducer;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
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
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@Tag("postgres")
class HypervisorIntegrationTest {

    private static final String FINGERPRINT = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String OTHER_FINGERPRINT = "SHA256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";

    @TempDir
    Path dir;

    private PostgresTestSupport pg;
    private KafkaTelemetryProducer telemetry;
    private HypervisorService hypervisors;
    private NcmService ncm;
    private EntityManagementEndpointService endpoints;
    private Tenant tenant;
    private Entity server;
    private UUID profile;
    private SensorScope scope;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        NamedParameterJdbcTemplate named = pg.namedJdbc();
        TenantService tenants = new TenantService(new TenantRepository(named));
        EntityRepository entityRepo = new EntityRepository(named);
        EntityService entities = new EntityService(entityRepo, new EntityIdentifierRepository(named),
                new EntityAttributeRepository(named), new MembershipRepository(named), new SiteRepository(named),
                new EntityGroupService(new EntityGroupRepository(named), tenants),
                new TagService(new TagRepository(named), tenants), tenants);
        endpoints = new EntityManagementEndpointService(
                entityRepo, new EntityManagementEndpointRepository(named), mock(SecurityAuditEmitter.class));
        Path key = dir.resolve("key");
        Files.write(key, "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        SecretSealer sealer = new SecretSealer(key.toString());
        NcmRepository credentials = new NcmRepository(named);
        ncm = new NcmService(credentials, entityRepo, sealer, mock(SecurityAuditEmitter.class));
        telemetry = mock(KafkaTelemetryProducer.class);
        hypervisors = new HypervisorService(named, credentials, endpoints, sealer, telemetry,
                mock(SecurityAuditEmitter.class));

        tenant = tenants.create("HYPER", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
        server = entities.create(tenant.tenantId(), "SERVER", "app-1", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, "tester", List.of());
        endpoints.createManual(tenant.tenantId(), server.entityId(), ManagementEndpointAddressType.IPV4,
                "192.0.2.10", true);
        pg.jdbc().update("""
                INSERT INTO platform.sensor
                    (sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at)
                VALUES ('sensor-a', ?, 'NETWORK', 'ACTIVE', FALSE, NOW(), NOW())
                """, tenant.tenantId());
        profile = ncm.createProfile(tenant.tenantId(), "linux-ssh", "monitor", "PASSWORD", "pw-MARKER-1")
                .profileId();
        scope = new SensorScope("sensor-a", tenant.tenantId(), null, Set.of(server.entityId()), false);
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    private void configure(String policy, String fingerprint) {
        hypervisors.configure(tenant.tenantId(), server.entityId(),
                new Settings("VMWARE", null, profile, "sensor-a", null, policy, fingerprint, null), "tester");
    }

    private Task claim() {
        pg.jdbc().update("UPDATE platform.hypervisor_source SET next_run_at = NOW(), lease_until = NULL, "
                + "consecutive_failures = 0, last_error_code = NULL");
        return hypervisors.claim(scope).orElseThrow();
    }

    private static Item vm(String ref, String name, String state, Double cpu) {
        return new Item("VM", ref, name, "host-1", state, cpu, null, null, null);
    }

    @Test
    void certificateIsRecordedBeforeAnyCredentialAndReadingsAreStored() {
        configure("ACCEPT_NEW", null);
        Task first = claim();
        assertEquals(443, first.port());
        assertEquals(0, first.secret().length, "no credential before the certificate is recorded");

        hypervisors.submit(scope, new Result(first.leaseId(), server.entityId(), null, FINGERPRINT, List.of()));
        Task second = hypervisors.claim(scope).orElseThrow();
        assertArrayEquals("pw-MARKER-1".getBytes(StandardCharsets.UTF_8), second.secret());
        assertEquals(FINGERPRINT, second.tlsSha256());

        hypervisors.submit(scope, new Result(second.leaseId(), server.entityId(), null, FINGERPRINT, List.of(
                new Item("HOST", "host-1", "esx-1", null, "CONNECTED", 25.0, 50.0, null, null),
                vm("vm-1", "web", "ON", 10.0),
                vm("vm-2", "web", "OFF", null),
                new Item("DATASTORE", "ds-1", "store", null, "ACCESSIBLE", null, null, 100L, 40L))));

        assertEquals(4, hypervisors.objects(tenant.tenantId(), server.entityId()).size());
        ArgumentCaptor<TelemetryObservationBatch> published = ArgumentCaptor.forClass(TelemetryObservationBatch.class);
        verify(telemetry).publishBatchTransactionally(published.capture());
        List<String> readings = published.getValue().numericObservations().stream()
                .map(o -> o.metricId() + " " + o.labels().get("instance") + " " + o.value()).toList();
        assertTrue(readings.contains("hypervisor.host.cpu.utilization esx-1 25.0"), readings.toString());
        assertTrue(readings.contains("hypervisor.vm.state web 1.0"), readings.toString());
        assertTrue(readings.contains("hypervisor.vm.state web (vm-2) 0.0"), readings.toString());
        assertTrue(readings.contains("hypervisor.datastore.utilization store 40.0"), readings.toString());

        // The next read replaces the inventory.
        Task third = claim();
        hypervisors.submit(scope, new Result(third.leaseId(), server.entityId(), null, FINGERPRINT,
                List.of(vm("vm-1", "web", "ON", 11.0))));
        assertEquals(1, hypervisors.objects(tenant.tenantId(), server.entityId()).size());
    }

    @Test
    void failuresKeepTheInventoryAndBadResultsAreRefused() {
        configure("STRICT", FINGERPRINT);
        Task task = claim();
        hypervisors.submit(scope, new Result(task.leaseId(), server.entityId(), null, FINGERPRINT,
                List.of(vm("vm-1", "web", "ON", 10.0))));
        Task failed = claim();
        hypervisors.submit(scope, new Result(failed.leaseId(), server.entityId(), "HYPER_AUTH_FAILED", null, List.of()));
        assertEquals(1, hypervisors.objects(tenant.tenantId(), server.entityId()).size());
        assertEquals("HYPER_AUTH_FAILED", hypervisors.list(tenant.tenantId()).get(0).lastErrorCode());

        Task bad = claim();
        assertThrows(DomainException.class, () -> hypervisors.submit(scope, new Result(bad.leaseId(),
                server.entityId(), null, FINGERPRINT, List.of(vm("vm-1", "web", "ON", 101.0)))));
        assertThrows(DomainException.class, () -> hypervisors.submit(scope, new Result(bad.leaseId(),
                server.entityId(), null, FINGERPRINT,
                List.of(vm("vm-1", "a", "ON", 1.0), vm("vm-1", "b", "ON", 1.0)))));
        assertThrows(DomainException.class, () -> hypervisors.submit(scope, new Result(UUID.randomUUID(),
                server.entityId(), null, FINGERPRINT, List.of(vm("vm-1", "web", "ON", 1.0)))));
    }

    @Test
    void changedAddressGetsNoCredential() {
        configure("STRICT", FINGERPRINT);
        pg.jdbc().update("UPDATE platform.hypervisor_source SET address = '192.0.2.99', next_run_at = NOW()");
        assertTrue(hypervisors.claim(scope).isEmpty());
        assertEquals("HYPER_ADDRESS_CHANGED", hypervisors.list(tenant.tenantId()).get(0).lastErrorCode());
        verify(telemetry, never()).publishBatchTransactionally(any());
    }

    @Test
    void eachPlatformHasItsPortAndCredentialType() {
        UUID key = ncm.createProfile(tenant.tenantId(), "ssh-key", "monitor", "PRIVATE_KEY",
                "-----BEGIN OPENSSH PRIVATE KEY-----\nKEY-MARKER\n-----END OPENSSH PRIVATE KEY-----\n").profileId();
        for (String kind : List.of("VMWARE", "PROXMOX")) {
            assertThrows(DomainException.class, () -> hypervisors.configure(tenant.tenantId(), server.entityId(),
                    new Settings(kind, null, key, "sensor-a", null, "ACCEPT_NEW", null, null), "tester"));
        }
        assertEquals(8006, hypervisors.configure(tenant.tenantId(), server.entityId(),
                new Settings("PROXMOX", null, profile, "sensor-a", null, "ACCEPT_NEW", null, null), "tester").port());
        assertEquals(22, hypervisors.configure(tenant.tenantId(), server.entityId(),
                new Settings("KVM", null, key, "sensor-a", null, "STRICT", FINGERPRINT, null), "tester").port());
        Task task = claim();
        assertEquals("PRIVATE_KEY", task.authKind());
        assertEquals("KVM", task.kind());
    }

    @Test
    void settingsAreValidated() {
        assertThrows(DomainException.class, () -> configure("STRICT", null));
        assertThrows(DomainException.class, () -> hypervisors.configure(tenant.tenantId(), server.entityId(),
                new Settings("OTHER", null, profile, "sensor-a", null, "ACCEPT_NEW", null, null), "tester"));
    }
}
