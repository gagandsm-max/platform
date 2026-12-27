package com.platform.core.api;

import com.platform.core.api.TopologyDependencyController.EdgeDeactivateReq;
import com.platform.core.api.TopologyDependencyController.EdgeUpsertReq;
import com.platform.core.api.TopologyDependencyController.ServiceCreateReq;
import com.platform.core.api.TopologyDependencyController.ServiceMemberReq;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.incident.EntityDependencyEdge;
import com.platform.core.domain.incident.ServiceDefinition;
import com.platform.core.domain.incident.ServiceImpactService;
import com.platform.core.domain.tenant.TenantService;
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
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TopologyDependencyControllerTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID SRC = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID DST = UUID.fromString("018f0e0a-0000-7000-8000-000000000e02");
    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");

    @Mock private TenantService tenants;
    @Mock private TopologyDependencyRepository repo;
    @Mock private ServiceImpactService impactService;

    private TopologyDependencyController controller;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        controller = new TopologyDependencyController(
                tenants, repo, impactService, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void graphExcludesFutureObservedAndExpiredEdgesAndRejectsMalformedAsOf() {
        EntityDependencyEdge pastFresh = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, SRC, DST, "DEPENDS_ON", "LLDP", "HIGH",
                NOW.minusSeconds(1200), 1800, true, 1L, NOW.minusSeconds(1200), NOW.minusSeconds(1200));
        EntityDependencyEdge futureObserved = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DST, SRC, "UPSTREAM_OF", "LLDP", "HIGH",
                NOW.minusSeconds(60), 3600, true, 1L, NOW.minusSeconds(60), NOW.minusSeconds(60));
        when(repo.listActiveEdges(TENANT)).thenReturn(List.of(pastFresh, futureObserved));

        // Historical as_of = NOW - 600s: pastFresh (observed -1200s, ttl 1800s -> valid until +600s) is fresh,
        // whereas futureObserved (observed -60s > -600s) did not exist yet at -600s.
        Instant historicalAsOf = NOW.minusSeconds(600);
        Map<String, Object> result = controller.graph(TENANT, null, historicalAsOf.toString());
        @SuppressWarnings("unchecked")
        List<EntityDependencyEdge> edges = (List<EntityDependencyEdge>) result.get("edges");
        assertEquals(1, edges.size());
        assertEquals(pastFresh.edgeId(), edges.get(0).edgeId());

        DomainException badAsOf = assertThrows(DomainException.class,
                () -> controller.graph(TENANT, null, "not-a-timestamp"));
        assertEquals("VALIDATION_FAILED", badAsOf.getCode());
    }

    @Test
    void validatesEdgeAndServicePayloadsBeforePersistence() {
        DomainException badRel = assertThrows(DomainException.class,
                () -> controller.upsertEdge(TENANT, new EdgeUpsertReq(SRC, DST, "INVALID_REL", "LLDP", "HIGH", 600)));
        assertEquals("VALIDATION_FAILED", badRel.getCode());

        DomainException badTtl = assertThrows(DomainException.class,
                () -> controller.upsertEdge(TENANT, new EdgeUpsertReq(SRC, DST, "DEPENDS_ON", "LLDP", "HIGH", 0)));
        assertEquals("VALIDATION_FAILED", badTtl.getCode());

        DomainException badRole = assertThrows(DomainException.class,
                () -> controller.createService(TENANT, new ServiceCreateReq(
                        "Payments", "CRITICAL", 1, List.of(new ServiceMemberReq(SRC, "UNKNOWN_ROLE", 1)))));
        assertEquals("VALIDATION_FAILED", badRole.getCode());

        // Edge deactivation enforces optimistic If-Match version and list/get services works durably
        UUID edgeId = UUID.randomUUID();
        EntityDependencyEdge activeEdge = new EntityDependencyEdge(
                edgeId, TENANT, SRC, DST, "DEPENDS_ON", "LLDP", "HIGH",
                NOW.minusSeconds(60), 3600, true, 2L, NOW.minusSeconds(60), NOW.minusSeconds(60));
        EntityDependencyEdge deactivatedEdge = new EntityDependencyEdge(
                edgeId, TENANT, SRC, DST, "DEPENDS_ON", "LLDP", "HIGH",
                NOW.minusSeconds(60), 3600, false, 3L, NOW.minusSeconds(60), NOW);
        when(repo.findEdgeById(TENANT, edgeId))
                .thenReturn(Optional.of(activeEdge))
                .thenReturn(Optional.of(deactivatedEdge));
        when(repo.deactivateEdgeWithVersionCheck(TENANT, edgeId, 2L, NOW)).thenReturn(1);
        var resp = controller.deactivateEdge(TENANT, edgeId, "\"2\"", new EdgeDeactivateReq(null));
        assertEquals(Boolean.FALSE, resp.getBody().active());
        assertEquals("\"3\"", resp.getHeaders().getETag());

        DomainException staleEdge = assertThrows(DomainException.class,
                () -> controller.deactivateEdge(TENANT, edgeId, "\"2\"", null));
        assertEquals("STALE_VERSION", staleEdge.getCode());

        UUID missingSvc = UUID.randomUUID();
        when(repo.findService(TENANT, missingSvc)).thenReturn(Optional.empty());
        DomainException noSvc = assertThrows(DomainException.class, () -> controller.getService(TENANT, missingSvc));
        assertEquals("SERVICE_NOT_FOUND", noSvc.getCode());
    }
}
