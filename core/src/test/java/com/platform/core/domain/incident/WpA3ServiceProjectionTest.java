package com.platform.core.domain.incident;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.health.*;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** WP-A3 additional service projection probes. POC / NOT_CERTIFIED. */
class WpA3ServiceProjectionTest {
    private static final UUID T = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID S = UUID.fromString("018f0e0a-0000-7000-8000-000000005001");
    private static final UUID E = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID P = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant NOW = Instant.parse("2026-12-12T08:00:00Z");

    private Map<String, Object> evaluate(List<AlertCurrent> alerts, EntityTelemetrySnapshot snap,
                                         List<EvalStateSnapshot> evals) {
        var topology = mock(TopologyDependencyRepository.class);
        var repo = mock(AlertCurrentRepository.class);
        var collectors = mock(CollectorHealthPort.class);
        var telemetry = mock(TelemetryHealthEvidencePort.class);
        var policies = mock(AlertPolicyRepository.class);
        var service = new ServiceImpactService(topology, repo, collectors, telemetry, policies,
                300L, Clock.fixed(NOW, ZoneOffset.UTC));
        when(topology.listServicesForEntitiesBounded(eq(T), eq(Set.of(E)),
                eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(new ServiceDefinition(S, T, "fixture", "CRITICAL", 1, 1L, NOW, NOW)));
        when(topology.listServiceMembersBounded(T, S, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(new ServiceMember(S, T, E, "PRIMARY", 1, NOW)));
        when(repo.listFiltered(T, null, null, null, E, null, null, null, 100, 0L)).thenReturn(alerts);
        when(collectors.assessEntities(T, List.of(E), NOW))
                .thenReturn(Map.of(E, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)));
        when(telemetry.readLatestForEntities(eq(T), eq(List.of(E)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, snap == null ? Map.of() : Map.of(E, snap)));
        when(policies.listActivePolicyEvalStatesByEntity(eq(T), eq(List.of(E))))
                .thenReturn(Map.of(E, evals));
        return service.assessImpactedServices(T, Set.of(E)).get(0);
    }

    private static EntityTelemetrySnapshot fresh(Map<String, Integer> quality) {
        return new EntityTelemetrySnapshot(E, 1, NOW.minusSeconds(5), 1, "s1", "SNMP",
                Map.of("cpu.utilization", 95.0), quality);
    }

    private static void noVerifiedRestoration(Map<String, Object> result) {
        assertAll(() -> assertNotEquals("UP", result.get("semanticState")),
                () -> assertEquals(Boolean.FALSE, result.get("restorationVerified")),
                () -> assertEquals(0, result.get("healthyMembers")));
    }

    @Test void staleOpenDownIsNotProvenCurrentServiceInsufficiency() {
        Instant old = NOW.minusSeconds(900);
        AlertCurrent down = new AlertCurrent(UUID.fromString("018f0e0a-0000-7000-8000-00000000a301"),
                T, "old-down", E, P, 1, "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED",
                null, null, null, List.of(), 1, old, old, "old-evidence", null, 1L, old, old);
        var result = evaluate(List.of(down), null, List.of());
        assertAll(() -> assertEquals(Boolean.FALSE, result.get("serviceInsufficiencyProven")),
                () -> assertEquals(Boolean.FALSE, result.get("componentFaultsPresent")),
                () -> assertEquals(1, result.get("unevaluatedMembers")),
                () -> assertEquals(Boolean.FALSE, result.get("restorationVerified")));
    }

    @Test void missingMetricQualityCannotVerifyServiceRestoration() {
        noVerifiedRestoration(evaluate(List.of(), fresh(Map.of()), List.of()));
    }

    @Test void pendingFalseCannotVerifyServiceRestoration() {
        Instant ts = NOW.minusSeconds(5);
        var pending = new EvalStateSnapshot(1, 0, ts, null, TriState.FALSE,
                ts, null, 95.0, 0, null, false);
        noVerifiedRestoration(evaluate(List.of(), fresh(Map.of("cpu.utilization", 1)), List.of(pending)));
    }

    @Test void unrelatedMetricCannotVerifyAvailabilityOfService() {
        noVerifiedRestoration(evaluate(List.of(), fresh(Map.of("cpu.utilization", 1)), List.of()));
    }
}
