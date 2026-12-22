package com.platform.core.domain.health;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

/**
 * FAIL-FIRST specification for Slice 1:
 * Real telemetry-based health evaluation, truthful freshness, coverage,
 * collector-health-before-failure semantics, availability, and NO_DATA behavior.
 */
@ExtendWith(MockitoExtension.class)
class WpF3CollectorAuthorityTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY_UP = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID ENTITY_NODATA = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2");
    private static final UUID ENTITY_DEGRADED = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e3");
    private static final UUID POLICY_ID = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final UUID INCIDENT_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000d001");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Mock private TenantService tenants;
    @Mock private EntityService entities;
    @Mock private AlertCurrentRepository alerts;
    @Mock private TelemetryHealthEvidencePort telemetryPort;
    @Mock private CollectorHealthPort collectorHealthPort;
    @Mock private MembershipRepository memberships;

    private HealthQueryService service;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        service = new HealthQueryService(
                tenants,
                entities,
                alerts,
                telemetryPort,
                collectorHealthPort,
                memberships,
                Clock.fixed(NOW, ZoneOffset.UTC),
                300L
        );
    }
    @Test void unknownCollectorCannotEstablishUp() { check("UNKNOWN", NOW.minusSeconds(10), false); }
    @Test void missingCollectorCannotEstablishUp() { check(null, NOW.minusSeconds(10), false); }
    @Test void futureTelemetryCannotEstablishUp() { check("HEALTHY", NOW.plusSeconds(60), false); }
    @Test void missingTimestampCannotEstablishUp() { check("HEALTHY", null, false); }
    @Test void healthyCollectorWithFreshTelemetryCanEstablishUp() { check("HEALTHY", NOW.minusSeconds(10), true); }

    private void check(String collector, Instant observed, boolean up) {
        Entity entity = new Entity(ENTITY_UP, TENANT, "network_device", "fixture", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(entity), 1, 50, 1, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(collectorHealthPort.assessEntities(eq(TENANT), any(), eq(NOW)))
                .thenReturn(collector == null ? Map.of() : Map.of(ENTITY_UP,
                        new CollectorHealthAssessment(collector, "FIXTURE", "sensor-1", NOW.minusSeconds(5))));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 3, observed, 1, "sensor-1", "SNMP",
                                Map.of("cpu.utilization", 22.5), Map.of("cpu.utilization", 1)))));
        HealthGridPage grid = service.grid(TENANT, null, null, null, null, "network", null, 50, null);
        assertEquals(1, grid.items().size());
        assertEquals(up, "UP".equals(grid.items().get(0).semanticState()), "UP requires current qualified evidence");
        if (!up) assertFalse("DOWN".equals(grid.items().get(0).semanticState()));
        if (observed != null && observed.isAfter(NOW)) assertFalse("FRESH".equals(grid.items().get(0).freshness()));
    }
}
