package com.platform.core.sensorcontrol.pollgrant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.domain.DomainException;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.*;
import com.platform.core.security.identity.*;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class LabPollAssignmentIntegrationTest {
    private PostgresTestSupport pg;
    private LabPollAssignmentService service;
    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID tenant = UUID.randomUUID();
    private final UUID otherTenant = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final UUID endpoint = UUID.randomUUID();
    private final String sensor = "poll-" + UUID.randomUUID();
    private final String secondSensor = "poll2-" + UUID.randomUUID();
    private final String foreignSensor = "poll-foreign-" + UUID.randomUUID();

    @BeforeEach
    void start() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        service = new LabPollAssignmentService(pg.namedJdbc(),
                new DataSourceTransactionManager(pg.dataSource()),
                new SensorControlRepository(pg.namedJdbc()),
                new EntityManagementEndpointRepository(pg.namedJdbc()),
                new SecurityAuditEmitter(),
                new MockEnvironment().withProperty("PLATFORM_ENV", "poc-lab"));
        for (UUID id : List.of(tenant, otherTenant)) {
            pg.jdbc().update("""
                    INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                    VALUES (?, ?, 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                    """, id, "poll-fixture-" + id);
        }
        for (String id : List.of(sensor, secondSensor, foreignSensor)) {
            pg.jdbc().update("""
                    INSERT INTO platform.sensor (sensor_id, tenant_id, role, status,
                        allow_all_tenant_entities, created_at, updated_at)
                    VALUES (?, ?, 'NETWORK', 'ACTIVE', FALSE, NOW(), NOW())
                    """, id, id.equals(foreignSensor) ? otherTenant : tenant);
        }
        pg.jdbc().update("""
                INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name,
                    lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at)
                VALUES (?, ?, 'NETWORK_DEVICE', 'poll-fixture', 'ACTIVE', NOW(), NOW(), 'fixture', NOW(), NOW())
                """, entity, tenant);
        pg.jdbc().update("""
                INSERT INTO platform.entity_management_endpoint (endpoint_id, tenant_id, entity_id,
                    address_type, address, state, source, is_primary, created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, 'IPV6', '2001:db8::aa', 'ACTIVE', 'MANUAL', TRUE, 'fixture', NOW(), 'fixture', NOW())
                """, endpoint, tenant, entity);
        login(true);
    }

    @AfterEach
    void stop() {
        SecurityContextHolder.clearContext();
        if (pg != null) {
            try {
                pg.jdbc().update("DELETE FROM platform.sensor_poll_grant WHERE tenant_id IN (?, ?)", tenant, otherTenant);
                pg.jdbc().update("DELETE FROM platform.sensor_allowed_entity WHERE tenant_id IN (?, ?)", tenant, otherTenant);
                pg.jdbc().update("DELETE FROM platform.entity_management_endpoint WHERE tenant_id IN (?, ?)", tenant, otherTenant);
                pg.jdbc().update("DELETE FROM platform.entity WHERE tenant_id IN (?, ?)", tenant, otherTenant);
                pg.jdbc().update("DELETE FROM platform.sensor WHERE tenant_id IN (?, ?)", tenant, otherTenant);
                pg.jdbc().update("DELETE FROM platform.tenant WHERE tenant_id IN (?, ?)", tenant, otherTenant);
            } finally {
                pg.stop();
            }
        }
    }

    @Test
    void publishesReplacesAndRevokesOnlyTheSelectedEntity() {
        var first = service.publish(tenant, entity, request(sensor, 1161));
        assertEquals(1161, first.port());
        assertEquals("2001:db8::aa", first.address());
        assertEquals(first.grantId(), service.publish(tenant, entity, request(sensor, 1161)).grantId());
        assertEquals(List.of(first), service.forSensor(tenant, sensor));
        assertTrue(service.forSensor(tenant, secondSensor).isEmpty());
        assertTrue(service.forSensor(otherTenant, sensor).isEmpty());
        assertEquals(List.of(entity), pg.jdbc().queryForList(
                "SELECT entity_id FROM platform.sensor_allowed_entity WHERE tenant_id = ? AND sensor_id = ?",
                UUID.class, tenant, sensor));
        assertEquals(Boolean.FALSE, pg.jdbc().queryForObject(
                "SELECT allow_all_tenant_entities FROM platform.sensor WHERE sensor_id = ?",
                Boolean.class, sensor));

        var moved = service.publish(tenant, entity, request(secondSensor, 161));
        assertTrue(moved.assignmentVersion() > first.assignmentVersion());
        assertTrue(service.forSensor(tenant, sensor).isEmpty());
        assertEquals(List.of(moved), service.list(tenant, entity));
        assertEquals("SUPERSEDED", status(first.grantId()));

        service.revoke(tenant, entity);
        service.revoke(tenant, entity);
        assertEquals("REVOKED", status(moved.grantId()));
        assertTrue(service.forSensor(tenant, secondSensor).isEmpty());
    }

    @Test
    void rejectsUnauthorizedCrossTenantAndInactiveTargetsWithoutGrantingScope() {
        login(false);
        assertThrows(UnauthorizedAccessException.class,
                () -> service.publish(tenant, entity, request(sensor, 161)));
        SecurityContextHolder.clearContext();
        assertThrows(UnauthorizedAccessException.class,
                () -> service.publish(tenant, entity, request(sensor, 161)));
        login(true);

        assertEquals("SENSOR_NOT_FOUND", assertThrows(DomainException.class,
                () -> service.publish(tenant, entity, request(foreignSensor, 161))).getCode());
        assertThrows(UnauthorizedAccessException.class,
                () -> service.publish(otherTenant, entity, request(foreignSensor, 161)));

        pg.jdbc().update("UPDATE platform.entity SET lifecycle_state = 'DISCOVERED' WHERE entity_id = ?", entity);
        assertThrows(DomainException.class, () -> service.publish(tenant, entity, request(sensor, 161)));
        pg.jdbc().update("UPDATE platform.entity SET lifecycle_state = 'ACTIVE' WHERE entity_id = ?", entity);

        pg.jdbc().update("UPDATE platform.entity_management_endpoint SET state = 'INACTIVE', is_primary = FALSE WHERE endpoint_id = ?", endpoint);
        assertThrows(DomainException.class, () -> service.publish(tenant, entity, request(sensor, 161)));
        pg.jdbc().update("UPDATE platform.entity_management_endpoint SET state = 'ACTIVE' WHERE endpoint_id = ?", endpoint);

        pg.jdbc().update("UPDATE platform.sensor SET status = 'DISABLED' WHERE sensor_id = ?", sensor);
        assertThrows(DomainException.class, () -> service.publish(tenant, entity, request(sensor, 161)));
        pg.jdbc().update("UPDATE platform.sensor SET status = 'ACTIVE', role = 'INFRASTRUCTURE' WHERE sensor_id = ?", sensor);
        assertThrows(DomainException.class, () -> service.publish(tenant, entity, request(sensor, 161)));

        assertEquals(0, pg.jdbc().queryForObject(
                "SELECT count(*) FROM platform.sensor_poll_grant WHERE tenant_id = ?", Integer.class, tenant));
        assertEquals(0, pg.jdbc().queryForObject(
                "SELECT count(*) FROM platform.sensor_allowed_entity WHERE tenant_id = ?", Integer.class, tenant));
    }

    @Test
    void deliveryOmitsInactiveChangedAndUnscopedTargets() {
        var first = service.publish(tenant, entity, request(sensor, 161));
        pg.jdbc().update("UPDATE platform.entity SET lifecycle_state = 'QUIESCED' WHERE entity_id = ?", entity);
        assertTrue(service.forSensor(tenant, sensor).isEmpty());
        pg.jdbc().update("UPDATE platform.entity SET lifecycle_state = 'ACTIVE' WHERE entity_id = ?", entity);

        pg.jdbc().update("UPDATE platform.entity_management_endpoint SET address = '2001:db8::bb' WHERE endpoint_id = ?", endpoint);
        assertTrue(service.forSensor(tenant, sensor).isEmpty());
        var replacement = service.publish(tenant, entity, request(sensor, 161));
        assertNotEquals(first.grantId(), replacement.grantId());
        assertEquals("2001:db8::bb", replacement.address());

        pg.jdbc().update("DELETE FROM platform.sensor_allowed_entity WHERE tenant_id = ?", tenant);
        assertTrue(service.forSensor(tenant, sensor).isEmpty());
    }

    @Test
    void reassignmentAndRevocationFenceTelemetryAfterOneDrainWindow() {
        var first = service.publish(tenant, entity, request(sensor, 1161));
        assertDoesNotThrow(() -> drain(sensor, tenant, Instant.now(), "15"));

        var moved = service.publish(tenant, entity, request(secondSensor, 1161));
        Instant movedAt = revokedAt(first.grantId());
        assertDoesNotThrow(() -> drain(sensor, tenant, movedAt.plusSeconds(15 * 60 - 1), "15"));
        assertFenced(() -> drain(sensor, tenant, movedAt.plusSeconds(15 * 60), "15"));
        assertDoesNotThrow(() -> drain(secondSensor, tenant, movedAt.plusSeconds(3600), "15"));
        assertDoesNotThrow(() -> drain(sensor, otherTenant, movedAt.plusSeconds(3600), "15"));

        service.revoke(tenant, entity);
        Instant revoked = revokedAt(moved.grantId());
        service.revoke(tenant, entity);
        assertEquals(revoked, revokedAt(moved.grantId()));
        assertDoesNotThrow(() -> drain(secondSensor, tenant, revoked.plusSeconds(59 * 60), "60"));
        assertFenced(() -> drain(secondSensor, tenant, revoked.plusSeconds(60 * 60), "60"));
        assertFenced(() -> drain(secondSensor, tenant, revoked.plusSeconds(15 * 60), "15"));

        var restored = service.publish(tenant, entity, request(sensor, 1161));
        assertDoesNotThrow(() -> drain(sensor, tenant, Instant.now(), "15"));
        Instant expired = Instant.parse(restored.windowEnd());
        assertDoesNotThrow(() -> drain(sensor, tenant, expired.plusSeconds(30), "1"));
        assertFenced(() -> drain(sensor, tenant, expired.plusSeconds(60), "1"));
    }

    @Test
    void publishesListsAndRevokesIcmpAssignmentAndRejectsFqdn() {
        var fqdnEndpoint = UUID.randomUUID();
        pg.jdbc().update("""
                INSERT INTO platform.entity_management_endpoint (endpoint_id, tenant_id, entity_id,
                    address_type, address, state, source, is_primary, created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, 'FQDN', 'icmp-host.poc.invalid', 'ACTIVE', 'MANUAL', FALSE, 'fixture', NOW(), 'fixture', NOW())
                """, fqdnEndpoint, tenant, entity);
        var fqdnReq = mapper.createObjectNode().put("sensorId", sensor)
                .put("endpointId", fqdnEndpoint.toString()).put("protocol", "ICMP");
        assertThrows(DomainException.class, () -> service.publish(tenant, entity, fqdnReq));

        var icmpReq = mapper.createObjectNode().put("sensorId", sensor)
                .put("endpointId", endpoint.toString()).put("protocol", "ICMP");
        var created = service.publish(tenant, entity, icmpReq);
        assertEquals("ICMP", created.protocol());
        assertEquals("IPV6", created.addressType());
        assertEquals("2001:db8::aa", created.address());
        assertEquals(0, created.port());
        assertTrue(created.oids().isEmpty());

        // Idempotent publish returns the same grant.
        assertEquals(created.grantId(), service.publish(tenant, entity, icmpReq).grantId());

        var listed = service.forSensor(tenant, sensor);
        assertEquals(1, listed.size());
        assertEquals("ICMP", listed.get(0).protocol());
        assertTrue(listed.get(0).oids().isEmpty());
        assertEquals(0, listed.get(0).port());

        service.revoke(tenant, entity);
        assertEquals("REVOKED", status(created.grantId()));
        assertTrue(service.forSensor(tenant, sensor).isEmpty());
    }

    @Test
    void rejectsUnusableIcmpTargetAddresses() {
        login(true);
        List<Map.Entry<String, String>> unusable = List.of(
                Map.entry("IPV4", "224.0.0.1"),
                Map.entry("IPV4", "169.254.1.1"),
                Map.entry("IPV4", "0.0.0.0"),
                Map.entry("IPV4", "127.0.0.1"),
                Map.entry("IPV6", "ff02::1"),
                Map.entry("IPV6", "fe80::1"),
                Map.entry("IPV6", "::"),
                Map.entry("IPV6", "::1"));
        for (Map.Entry<String, String> target : unusable) {
            UUID badEndpoint = UUID.randomUUID();
            pg.jdbc().update("""
                    INSERT INTO platform.entity_management_endpoint (
                        endpoint_id, tenant_id, entity_id,
                        address_type, address, state, source, is_primary, created_by, created_at, updated_by, updated_at)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', 'MANUAL', FALSE, 'fixture', NOW(), 'fixture', NOW())
                    """, badEndpoint, tenant, entity, target.getKey(), target.getValue());
            var req = mapper.createObjectNode().put("sensorId", sensor)
                    .put("endpointId", badEndpoint.toString()).put("protocol", "ICMP");
            var err = assertThrows(DomainException.class, () -> service.publish(tenant, entity, req),
                    "expected rejection for " + target.getKey() + " " + target.getValue());
            assertEquals("VALIDATION_FAILED", err.getCode());
        }
    }

    private void drain(String sensorId, UUID tenantId, Instant now, String minutes) {
        var fence = new LabPollDrainFence(pg.namedJdbc(), minutes,
                java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
        var scope = new com.platform.core.ingestion.authority.SensorScope(
                sensorId, tenantId, null, Set.of(entity), false);
        var numeric = new com.platform.core.ingestion.dto.CanonicalObservation(
                tenantId.toString(), entity.toString(), ".1.3.6.1.2.1.2.2.1.8.1",
                sensorId, now, 1, 1, 0, "seq", "snmp");
        fence.check(scope, com.platform.core.ingestion.dto.TelemetryObservationBatch.ofNumeric(List.of(numeric)));
        var counter = new com.platform.core.ingestion.dto.CanonicalCounterObservation(
                tenantId.toString(), entity.toString(), ".1.3.6.1.2.1.31.1.1.1.6.1",
                sensorId, now, java.math.BigInteger.ONE, 1, 0, "seq-counter", "snmp");
        fence.check(scope, new com.platform.core.ingestion.dto.TelemetryObservationBatch(
                List.of(), List.of(counter)));
    }

    private static void assertFenced(org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(com.platform.core.ingestion.IngestionException.class, action);
        assertEquals("ERR_SENSOR_POLL_DRAIN_EXPIRED", error.getCode());
        assertEquals(403, error.getStatus().value());
    }

    private Instant revokedAt(UUID grant) {
        return pg.jdbc().queryForObject(
                "SELECT revoked_at FROM platform.sensor_poll_grant WHERE grant_id = ?",
                java.time.OffsetDateTime.class, grant).toInstant();
    }

    private ObjectNode request(String sensorId, int port) {
        return mapper.createObjectNode().put("sensorId", sensorId)
                .put("endpointId", endpoint.toString()).put("protocol", "SNMP").put("port", port);
    }

    private String status(UUID grant) {
        return pg.jdbc().queryForObject("SELECT status FROM platform.sensor_poll_grant WHERE grant_id = ?",
                String.class, grant);
    }

    private void login(boolean write) {
        List<PermissionGrant> grants = new ArrayList<>();
        grants.add(new PermissionGrant(tenant, PlatformPermissions.ENTITY_READ,
                ResourceScope.named(ResourceType.ENTITY, List.of(entity))));
        if (write) {
            grants.add(new PermissionGrant(tenant, PlatformPermissions.ENTITY_UPDATE,
                    ResourceScope.named(ResourceType.ENTITY, List.of(entity))));
        }
        PrincipalContext principal = new PrincipalContext(
                "poll-operator", AuthenticationState.AUTHENTICATED, Set.of(tenant), grants);
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(
                ResolvedAuthenticatedIdentity.current(
                        new PlatformSubject(UUID.randomUUID()),
                        new AuthenticatedExternalIdentity(
                                IdentityProviderType.OIDC,
                                new ProviderInstanceId("platform-oidc"),
                                new ExternalSubject("user-1"),
                                Instant.parse("2026-01-01T00:00:00Z"),
                                AuthenticationAssurance.withoutVerifiedMfa(),
                                Instant.parse("2099-01-01T00:00:00Z")),
                        Instant.parse("2026-06-01T00:00:00Z")),
                principal));
    }
}
