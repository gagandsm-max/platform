package com.platform.core.agentcontrol;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class AgentInventoryRepositoryIntegrationTest {
    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final Instant HEARTBEAT = Instant.parse("2026-12-01T00:00:00Z");
    private PostgresTestSupport pg;
    private AgentInventoryRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        repository = new AgentInventoryRepository(pg.namedJdbc());
        for (UUID tenant : List.of(TENANT, OTHER)) {
            pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,?,'SINGLE','ACTIVE','UTC',now(),now())",
                    tenant, "Inventory fixture");
        }
    }

    @AfterEach
    void tearDown() {
        if (pg != null) pg.stop();
    }

    @Test
    void tenantListAndDetailRemainBoundedAndUnboundIdentityStaysUnreported() {
        insertAgent(TENANT, "a-1", "ACTIVE");
        insertAgent(TENANT, "a-2", "DISABLED");
        insertAgent(TENANT, "branch/@ node", "ACTIVE");
        insertAgent(OTHER, "foreign", "ACTIVE");

        assertEquals(3, repository.count(TENANT));
        assertEquals(1, repository.count(OTHER));
        var first = repository.list(TENANT, 1, 0);
        var second = repository.list(TENANT, 1, 1);
        assertEquals(List.of("a-1"), first.stream().map(AgentInventoryRecord::agentId).toList());
        assertEquals(List.of("a-2"), second.stream().map(AgentInventoryRecord::agentId).toList());
        assertEquals("branch/@ node", repository.list(TENANT, 1, 2).get(0).agentId());
        assertTrue(repository.list(TENANT, 1, 3).isEmpty());
        assertEquals("branch/@ node", repository.find(TENANT, "branch/@ node").orElseThrow().agentId());
        assertTrue(repository.find(OTHER, "branch/@ node").isEmpty());
        assertTrue(repository.find(TENANT, "foreign").isEmpty());
        assertTrue(repository.find(OTHER, "a-1").isEmpty());
        assertEquals("ACTIVE", first.get(0).controlStatus());
        assertNull(first.get(0).bindingState());
        assertNull(first.get(0).entityId());
        assertNull(first.get(0).lastHeartbeatAt());
        assertNull(first.get(0).sensorId());
        assertNull(first.get(0).assignmentGeneration());
    }

    @Test
    void persistedReviewStatesAndActiveAssignmentAreProjectedWithoutCredentialDisclosure() throws Exception {
        int index = 0;
        for (String state : List.of("PENDING_APPROVAL", "UNMANAGED", "SECURITY_HOLD")) {
            index++;
            String agent = "bound-" + index;
            String sensor = "sensor-" + index;
            String fingerprint = Integer.toHexString(index).repeat(64);
            UUID entity = UUID.randomUUID();
            insertAgent(TENANT, agent, "ACTIVE");
            pg.jdbc().update("""
                    INSERT INTO platform.entity
                        (entity_id,tenant_id,entity_type,display_name,lifecycle_state,
                         first_seen_at,last_seen_at,created_at,updated_at)
                    VALUES (?,?,'SERVER',?,'DISCOVERED',now(),now(),now(),now())
                    """, entity, TENANT, agent);
            pg.jdbc().update("""
                    INSERT INTO platform.agent_certificate_credential
                        (credential_id,tenant_id,agent_id,fingerprint_sha256,serial_number,issuer_dn,
                         not_before,not_after,status,activated_at,created_at,updated_at)
                    VALUES (?,?,?,?,?,'CN=private-certificate-marker',now()-interval '1 day',
                            now()+interval '1 day','ACTIVE',now(),now(),now())
                    """, UUID.randomUUID(), TENANT, agent, fingerprint, "private-serial-" + index);
            pg.jdbc().update("""
                    INSERT INTO platform.entity_agent_binding
                        (tenant_id,entity_id,agent_id,certificate_identity,system_name,os_identity,
                         first_enrolled_at,last_heartbeat_at,binding_state,reinstall_generation)
                    VALUES (?,?,?,?,?,CAST(? AS jsonb),?,?,?,1)
                    """, TENANT, entity, agent, fingerprint, "server-" + index,
                    "{\"private_marker\":\"os-payload-not-for-inventory\"}",
                    java.sql.Timestamp.from(HEARTBEAT), java.sql.Timestamp.from(HEARTBEAT), state);
            pg.jdbc().update("""
                    INSERT INTO platform.sensor (sensor_id,tenant_id,role,status,created_at,updated_at)
                    VALUES (?,?,'INFRASTRUCTURE','ACTIVE',now(),now())
                    """, sensor, TENANT);
            for (int generation = 1; generation <= 2; generation++) {
                pg.jdbc().update("""
                        INSERT INTO platform.agent_sensor_assignment
                            (assignment_id,tenant_id,agent_id,sensor_id,generation,status,created_at,updated_at)
                        VALUES (?,?,?,?,?,?,now(),now())
                        """, UUID.randomUUID(), TENANT, agent, sensor, generation,
                        generation == 1 ? "REVOKED" : "ACTIVE");
            }

            var record = repository.find(TENANT, agent).orElseThrow();
            assertEquals(state, record.bindingState());
            assertEquals(entity, record.entityId());
            assertEquals(HEARTBEAT, record.lastHeartbeatAt());
            assertEquals(sensor, record.sensorId());
            assertEquals(2L, record.assignmentGeneration());
            assertEquals("ACTIVE", record.assignmentStatus());
            String serialized = new ObjectMapper().findAndRegisterModules().writeValueAsString(record);
            for (String excluded : List.of(fingerprint, "private-serial-", "private-certificate-marker",
                    "os-payload-not-for-inventory", "certificateIdentity", "osIdentity", "hostHealth")) {
                assertFalse(serialized.contains(excluded), excluded);
            }
        }
        assertEquals(3, repository.list(TENANT, 10, 0).size(), "Revoked assignments must not duplicate rows");
        assertEquals(3, repository.count(TENANT));
        assertTrue(repository.list(OTHER, 10, 0).isEmpty());
    }

    private void insertAgent(UUID tenant, String id, String status) {
        pg.jdbc().update("""
                INSERT INTO platform.agent (agent_id,tenant_id,status,created_at,updated_at)
                VALUES (?,?,?,now(),now())
                """, id, tenant, status);
    }
}
