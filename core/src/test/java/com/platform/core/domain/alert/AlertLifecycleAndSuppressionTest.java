package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertMuteRepository;
import com.platform.core.persistence.MaintenanceWindowRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * FAIL-FIRST specification for Slice 3:
 * Alert acknowledgment, assignment (separate from ack), notes, mute/unmute,
 * resolution/close guards, optimistic version concurrency, and maintenance windows.
 */
@ExtendWith(MockitoExtension.class)
class AlertLifecycleAndSuppressionTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final UUID ALERT = UUID.fromString("018f0e0a-0000-7000-8000-000000000c01");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Mock private TenantService tenants;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private AlertLifecycleEventRepository eventRepo;
    @Mock private AlertMuteRepository muteRepo;
    @Mock private MaintenanceWindowRepository maintenanceRepo;

    private AlertLifecycleService service;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        service = new AlertLifecycleService(
                tenants, alertRepo, eventRepo, muteRepo, maintenanceRepo, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void acknowledgeAndAssignRemainSeparateAndAppendAuditTrail() {
        AlertCurrent openNew = alert("NEW", null, null, null, List.of(), 1L);
        when(alertRepo.findByTenantAndIdForUpdate(TENANT, ALERT)).thenReturn(Optional.of(openNew));
        when(alertRepo.updateAlertWithExpectedVersion(any(), eq(1L))).thenReturn(1);
        when(eventRepo.nextSeqForAlert(TENANT, ALERT)).thenReturn(1L);

        AlertCurrent acked = service.acknowledge(TENANT, ALERT, 1L, "alice", "investigating spike");
        assertEquals("ACKNOWLEDGED", acked.lifecycleState());
        assertEquals("alice", acked.ackedBy());
        assertEquals(2L, acked.version());
        verify(eventRepo).append(any());

        // Assigning does not erase ACKNOWLEDGED or ackedBy
        when(alertRepo.findByTenantAndIdForUpdate(TENANT, ALERT)).thenReturn(Optional.of(acked));
        when(alertRepo.updateAlertWithExpectedVersion(any(), eq(2L))).thenReturn(1);
        when(eventRepo.nextSeqForAlert(TENANT, ALERT)).thenReturn(2L);

        AlertCurrent assigned = service.assign(TENANT, ALERT, 2L, "alice", "noc-team-2", "escalated to netops");
        assertEquals("ACKNOWLEDGED", assigned.lifecycleState());
        assertEquals("alice", assigned.ackedBy());
        assertEquals("noc-team-2", assigned.assigneeRef());
        assertEquals(3L, assigned.version());
    }

    @Test
    void staleVersionAndClosedAlertMutationsFailClosed() {
        AlertCurrent open = alert("NEW", null, null, null, List.of(), 4L);
        when(alertRepo.findByTenantAndIdForUpdate(TENANT, ALERT)).thenReturn(Optional.of(open));
        DomainException stale = assertThrows(DomainException.class,
                () -> service.acknowledge(TENANT, ALERT, 2L, "alice", "old"));
        assertEquals("STALE_VERSION", stale.getCode());

        AlertCurrent closed = alert("CLOSED", "noc-1", "alice", NOW.minusSeconds(60), List.of(), 5L);
        when(alertRepo.findByTenantAndIdForUpdate(TENANT, ALERT)).thenReturn(Optional.of(closed));
        DomainException closedEx = assertThrows(DomainException.class,
                () -> service.acknowledge(TENANT, ALERT, 5L, "bob", "late"));
        assertEquals("ALERT_CLOSED", closedEx.getCode());
    }

    @Test
    void muteAddsMutedOverlayAndUnmuteRemovesItWithoutClosingAlert() {
        AlertCurrent acked = alert("ACKNOWLEDGED", "noc-1", "alice", NOW, List.of(), 2L);
        when(alertRepo.findByTenantAndIdForUpdate(TENANT, ALERT)).thenReturn(Optional.of(acked));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        when(eventRepo.nextSeqForAlert(TENANT, ALERT)).thenReturn(3L);

        AlertCurrent muted = service.muteAlert(TENANT, ALERT, 2L, "alice", NOW.plusSeconds(3600), "known carrier maintenance");
        assertTrue(muted.overlayFlags().contains("MUTED"));
        assertEquals("ACKNOWLEDGED", muted.lifecycleState());
        verify(muteRepo).insert(any());

        when(alertRepo.findByTenantAndIdForUpdate(TENANT, ALERT)).thenReturn(Optional.of(muted));
        when(eventRepo.nextSeqForAlert(TENANT, ALERT)).thenReturn(4L);
        AlertCurrent unmuted = service.unmuteAlert(TENANT, ALERT, "alice", "maintenance completed");
        assertTrue(unmuted.overlayFlags().isEmpty());
        verify(muteRepo).deactivateForAlert(TENANT, ALERT.toString(), NOW);
    }

    @Test
    void maintenanceWindowValidationRejectsInvertedRangeAndSupportsExpectedStateCreation() {
        DomainException badWindow = assertThrows(DomainException.class, () -> service.createMaintenanceWindow(
                TENANT, java.util.Map.of("siteId", ENTITY.toString()), "UTC",
                NOW.plusSeconds(600), NOW, "EXPECTED_STATE", "invalid", null, "alice"));
        assertEquals("VALIDATION_FAILED", badWindow.getCode());

        MaintenanceWindow win = service.createMaintenanceWindow(
                TENANT, java.util.Map.of("siteId", ENTITY.toString()), "UTC",
                NOW.minusSeconds(60), NOW.plusSeconds(1800), "EXPECTED_STATE", "planned fw upgrade", "CHG-101", "alice");
        assertEquals("ACTIVE", win.state());
        assertEquals("EXPECTED_STATE", win.effect());
        verify(maintenanceRepo).insert(any());
    }

    private static AlertCurrent alert(
            String lifecycle,
            String assignee,
            String ackedBy,
            Instant ackedAt,
            List<String> flags,
            long version
    ) {
        return new AlertCurrent(
                ALERT, TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "DEGRADED", "MAJOR", "HIGH", lifecycle, assignee, ackedBy, ackedAt,
                flags, 1, NOW.minusSeconds(300), NOW.minusSeconds(60), "evidence:1", null, version, NOW, NOW
        );
    }
}
