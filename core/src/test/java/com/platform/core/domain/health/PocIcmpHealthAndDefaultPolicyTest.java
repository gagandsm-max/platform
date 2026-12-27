package com.platform.core.domain.health;

import com.platform.core.api.PageResult;
import com.platform.core.domain.alert.AlertPolicy;
import com.platform.core.domain.alert.AlertPolicyValidator;
import com.platform.core.domain.alert.AlertPolicyVersion;
import com.platform.core.domain.alert.DefaultAvailabilityPolicyService;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.MembershipRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * POC tests for AVL-11, AVL-04, AVL-05, AVL-10, AVL-12, and default availability policy.
 */
class PocIcmpHealthAndDefaultPolicyTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID E_UP = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID E_SNMP_DEG = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e5");
    private static final UUID E_ICMP_BLK = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e6");
    private static final UUID E_BOTH_FAIL = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e7");
    private static final UUID E_ICMP_ONLY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000ea");
    private static final Instant NOW = Instant.parse("2026-12-14T08:00:00Z");

    @Test
    void healthQueryServiceDistinguishesSnmpDegradedIcmpBlockedBothFailedAndIcmpOnly() {
        TenantService tenants = Mockito.mock(TenantService.class);
        EntityService entities = Mockito.mock(EntityService.class);
        AlertCurrentRepository alerts = Mockito.mock(AlertCurrentRepository.class);
        TelemetryHealthEvidencePort telemetryPort = Mockito.mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = Mockito.mock(CollectorHealthPort.class);
        MembershipRepository memberships = Mockito.mock(MembershipRepository.class);
        doNothing().when(tenants).requireExists(TENANT);

        HealthQueryService svc = new HealthQueryService(
                tenants, entities, alerts, telemetryPort, collectorPort, memberships,
                Clock.fixed(NOW, ZoneOffset.UTC), 300L);

        List<Entity> entityList = List.of(
                entity(E_UP, "core-sw-01"),
                entity(E_SNMP_DEG, "branch-rtr-03"),
                entity(E_ICMP_BLK, "fw-01"),
                entity(E_BOTH_FAIL, "unknown-rtr"),
                entity(E_ICMP_ONLY, "icmp-host-01")
        );
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(entityList, 1, 50, 5, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), eq(NOW)))
                .thenReturn(Map.of(
                        E_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net", NOW),
                        E_SNMP_DEG, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net", NOW),
                        E_ICMP_BLK, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net", NOW),
                        E_BOTH_FAIL, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net", NOW),
                        E_ICMP_ONLY, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net", NOW)
                ));

        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        E_UP, new EntityTelemetrySnapshot(E_UP, 2, NOW.minusSeconds(5), 1, "sensor-net", "SNMP",
                                Map.of("if.in_utilization", 10.0, "icmp.reachability", 1.0),
                                Map.of("if.in_utilization", 1, "icmp.reachability", 1), Map.of()),
                        E_SNMP_DEG, new EntityTelemetrySnapshot(E_SNMP_DEG, 2, NOW.minusSeconds(5), 2, "sensor-net", "ICMP",
                                Map.of("if.in_utilization", 0.0, "icmp.reachability", 1.0),
                                Map.of("if.in_utilization", 2, "icmp.reachability", 1), Map.of()),
                        E_ICMP_BLK, new EntityTelemetrySnapshot(E_ICMP_BLK, 2, NOW.minusSeconds(5), 0, "sensor-net", "SNMP",
                                Map.of("if.in_utilization", 22.0, "icmp.reachability", 0.0),
                                Map.of("if.in_utilization", 1, "icmp.reachability", 0), Map.of()),
                        E_BOTH_FAIL, new EntityTelemetrySnapshot(E_BOTH_FAIL, 2, NOW.minusSeconds(5), 0, "sensor-net", "ICMP",
                                Map.of("if.in_utilization", 0.0, "icmp.reachability", 0.0),
                                Map.of("if.in_utilization", 0, "icmp.reachability", 0), Map.of()),
                        E_ICMP_ONLY, new EntityTelemetrySnapshot(E_ICMP_ONLY, 1, NOW.minusSeconds(5), 1, "sensor-net", "ICMP",
                                Map.of("icmp.reachability", 1.0),
                                Map.of("icmp.reachability", 1), Map.of())
                )));

        var grid = svc.grid(TENANT, null, null, null, null, null, null, 50, null);
        Map<String, String> byId = grid.items().stream()
                .collect(java.util.stream.Collectors.toMap(i -> i.id(), i -> i.semanticState()));

        assertEquals("UP", byId.get(E_UP.toString()));
        assertEquals("MONITORING_DEGRADED", byId.get(E_SNMP_DEG.toString()));
        assertEquals("MONITORING_DEGRADED", byId.get(E_ICMP_BLK.toString()));
        assertTrue(List.of("UNKNOWN", "MONITORING_DEGRADED").contains(byId.get(E_BOTH_FAIL.toString())));
        assertNotEquals("DOWN", byId.get(E_BOTH_FAIL.toString()));
        assertEquals("UP", byId.get(E_ICMP_ONLY.toString()));
    }

    @Test
    void defaultAvailabilityPolicyBootstrapCreatesValidDraftDeviceDownPolicyWhenMissing() {
        TenantService tenants = Mockito.mock(TenantService.class);
        AlertPolicyRepository policies = Mockito.mock(AlertPolicyRepository.class);
        doNothing().when(tenants).requireExists(TENANT);
        when(policies.findPolicyByName(eq(TENANT), eq(DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME)))
                .thenReturn(java.util.Optional.empty());
        when(policies.listPolicies(eq(TENANT), isNull(), anyInt(), anyLong())).thenReturn(List.of());
        when(policies.insertPolicyIfAbsent(any())).thenReturn(true);

        DefaultAvailabilityPolicyService bootstrap = new DefaultAvailabilityPolicyService(
                tenants, policies, Clock.fixed(NOW, ZoneOffset.UTC));
        AlertPolicy created = bootstrap.ensureDefaultPolicy(TENANT, "system-bootstrap");

        assertEquals("DRAFT", created.lifecycleState());
        assertEquals("DEVICE_DOWN", created.evidenceClass());
        ArgumentCaptor<AlertPolicyVersion> verCaptor = ArgumentCaptor.forClass(AlertPolicyVersion.class);
        verify(policies).insertVersion(verCaptor.capture());
        AlertPolicyVersion captured = verCaptor.getValue();
        assertNull(captured.backtestRef());
        assertNull(captured.shadowRef());
        assertNull(captured.activatedAt());
        assertNull(captured.activatedBy());
        AlertPolicyValidator.validateOrThrow(TENANT, captured.definition());
    }

    private static Entity entity(UUID id, String name) {
        return new Entity(id, TENANT, "network_device", name, null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "sys", NOW, NOW);
    }
}
