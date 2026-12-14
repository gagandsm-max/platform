package com.platform.core.domain.health;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HealthQueryServiceTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");

    @Mock
    private TenantService tenants;
    @Mock
    private EntityService entities;

    private HealthQueryService service;

    @BeforeEach
    void setUp() {
        service = new HealthQueryService(tenants, entities);
        doNothing().when(tenants).requireExists(TENANT);
    }

    @Test
    void summaryReturnsNoDataWithoutFabricatedCounters() {
        HealthSummaryDto summary = service.summary(TENANT, null, null, null, null, null);
        assertEquals(TENANT.toString(), summary.scopeId());
        assertEquals(HealthQueryService.SEMANTIC_NO_DATA, summary.semanticState());
        assertTrue(summary.countsByState().isEmpty());
        assertTrue(summary.topRisks().isEmpty());
        assertEquals(HealthQueryService.COVERAGE_NONE, summary.dataQuality().coverage());
        assertEquals(HealthQueryService.REASON_ALERT_EVIDENCE_UNAVAILABLE, summary.dataQuality().reason());
        assertFalse("DOWN".equalsIgnoreCase(summary.semanticState()));
    }

    @Test
    void gridListsInventoryAsNoDataWithoutAlertCounts() {
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        Entity entity = new Entity(
                ENTITY, TENANT, "network_device", "edge-sw-1", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null,
                now, now, "system", now, now);
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(entity), 1, 50, 1, false));

        HealthGridPage page = service.grid(TENANT, null, null, null, null, "network", null, 50, null);
        assertEquals(1, page.items().size());
        assertEquals(ENTITY.toString(), page.items().get(0).id());
        assertEquals(HealthQueryService.SEMANTIC_NO_DATA, page.items().get(0).semanticState());
        assertNull(page.items().get(0).openAlerts());
        assertNull(page.items().get(0).openIncidents());
        assertEquals(HealthQueryService.COLLECTOR_UNKNOWN, page.items().get(0).collectorHealth());
        assertNull(page.nextCursor());
    }

    @Test
    void rejectsMultipleScopeSelectors() {
        DomainException ex = assertThrows(DomainException.class,
                () -> service.summary(TENANT, TENANT.toString(), TENANT.toString(), null, null, null));
        assertEquals("VALIDATION_FAILED", ex.getCode());
    }

    @Test
    void rejectsFutureAsOf() {
        DomainException ex = assertThrows(DomainException.class,
                () -> service.summary(TENANT, null, null, null, null, Instant.now().plusSeconds(3600)));
        assertEquals("STALE_AS_OF", ex.getCode());
    }
}
