package com.platform.core.domain.sshmonitor;

import com.platform.core.domain.alert.ThresholdAlertService;
import com.platform.core.persistence.ThresholdAlertRepository;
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
import com.platform.core.domain.sshmonitor.SshMonitorService.Measurement;
import com.platform.core.domain.sshmonitor.SshMonitorService.Result;
import com.platform.core.domain.sshmonitor.SshMonitorService.Settings;
import com.platform.core.domain.sshmonitor.SshMonitorService.Task;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@Tag("postgres")
class SshMonitorIntegrationTest {

    private static final String FINGERPRINT = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String OTHER_FINGERPRINT = "SHA256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";

    @TempDir
    Path dir;

    private PostgresTestSupport pg;
    private KafkaTelemetryProducer telemetry;
    private SshMonitorService monitors;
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
        monitors = new SshMonitorService(named, credentials, endpoints, sealer, telemetry,
                mock(SecurityAuditEmitter.class));

        tenant = tenants.create("SSHMON", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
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

    private void configure(String policy, String fingerprint, List<String> services) {
        monitors.configure(tenant.tenantId(), server.entityId(),
                new Settings(null, profile, "sensor-a", null, policy, fingerprint, services, null), "tester");
    }

    private Task claimAgain() {
        pg.jdbc().update("UPDATE platform.ssh_monitor_device SET next_run_at = NOW() - INTERVAL '1 second'");
        return monitors.claim(scope).orElseThrow();
    }

    @Test
    void aServerThatCannotBeConnectedToAlertsAfterTwoTriesAndClearsWhenItAnswers() {
        monitors.setThresholdAlerts(new ThresholdAlertService(new ThresholdAlertRepository(pg.namedJdbc())));
        configure("ACCEPT_NEW", null, List.of("ssh"));
        report("SSHMON_CONNECT_FAILED");
        assertEquals(0, openAlerts());
        report("SSHMON_CONNECT_FAILED");
        assertEquals(1, openAlerts());
        report("SSHMON_AUTH_FAILED");
        assertEquals(0, openAlerts(), "a refused login is an answer");
    }

    private void report(String error) {
        Task task = claimAgain();
        monitors.submit(scope, new Result(task.leaseId(), server.entityId(), error, null, null));
    }

    @Test
    void unwatchingAStoppedServiceClosesItsAlertAndKeepsTheOthers() {
        monitors.setThresholdAlerts(new ThresholdAlertService(new ThresholdAlertRepository(pg.namedJdbc())));
        configure("ACCEPT_NEW", FINGERPRINT, List.of("cron", "nginx"));
        for (int i = 0; i < 2; i++) {
            Task task = claimAgain();
            monitors.submit(scope, new Result(task.leaseId(), server.entityId(), null, FINGERPRINT, List.of(
                    new Measurement("system.service.state", "cron", 0.0, null),
                    new Measurement("system.service.state", "nginx", 0.0, null))));
        }
        assertEquals(2, openAlerts());
        configure("ACCEPT_NEW", FINGERPRINT, List.of("nginx"));
        assertEquals(1, openAlerts());
        monitors.configure(tenant.tenantId(), server.entityId(), new Settings(null, profile, "sensor-a", null,
                "ACCEPT_NEW", FINGERPRINT, List.of("nginx"), false), "tester");
        assertEquals(0, openAlerts());
    }

    private int openAlerts() {
        return pg.jdbc().queryForObject("SELECT COUNT(*) FROM platform.alert_current "
                + "WHERE lifecycle_state <> 'CLOSED'", Integer.class);
    }

    @Test
    void assignedSensorGetsTheCredentialOnceAndMeasurementsArePublished() {
        configure("ACCEPT_NEW", null, List.of("ssh"));
        assertEquals(1, pg.jdbc().queryForObject("SELECT COUNT(*) FROM platform.sensor_allowed_entity "
                + "WHERE sensor_id = 'sensor-a' AND entity_id = ?", Integer.class, server.entityId()),
                "assignment puts the server in the Sensor's scope");
        Task probe = monitors.claim(scope).orElseThrow();
        assertEquals(0, probe.secret().length, "no credential before a host key is recorded");
        monitors.submit(scope, new Result(probe.leaseId(), server.entityId(), null, FINGERPRINT, null));
        verify(telemetry, never()).publishBatchTransactionally(any());

        Task task = monitors.claim(scope).orElseThrow();
        assertEquals("192.0.2.10", task.address());
        assertEquals(22, task.port());
        assertArrayEquals("pw-MARKER-1".getBytes(StandardCharsets.UTF_8), task.secret());
        assertTrue(monitors.claim(scope).isEmpty(), "a leased server is not handed out twice");
        SensorScope other = new SensorScope("sensor-b", tenant.tenantId(), null, Set.of(), true);
        assertTrue(monitors.claim(other).isEmpty());

        Result result = new Result(task.leaseId(), server.entityId(), null, FINGERPRINT, List.of(
                new Measurement("system.cpu.utilization", null, 12.5, null),
                new Measurement("system.service.state", "ssh", 1.0, null),
                new Measurement("system.network.rx.bytes", "eth0", null, "18446744073709551615")));
        assertThrows(DomainException.class, () -> monitors.submit(other, result));
        monitors.submit(scope, result);

        ArgumentCaptor<TelemetryObservationBatch> batch = ArgumentCaptor.forClass(TelemetryObservationBatch.class);
        verify(telemetry).publishBatchTransactionally(batch.capture());
        assertEquals(2, batch.getValue().numericObservations().size());
        assertEquals("ssh", batch.getValue().numericObservations().get(1).labels().get("service"));
        assertEquals(tenant.tenantId().toString(), batch.getValue().numericObservations().get(0).tenantId());
        assertEquals("18446744073709551615", batch.getValue().counterObservations().get(0).counterValue());
        var monitor = monitors.list(tenant.tenantId()).get(0);
        assertEquals("OK", monitor.lastStatus());
        assertEquals(FINGERPRINT, monitor.hostKeySha256(), "the first key seen is pinned");
        assertThrows(DomainException.class, () -> monitors.submit(scope, result), "the lease is spent");

        Task again = claimAgain();
        assertEquals(FINGERPRINT, again.hostKeySha256());
        monitors.submit(scope, new Result(again.leaseId(), server.entityId(), "SSHMON_HOST_KEY_MISMATCH",
                OTHER_FINGERPRINT, null));
        monitor = monitors.list(tenant.tenantId()).get(0);
        assertEquals("FAILED", monitor.lastStatus());
        assertEquals("SSHMON_HOST_KEY_MISMATCH", monitor.lastErrorCode());
        assertEquals(FINGERPRINT, monitor.hostKeySha256());
    }

    @Test
    void refusesUnsafeSettingsAndMeasurements() {
        assertThrows(DomainException.class, () -> configure("STRICT", null, List.of()));
        assertThrows(DomainException.class, () -> configure("ACCEPT_NEW", null, List.of("a'; reboot")));
        assertThrows(DomainException.class, () -> monitors.configure(tenant.tenantId(), server.entityId(),
                new Settings(null, UUID.randomUUID(), "sensor-a", null, "ACCEPT_NEW", null, null, null), "t"));
        configure("ACCEPT_NEW", FINGERPRINT, null);
        Task task = monitors.claim(scope).orElseThrow();
        for (Measurement bad : List.of(
                new Measurement("system.uptime", null, 1.0, null),
                new Measurement("system.cpu.utilization", null, 101.0, null),
                new Measurement("system.filesystem.utilization", null, 5.0, null),
                new Measurement("system.network.rx.bytes", "eth0", null, "18446744073709551616"))) {
            assertThrows(DomainException.class, () -> monitors.submit(scope,
                    new Result(task.leaseId(), server.entityId(), null, null, List.of(bad))), bad.metric());
        }
    }

    @Test
    void aChangedAddressGetsNoCredentialUntilTheMonitorIsConfiguredAgain() {
        configure("ACCEPT_NEW", FINGERPRINT, null);
        Task task = monitors.claim(scope).orElseThrow();
        endpoints.createManual(tenant.tenantId(), server.entityId(), ManagementEndpointAddressType.IPV4,
                "192.0.2.99", true);
        monitors.submit(scope, new Result(task.leaseId(), server.entityId(), null, FINGERPRINT, List.of(
                new Measurement("system.cpu.utilization", null, 1.0, null))));
        verify(telemetry, never()).publishBatchTransactionally(any());
        pg.jdbc().update("UPDATE platform.ssh_monitor_device SET next_run_at = NOW() - INTERVAL '1 second'");
        assertTrue(monitors.claim(scope).isEmpty());
        assertEquals("SSHMON_ADDRESS_CHANGED", monitors.list(tenant.tenantId()).get(0).lastErrorCode());

        configure("ACCEPT_NEW", null, null);
        assertNull(monitors.list(tenant.tenantId()).get(0).hostKeySha256(), "a new address forgets the key");
        assertEquals(0, monitors.claim(scope).orElseThrow().secret().length);
    }

    @Test
    void reconfiguringTheSameEndpointKeepsTheRecordedKey() {
        configure("ACCEPT_NEW", FINGERPRINT, null);
        configure("ACCEPT_NEW", null, List.of("ssh"));
        assertEquals(FINGERPRINT, monitors.list(tenant.tenantId()).get(0).hostKeySha256());
    }

    @Test
    void failedLoginsBackOff() {
        configure("ACCEPT_NEW", FINGERPRINT, null);
        for (int expectedMinutes : new int[] {15, 30, 60, 60}) {
            Task task = claimAgain();
            monitors.submit(scope, new Result(task.leaseId(), server.entityId(), "SSHMON_AUTH_FAILED",
                    FINGERPRINT, null));
            assertTrue(monitors.claim(scope).isEmpty());
            assertEquals(expectedMinutes, pg.jdbc().queryForObject("SELECT ROUND(EXTRACT(EPOCH FROM "
                    + "next_run_at - last_run_at) / 60) FROM platform.ssh_monitor_device", Integer.class));
        }
    }

    @Test
    void disabledServerIsNotHandedOut() {
        monitors.configure(tenant.tenantId(), server.entityId(),
                new Settings(null, profile, "sensor-a", null, "ACCEPT_NEW", null, null, false), "tester");
        assertTrue(monitors.claim(scope).isEmpty());
    }
}
