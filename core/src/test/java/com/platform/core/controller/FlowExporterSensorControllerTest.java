package com.platform.core.controller;

import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

@Tag("postgres")
class FlowExporterSensorControllerTest {

    @Test
    void listsOnlyActiveDevicesTheSensorServesWithAPrimaryIpv4Address() throws Exception {
        PostgresTestSupport pg = new PostgresTestSupport();
        pg.start();
        try {
            pg.migrate();
            UUID tenant = UUID.randomUUID();
            pg.jdbc().update("INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, "
                    + "updated_at) VALUES (?, 'FLOW', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())", tenant);
            pg.jdbc().update("INSERT INTO platform.sensor (sensor_id, tenant_id, role, status, "
                    + "allow_all_tenant_entities, created_at, updated_at) VALUES "
                    + "('net', ?, 'NETWORK', 'ACTIVE', FALSE, NOW(), NOW())", tenant);
            UUID served = device(pg, tenant, "192.0.2.10", "ACTIVE", true);
            device(pg, tenant, "192.0.2.11", "ACTIVE", false);
            device(pg, tenant, "192.0.2.12", "RETIRED", true);
            FlowExporterSensorController controller = new FlowExporterSensorController(pg.namedJdbc(),
                    mock(SensorAuthorityResolver.class));

            SensorScope scope = new SensorScope("net", tenant, null, Set.of(served), false);
            assertEquals(List.of(Map.of("entity_id", served.toString(), "address", "192.0.2.10")),
                    controller.list(scope));
            assertEquals(List.of(), controller.list(new SensorScope("other", tenant, null, Set.of(served), false)));
            assertThrows(IngestionException.class, () -> controller.exporters(new MockHttpServletRequest()));
        } finally {
            pg.stop();
        }
    }

    private static UUID device(PostgresTestSupport pg, UUID tenant, String address, String state, boolean assigned) {
        UUID entity = UUID.randomUUID();
        pg.jdbc().update("INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name, "
                + "lifecycle_state, first_seen_at, last_seen_at, created_at, updated_at) VALUES (?, ?, 'ROUTER', ?, ?, NOW(), NOW(), NOW(), NOW())",
                entity, tenant, address, state);
        pg.jdbc().update("INSERT INTO platform.entity_management_endpoint (endpoint_id, tenant_id, entity_id, "
                + "address_type, address, state, source, is_primary, created_by, created_at, updated_by, updated_at) "
                + "VALUES (?, ?, ?, 'IPV4', ?, 'ACTIVE', 'MANUAL', TRUE, 't', NOW(), 't', NOW())",
                UUID.randomUUID(), tenant, entity, address);
        if (assigned) {
            pg.jdbc().update("INSERT INTO platform.sensor_allowed_entity (tenant_id, sensor_id, entity_id, "
                    + "created_at) VALUES (?, 'net', ?, NOW())", tenant, entity);
        }
        return entity;
    }
}
