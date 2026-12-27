package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlertReadServiceTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ALERT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");

    private AlertCurrentRepository alerts;
    private TenantService tenants;
    private AlertReadService service;

    @BeforeEach
    void setUp() {
        alerts = mock(AlertCurrentRepository.class);
        tenants = mock(TenantService.class);
        service = new AlertReadService(alerts, tenants);
    }

    @Test
    void listNormalizesFiltersAndStaysInsideTheTenant() {
        when(alerts.count(eq(TENANT), eq("NEW"), eq("CRITICAL"), isNull(), isNull())).thenReturn(0L);
        when(alerts.list(eq(TENANT), eq("NEW"), eq("CRITICAL"), isNull(), isNull(), eq(50), eq(0L)))
                .thenReturn(List.of());

        PageResult<AlertCurrent> page = service.list(TENANT, 1, null, "new", "critical", null, null);

        assertEquals(0, page.total());
        assertEquals(false, page.hasMore());
        verify(tenants).requireExists(TENANT);
        verify(alerts).count(TENANT, "NEW", "CRITICAL", null, null);
    }

    @Test
    void unknownLifecycleStateIsRejected() {
        DomainException ex = assertThrows(
                DomainException.class,
                () -> service.list(TENANT, 1, 50, "OPEN", null, null, null)
        );
        assertEquals("VALIDATION_FAILED", ex.getCode());
    }

    @Test
    void missingAlertInTenantIsNotFound() {
        when(alerts.find(TENANT, ALERT)).thenReturn(Optional.empty());
        DomainException ex = assertThrows(DomainException.class, () -> service.get(TENANT, ALERT));
        assertEquals("ALERT_NOT_FOUND", ex.getCode());
    }

    @Test
    void sinceFilterIsPassedThrough() {
        Instant since = Instant.parse("2026-12-27T00:00:00Z");
        when(alerts.count(TENANT, null, null, null, since)).thenReturn(0L);
        when(alerts.list(TENANT, null, null, null, since, 50, 0L)).thenReturn(List.of());
        service.list(TENANT, 1, 50, null, null, null, since);
        verify(alerts).list(TENANT, null, null, null, since, 50, 0L);
    }
}
