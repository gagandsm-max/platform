package com.platform.core.domain.alert;

import com.platform.core.api.dto.AlertQueryDtos.AlertCurrentDto;
import com.platform.core.api.dto.AlertQueryDtos.AlertListPage;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.IncidentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertQueryServiceTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ALERT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");

    @Mock private TenantService tenants;
    @Mock private AlertCurrentRepository alerts;

    private AlertQueryService service;

    @BeforeEach
    void setUp() {
        service = new AlertQueryService(tenants, alerts);
        doNothing().when(tenants).requireExists(TENANT);
    }

    @Test
    void emptyPersistedStoreIsAuthoritativeEmptyNotUnavailable() {
        when(alerts.countFiltered(eq(TENANT), eq("NEW"), eq("CRITICAL"), isNull(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(0L);
        when(alerts.listFiltered(eq(TENANT), eq("NEW"), eq("CRITICAL"), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(alerts.collectionRevision(TENANT)).thenReturn("c0-v0-u0");

        AlertListPage page = service.list(TENANT, "NEW", "CRITICAL", null, null, null, null, null, null, 50);
        assertTrue(page.items().isEmpty());
        assertTrue(page.dataQuality().storeAvailable());
        assertEquals(AlertQueryService.COVERAGE_UNEVALUATED, page.dataQuality().coverage());
        assertEquals(AlertQueryService.FRESHNESS_UNEVALUATED, page.dataQuality().freshness());
        assertEquals(AlertQueryService.REASON_EMPTY_STORAGE_NO_EVALUATION, page.dataQuality().reason());
        assertEquals("c0-v0-u0", page.collectionRevision());
        assertFalse(page.dataQuality().correlationAvailable());
    }

    @Test
    void dataAccessFailureIsUnavailableNotEmpty() {
        when(alerts.countFiltered(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("timeout"));
        AlertListPage page = service.list(TENANT, null, null, null, null, null, null, null, null, 50);
        assertTrue(page.items().isEmpty());
        assertFalse(page.dataQuality().storeAvailable());
        assertEquals(AlertQueryService.REASON_ALERT_STORE_UNAVAILABLE, page.dataQuality().reason());
    }

    @Test
    void getReturnsPersistedAlertWithVersion() {
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        when(alerts.findByTenantAndId(TENANT, ALERT)).thenReturn(Optional.of(new AlertCurrent(
                ALERT, TENANT, "edge-sw/cpu", ENTITY, POLICY, 1,
                "DEGRADED", "MAJOR", "HIGH", "NEW", null, null, null, List.of(),
                1, now, now, "ev-1", null, 3L, now, now
        )));
        AlertCurrentDto dto = service.get(TENANT, ALERT);
        assertEquals(ALERT.toString(), dto.alertId());
        assertEquals(AlertQueryService.SOURCE_KIND_ALERT_CURRENT, dto.sourceKind());
        assertEquals(3L, dto.version());
        assertEquals(null, dto.incidentId());
    }

    @Test
    void getMissingIsNotFoundWhileStoreAccessFailureIsUnavailable() {
        when(alerts.findByTenantAndId(TENANT, ALERT)).thenReturn(Optional.empty());
        DomainException missing = assertThrows(DomainException.class, () -> service.get(TENANT, ALERT));
        assertEquals("ALERT_NOT_FOUND", missing.getCode());

        when(alerts.findByTenantAndId(TENANT, ALERT)).thenThrow(new QueryTimeoutException("timeout"));
        DomainException unavailable = assertThrows(DomainException.class, () -> service.get(TENANT, ALERT));
        assertEquals("ALERT_STORE_UNAVAILABLE", unavailable.getCode());
    }

    @Test
    void listRejectsInvalidLifecycleFilter() {
        DomainException ex = assertThrows(DomainException.class,
                () -> service.list(TENANT, "OPEN", null, null, null, null, null, null, null, 50));
        assertEquals("VALIDATION_FAILED", ex.getCode());
    }

    @Test
    void populatedStoreIsStorageOnlyUnevaluatedNotFullCoverage() {
        Instant now = Instant.parse("2026-12-03T12:00:00Z");
        AlertCurrent row = new AlertCurrent(
                ALERT, TENANT, "fixture/edge/cpu", ENTITY, POLICY, 1,
                "DEGRADED", "MAJOR", "HIGH", "NEW", null, null, null, List.of(),
                1, now, now, "fixture-ev-1", null, 1L, now, now
        );
        when(alerts.countFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(1L);
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of(row));
        when(alerts.collectionRevision(TENANT)).thenReturn("c1-v1-u1733227200000");

        AlertListPage page = service.list(TENANT, null, null, null, null, null, null, null, null, 50);
        assertEquals(1, page.items().size());
        assertTrue(page.dataQuality().storeAvailable());
        assertEquals(AlertQueryService.COVERAGE_UNEVALUATED, page.dataQuality().coverage());
        assertEquals(AlertQueryService.FRESHNESS_UNEVALUATED, page.dataQuality().freshness());
        assertEquals(AlertQueryService.REASON_STORAGE_ONLY_NO_EVALUATION, page.dataQuality().reason());
        assertFalse(page.dataQuality().correlationAvailable());
        assertTrue(page.collectionRevision().startsWith("c1-v1-u"));
        assertEquals(AlertQueryService.SOURCE_KIND_ALERT_CURRENT, page.items().get(0).sourceKind());
    }

    @Test
    void evaluatedPoliciesAndIncidentStoreReportCurrentEvaluationCoverage() {
        AlertPolicyRepository policyRepo = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        IncidentRepository incidentRepo = org.mockito.Mockito.mock(IncidentRepository.class);
        AlertQueryService wired = new AlertQueryService(tenants, alerts, policyRepo, incidentRepo);
        Instant now = Instant.now();

        when(alerts.countFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(0L);
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(alerts.collectionRevision(TENANT)).thenReturn("c0-v0-u0");
        when(policyRepo.countEvaluatedStates(TENANT)).thenReturn(5L);
        when(policyRepo.latestEvalUpdatedAt(TENANT)).thenReturn(Optional.of(now.minusSeconds(30)));

        AlertListPage page = wired.list(TENANT, null, null, null, null, null, null, null, null, 50);
        assertTrue(page.dataQuality().storeAvailable());
        assertEquals("FULL", page.dataQuality().coverage());
        assertEquals("FRESH", page.dataQuality().freshness());
        assertEquals("POLICY_EVALUATION_CURRENT", page.dataQuality().reason());
        assertTrue(page.dataQuality().correlationAvailable());
    }
}
