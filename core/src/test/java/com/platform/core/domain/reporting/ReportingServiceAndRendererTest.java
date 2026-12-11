package com.platform.core.domain.reporting;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthDataQuality;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridItemDto;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.alert.AlertPolicy;
import com.platform.core.domain.health.HealthQueryService;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentEvent;
import com.platform.core.domain.incident.IncidentFlightRecorderBundle;
import com.platform.core.domain.incident.IncidentFlightRecorderService;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.intelligence.OperationalValueAnalyticsService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.RcaRepository;
import com.platform.core.persistence.ReportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReportingServiceAndRendererTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID ENTITY_2 = UUID.fromString("018f0e0a-0000-7000-8000-000000000e02");
    private static final UUID POLICY_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000f001");
    private static final UUID ALERT_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000a001");
    private static final UUID INC_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000d001");
    private static final UUID RCA_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000c001");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Mock private TenantService tenants;
    @Mock private ReportRepository reportRepo;
    @Mock private HealthQueryService healthQueries;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private AlertLifecycleEventRepository alertEventRepo;
    @Mock private AlertPolicyRepository policyRepo;
    @Mock private IncidentRepository incidentRepo;
    @Mock private RcaRepository rcaRepo;

    private ReportingService service;

    @Test
    void missingMandatoryLogoFailsInsteadOfInventingBranding() {
        DomainException missing = assertThrows(DomainException.class,
                () -> ReportRenderer.requireGovernedLogo(null));
        assertEquals("REPORT_BRANDING_UNAVAILABLE", missing.getCode());
        assertThrows(DomainException.class, () -> ReportRenderer.requireGovernedLogo(new byte[0]));
    }

    @BeforeEach
    void setUp() {
        service = new ReportingService(
                tenants, reportRepo, healthQueries, alertRepo, alertEventRepo,
                policyRepo, incidentRepo, rcaRepo, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void rejectsUnsupportedReportFormat() {
        DomainException ex = assertThrows(DomainException.class,
                () -> service.createDefinition(TENANT, "bad", "HEALTH_SUMMARY", Map.of(), Map.of(), "XLSX", null));
        assertEquals("UNSUPPORTED_FORMAT", ex.getCode());
    }

    @Test
    void executesExecutivePdfReportWithAmrudAiBrandingAndRealMetrics() {
        ReportDefinition def = service.createDefinition(
                TENANT, "Executive Operational Report", "OPERATIONAL_EXECUTIVE",
                Map.of(), Map.of(), "PDF", null);
        when(reportRepo.findDefinition(TENANT, def.reportDefId())).thenReturn(Optional.of(def));

        when(healthQueries.summary(eq(TENANT), any(), any(), any(), any(), any()))
                .thenReturn(new HealthSummaryDto(
                        TENANT.toString(), "DEGRADED", Map.of("UP", 1L, "DEGRADED", 1L), List.of(),
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(healthQueries.grid(eq(TENANT), any(), any(), any(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new HealthGridPage(
                        List.of(
                                new HealthGridItemDto(ENTITY_1.toString(), "core-rtr-01", "UP", 0, 0, "HEALTHY", "FRESH"),
                                new HealthGridItemDto(ENTITY_2.toString(), "edge-sw-02", "DEGRADED", 1, 1, "HEALTHY", "FRESH")
                        ),
                        null, PageResult.MAX_LIMIT, false,
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));

        AlertCurrent alert = new AlertCurrent(
                ALERT_1, TENANT, "k1", ENTITY_2, POLICY_1, 1, "DEGRADED", "MAJOR", "HIGH",
                "RESOLVED", "alice", "alice", NOW.minusSeconds(300), List.of("FLAPPING"),
                3, NOW.minusSeconds(600), NOW.minusSeconds(60), "evidence:1", INC_1, 3L,
                NOW.minusSeconds(600), NOW.minusSeconds(60));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(List.of(alert));
        when(alertEventRepo.listByTenant(eq(TENANT), anyInt()))
                .thenReturn(List.of(new AlertLifecycleEvent(
                        UUID.randomUUID(), TENANT, ALERT_1, 2L, "ACKNOWLEDGED", "RESOLVED",
                        "USER", "alice", "cleared", Map.of(), NOW.minusSeconds(120))));
        when(policyRepo.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong()))
                .thenReturn(List.of(new AlertPolicy(
                        POLICY_1, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice")));
        when(policyRepo.countEvaluatedStates(TENANT)).thenReturn(2L);

        Incident inc = new Incident(
                INC_1, TENANT, "root:" + ENTITY_2, "Edge degradation", "RESOLVED", "P2",
                "alice", Map.of(), "CONCLUDED", "NONE", NOW.minusSeconds(600),
                NOW.minusSeconds(100), null, null, 2L, NOW.minusSeconds(600), NOW.minusSeconds(100));
        when(incidentRepo.listByTenant(eq(TENANT), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(List.of(inc));

        RcaInvestigation inv = new RcaInvestigation(RCA_1, TENANT, INC_1, "CONCLUDED", 1, 1L, NOW, NOW);
        RcaRevision rev = new RcaRevision(
                RCA_1, TENANT, 1, "CONCLUDED", Map.of("entityId", ENTITY_2.toString()), "HIGH",
                List.of(), List.of("evidence:1"), List.of(), List.of(), List.of(),
                "ag-deterministic-rca-1.0", "rules-p22-v1", new byte[]{1, 2}, NOW);
        when(rcaRepo.listInvestigations(eq(TENANT), anyInt())).thenReturn(List.of(inv));
        when(rcaRepo.listRevisions(TENANT, RCA_1)).thenReturn(List.of(rev));

        ReportingService.ReportRunExecution exec = service.executeRun(
                TENANT, def.reportDefId(), 1, NOW.minusSeconds(3600), NOW, null, null, null, "alice");

        // Historical availability cannot be established from a current health snapshot.
        assertEquals("PARTIAL", exec.run().state());
        assertEquals("PARTIAL_EVIDENCE_COVERAGE", exec.run().failureCode());
        assertEquals("CURRENT_SNAPSHOT_ONLY", exec.run().quality().get("availabilityEvidenceMode"));
        assertEquals("PDF", exec.artifact().format());
        assertEquals(300, ((Number) exec.run().quality().get("mttaSampleCount")).intValue() == 1 ? 300 : -1);
        assertEquals(1, exec.run().quality().get("alertMttrSampleCount"));
        assertEquals(1, exec.run().quality().get("incidentMttrSampleCount"));

        String pdfText = new String(exec.artifact().payloadBytes(), StandardCharsets.US_ASCII);
        assertTrue(pdfText.startsWith("%PDF-1.4"));
        assertTrue(pdfText.contains("AmrudAi | Operational Intelligence Report"));
        assertTrue(pdfText.contains("/Subtype /Image"));
        assertTrue(pdfText.contains("/Im1 Do"));
        assertTrue(pdfText.contains("%%EOF"));
        verify(reportRepo).insertRun(any());
        verify(reportRepo).insertArtifact(any());
    }

    @Test
    void availabilityAndResponseNeverFabricateWhenNoDataOrZeroCohort() {
        ReportDefinition def = service.createDefinition(
                TENANT, "Availability CSV", "AVAILABILITY", Map.of(), Map.of(), "CSV", null);
        when(reportRepo.findDefinition(TENANT, def.reportDefId())).thenReturn(Optional.of(def));

        when(healthQueries.summary(eq(TENANT), any(), any(), any(), any(), any()))
                .thenReturn(new HealthSummaryDto(
                        TENANT.toString(), "NO_DATA", Map.of("NO_DATA", 2L), List.of(),
                        new HealthDataQuality("NONE", "PARTIAL_TELEMETRY_COVERAGE", NOW.toString(), null, "MISSING")));
        when(healthQueries.grid(eq(TENANT), any(), any(), any(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new HealthGridPage(
                        List.of(
                                new HealthGridItemDto(ENTITY_1.toString(), "r1", "NO_DATA", 0, 0, "UNKNOWN", "MISSING"),
                                new HealthGridItemDto(ENTITY_2.toString(), "r2", "STALE", 0, 0, "OFFLINE", "STALE")
                        ),
                        null, PageResult.MAX_LIMIT, false,
                        new HealthDataQuality("NONE", "PARTIAL_TELEMETRY_COVERAGE", NOW.toString(), null, "MISSING")));

        ReportingService.ReportRunExecution exec = service.executeRun(
                TENANT, def.reportDefId(), 1, NOW.minusSeconds(3600), NOW, null, null, null, "alice");

        assertEquals("PARTIAL", exec.run().state());
        assertEquals("CSV", exec.artifact().format());
        assertEquals(0, exec.run().quality().get("availabilityMeasuredEntities"));
        assertEquals(2, exec.run().quality().get("availabilityUnevaluatedEntities"));
        assertEquals("CURRENT_SNAPSHOT_ONLY", exec.run().quality().get("availabilityEvidenceMode"));

        String csv = new String(exec.artifact().payloadBytes(), StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("section,item,scope,value,status,quality_or_coverage,detail"));
        assertTrue(csv.contains("UNEVALUATED"));
        assertTrue(csv.contains("evidence_mode=CURRENT_SNAPSHOT_ONLY"));
        assertFalse(csv.contains("AmrudAi")); // CSV contains tabular data only, no branding fluff
        assertFalse(csv.contains("100.00%"));
    }

    @Test
    void expiredArtifactDownloadFailsWithArtifactExpiredAndStaleUpdateFails() {
        UUID runId = UUID.randomUUID();
        ReportRun run = new ReportRun(
                runId, TENANT, UUID.randomUUID(), 1, null, null, "alice",
                "SUCCEEDED", Map.of(), null, null, 1L, NOW.minusSeconds(3600), NOW.minusSeconds(3600));
        ReportArtifact expired = new ReportArtifact(
                UUID.randomUUID(), TENANT, runId, "PDF", new byte[]{1}, 10L, "db://x",
                new byte[]{1}, null, "AVAILABLE", NOW.minusSeconds(10), NOW.minusSeconds(3600));

        when(reportRepo.findRun(TENANT, runId)).thenReturn(Optional.of(run));
        when(reportRepo.findArtifactByRun(TENANT, runId)).thenReturn(Optional.of(expired));

        DomainException ex = assertThrows(DomainException.class, () -> service.downloadArtifact(TENANT, runId));
        assertEquals("ARTIFACT_EXPIRED", ex.getCode());

        ReportDefinition def = new ReportDefinition(
                UUID.randomUUID(), TENANT, "r", "HEALTH_SUMMARY", Map.of(), Map.of(),
                "PDF", null, 1, 3L, NOW, NOW);
        when(reportRepo.findDefinition(TENANT, def.reportDefId())).thenReturn(Optional.of(def));
        DomainException stale = assertThrows(DomainException.class,
                () -> service.updateDefinition(TENANT, def.reportDefId(), 2L, "r2", null, null, null, null));
        assertEquals("STALE_VERSION", stale.getCode());
        assertNotNull(def.reportDefId());
    }

    @Test
    void scheduledOccurrenceIsIdempotentAndRevokedArtifactThrowsExpired() {
        ReportDefinition def = service.createDefinition(
                TENANT, "Daily SLA", "HEALTH_SUMMARY", Map.of(), Map.of(), "CSV", null);
        ReportObligation ob = new ReportObligation(
                UUID.randomUUID(), TENANT, def.reportDefId(), "FREQ=DAILY", "UTC",
                List.of(), "ARTIFACT_ONLY", "ACTIVE", "alice", 1L, NOW, NOW);
        Instant plannedAt = Instant.parse("2026-12-07T00:00:00Z");

        when(reportRepo.findDefinition(TENANT, def.reportDefId())).thenReturn(Optional.of(def));
        when(healthQueries.summary(eq(TENANT), any(), any(), any(), any(), any()))
                .thenReturn(new HealthSummaryDto(
                        TENANT.toString(), "UP", Map.of("UP", 1L), List.of(),
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(healthQueries.grid(eq(TENANT), any(), any(), any(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new HealthGridPage(List.of(), null, PageResult.MAX_LIMIT, false,
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));

        when(reportRepo.findRunByObligationAndPlannedAt(TENANT, ob.obligationId(), plannedAt))
                .thenReturn(Optional.empty());
        when(reportRepo.insertRunIfAbsent(any())).thenReturn(true);
        Optional<ReportingService.ReportRunExecution> first = service.executeScheduledOccurrence(
                TENANT, ob, plannedAt, "op-intel-scheduler");
        assertTrue(first.isPresent());
        ReportRun existingRun = first.get().run();
        ReportArtifact existingArt = first.get().artifact();
        verify(reportRepo).insertRunIfAbsent(existingRun);

        // Second execution for same (tenant, obligation, plannedAt) returns existing run without re-inserting
        when(reportRepo.findRunByObligationAndPlannedAt(TENANT, ob.obligationId(), plannedAt))
                .thenReturn(Optional.of(existingRun));
        when(reportRepo.findArtifactByRun(TENANT, existingRun.runId()))
                .thenReturn(Optional.of(existingArt));
        Optional<ReportingService.ReportRunExecution> second = service.executeScheduledOccurrence(
                TENANT, ob, plannedAt, "op-intel-scheduler");
        assertTrue(second.isPresent());
        assertEquals(existingRun.runId(), second.get().run().runId());
        verify(reportRepo, org.mockito.Mockito.times(1)).insertRunIfAbsent(any());

        // Revoking artifact marks REVOKED and subsequent download fails with ARTIFACT_EXPIRED
        ReportArtifact revoked = new ReportArtifact(
                existingArt.artifactId(), TENANT, existingRun.runId(), existingArt.format(),
                existingArt.checksum(), existingArt.sizeBytes(), existingArt.storageRef(),
                existingArt.payloadBytes(), existingArt.brandingRef(), "REVOKED",
                existingArt.expiresAt(), NOW);
        when(reportRepo.findRun(TENANT, existingRun.runId())).thenReturn(Optional.of(existingRun));
        when(reportRepo.findArtifactByRun(TENANT, existingRun.runId()))
                .thenReturn(Optional.of(existingArt))
                .thenReturn(Optional.of(revoked))
                .thenReturn(Optional.of(revoked));
        ReportArtifact revokeResult = service.revokeArtifact(TENANT, existingRun.runId());
        assertEquals("REVOKED", revokeResult.state());
        verify(reportRepo).updateArtifactState(TENANT, existingRun.runId(), "REVOKED");
        DomainException dlEx = assertThrows(DomainException.class, () -> service.downloadArtifact(TENANT, existingRun.runId()));
        assertEquals("ARTIFACT_EXPIRED", dlEx.getCode());
    }

    @Test
    void enforcesBrandingAllowlistScopeAndPeriodFilteringAndCsvFormulaNeutralization() {
        DomainException badBrand = assertThrows(DomainException.class,
                () -> service.createDefinition(TENANT, "Spoofed", "HEALTH_SUMMARY",
                        Map.of(), Map.of(), "PDF", "UnlicensedBankBrand"));
        assertEquals("VALIDATION_FAILED", badBrand.getCode());
        DomainException unentitledPrefix = assertThrows(DomainException.class,
                () -> service.createDefinition(TENANT, "Self-Asserted White-Label", "HEALTH_SUMMARY",
                        Map.of(), Map.of(), "PDF", "licensed:CustomBrand"));
        assertEquals("VALIDATION_FAILED", unentitledPrefix.getCode());

        UUID siteA = UUID.randomUUID();
        ReportDefinition scopedDef = service.createDefinition(
                TENANT, "Site Scoped Response", "RESPONSE_RESOLUTION",
                Map.of("siteId", siteA.toString()), Map.of(), "CSV", null);
        when(reportRepo.findDefinition(TENANT, scopedDef.reportDefId())).thenReturn(Optional.of(scopedDef));

        when(healthQueries.grid(eq(TENANT), eq(siteA.toString()), any(), any(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new HealthGridPage(
                        List.of(new HealthGridItemDto(ENTITY_1.toString(), "=cmd|' /C calc'!A0", "DEGRADED", 1, 0, "HEALTHY", "FRESH")),
                        null, PageResult.MAX_LIMIT, false,
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));

        AlertCurrent inScopeAndWindow = new AlertCurrent(
                ALERT_1, TENANT, "k1", ENTITY_1, POLICY_1, 1, "DEGRADED", "MAJOR", "HIGH",
                "ACKNOWLEDGED", "alice", "alice", NOW.minusSeconds(120), List.of(),
                1, NOW.minusSeconds(300), NOW.minusSeconds(60), "evidence:1", null, 2L, NOW.minusSeconds(300), NOW);
        AlertCurrent outOfScopeEntity = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k2", ENTITY_2, POLICY_1, 1, "DOWN", "CRITICAL", "HIGH",
                "ACKNOWLEDGED", "alice", "alice", NOW.minusSeconds(100), List.of(),
                1, NOW.minusSeconds(200), NOW.minusSeconds(60), "evidence:2", null, 2L, NOW.minusSeconds(200), NOW);
        AlertCurrent outOfPeriod = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k3", ENTITY_1, POLICY_1, 1, "DEGRADED", "MINOR", "HIGH",
                "ACKNOWLEDGED", "alice", "alice", NOW.minusSeconds(7000), List.of(),
                1, NOW.minusSeconds(8000), NOW.minusSeconds(7200), "evidence:3", null, 2L, NOW.minusSeconds(8000), NOW);
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), anyInt(), eq(0L)))
                .thenReturn(List.of(inScopeAndWindow, outOfScopeEntity, outOfPeriod));
        when(incidentRepo.listByTenant(eq(TENANT), any(), any(), any(), anyInt(), eq(0L)))
                .thenReturn(List.of());
        when(alertEventRepo.listByTenant(eq(TENANT), anyInt())).thenReturn(List.of());

        ReportingService.ReportRunExecution exec = service.executeRun(
                TENANT, scopedDef.reportDefId(), 1, NOW.minusSeconds(3600), NOW, null, null, null, "alice");
        assertEquals(1, exec.run().quality().get("mttaSampleCount")); // excludes ENTITY_2 and 2h-old alert

        ReportRenderer.RenderedReport formulaCsv = ReportRenderer.render(
                "CSV", "Formula Test", "HEALTH_SUMMARY", TENANT.toString(), null, NOW.toString(), "partial=false",
                List.of(new ReportRenderer.ReportRow("HEALTH", "=HYPERLINK(\"http://evil\")", "s", "-5.25%", "UP", "+1", "@cmd")));
        String csv = new String(formulaCsv.payload(), StandardCharsets.UTF_8);
        assertTrue(csv.contains("'=HYPERLINK"));
        assertTrue(csv.contains("'+1"));
        assertTrue(csv.contains("'@cmd"));
        assertTrue(csv.contains(",-5.25%,"));

        // OI3-RPT-02: zero-incident window must NOT fall back to older tenant RCA investigations
        ReportDefinition rcaDef = service.createDefinition(
                TENANT, "RCA Window", "RCA_EVIDENCE", Map.of(), Map.of(), "PDF", null);
        when(reportRepo.findDefinition(TENANT, rcaDef.reportDefId())).thenReturn(Optional.of(rcaDef));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), anyInt(), eq(0L)))
                .thenReturn(List.of());
        when(incidentRepo.listByTenant(eq(TENANT), any(), any(), any(), anyInt(), eq(0L)))
                .thenReturn(List.of(new Incident(UUID.randomUUID(), TENANT, "root:old", "Old Incident",
                        "CLOSED", "P2", null, Map.of(), "CONCLUDED", "HIGH",
                        NOW.minusSeconds(10_000), NOW.minusSeconds(9_000), null, null, 1L,
                        NOW.minusSeconds(10_000), NOW.minusSeconds(9_000))));
        when(rcaRepo.listInvestigations(eq(TENANT), anyInt()))
                .thenReturn(List.of(new RcaInvestigation(UUID.randomUUID(), TENANT, UUID.randomUUID(),
                        "CONCLUDED", 1, 1L, NOW.minusSeconds(9_500), NOW.minusSeconds(9_500))));
        ReportingService.ReportRunExecution emptyRcaWindow = service.executeRun(
                TENANT, rcaDef.reportDefId(), 1, NOW.minusSeconds(3600), NOW, null, null, null, "alice");
        assertEquals(0, emptyRcaWindow.run().quality().get("rcaInvestigationCount"));
    }

    @Test
    void embedsFlightRecorderAndValueCompressionWhenRecorderWired() {
        IncidentFlightRecorderService frMock = org.mockito.Mockito.mock(IncidentFlightRecorderService.class);
        ReportingService wiredService = new ReportingService(
                tenants, reportRepo, healthQueries, alertRepo, alertEventRepo, policyRepo,
                incidentRepo, rcaRepo, new OperationalValueAnalyticsService(), frMock,
                Clock.fixed(NOW, ZoneOffset.UTC));
        ReportDefinition def = wiredService.createDefinition(
                TENANT, "RCA + Value CSV", "OPERATIONAL_EXECUTIVE", Map.of(), Map.of(), "CSV", null);
        when(reportRepo.findDefinition(TENANT, def.reportDefId())).thenReturn(Optional.of(def));
        when(healthQueries.summary(eq(TENANT), any(), any(), any(), any(), any()))
                .thenReturn(new HealthSummaryDto(
                        TENANT.toString(), "UP", Map.of("UP", 1L), List.of(),
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(healthQueries.grid(eq(TENANT), any(), any(), any(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new HealthGridPage(List.of(), null, PageResult.MAX_LIMIT, false,
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(policyRepo.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(List.of());
        Incident inc = new Incident(
                INC_1, TENANT, "root:" + ENTITY_1, "Switch issue", "RESOLVED", "P2", "alice",
                Map.of(), "CONCLUDED", "NONE", NOW.minusSeconds(600), NOW.minusSeconds(120),
                null, null, 2L, NOW.minusSeconds(600), NOW.minusSeconds(120));
        when(incidentRepo.listByTenant(eq(TENANT), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(List.of(inc));
        when(incidentRepo.listEvents(TENANT, INC_1)).thenReturn(List.of(new IncidentEvent(
                UUID.randomUUID(), TENANT, INC_1, 1L, "ACKNOWLEDGED", "alice", "ack", Map.of(), NOW.minusSeconds(540))));
        when(rcaRepo.listInvestigations(eq(TENANT), anyInt())).thenReturn(List.of());
        when(alertEventRepo.listByTenant(eq(TENANT), anyInt())).thenReturn(List.of());
        when(frMock.captureIncidentWindow(TENANT, INC_1, "REPORT", "reporting-service"))
                .thenReturn(new IncidentFlightRecorderBundle(
                        UUID.randomUUID(), TENANT, INC_1, "REPORT", "reporting-service",
                        NOW.minusSeconds(1500), NOW.plusSeconds(780), "PARTIAL", 85,
                        List.of("external_change_intelligence:PORT_UNATTACHED"),
                        inc, List.of(), List.of(), List.of(), List.of(), List.of(),
                        Map.of(), List.of(), null, List.of(), List.of(), List.of(), NOW));

        ReportingService.ReportRunExecution exec = wiredService.executeRun(
                TENANT, def.reportDefId(), 1, NOW.minusSeconds(3600), NOW, null, null, null, "alice");
        String csv = new String(exec.artifact().payloadBytes(), StandardCharsets.UTF_8);
        assertTrue(csv.contains("VALUE_NOISE_REDUCTION"));
        assertTrue(csv.contains("FLIGHT_RECORDER"));
        assertTrue(csv.contains("completeness=85%"));
        assertEquals(1, exec.run().quality().get("flightRecorderIncidentCount"));
    }

    @Test
    void marksPartialAndTruncatedWhenFlightRecorderExceedsTenIncidentCap() {
        IncidentFlightRecorderService frMock = org.mockito.Mockito.mock(IncidentFlightRecorderService.class);
        ReportingService wiredService = new ReportingService(
                tenants, reportRepo, healthQueries, alertRepo, alertEventRepo, policyRepo,
                incidentRepo, rcaRepo, new OperationalValueAnalyticsService(), frMock,
                Clock.fixed(NOW, ZoneOffset.UTC));
        ReportDefinition def = wiredService.createDefinition(
                TENANT, "Exec Cap Test", "OPERATIONAL_EXECUTIVE", Map.of(), Map.of(), "CSV", null);
        when(reportRepo.findDefinition(TENANT, def.reportDefId())).thenReturn(Optional.of(def));
        when(healthQueries.summary(eq(TENANT), any(), any(), any(), any(), any()))
                .thenReturn(new HealthSummaryDto(
                        TENANT.toString(), "UP", Map.of("UP", 1L), List.of(),
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(healthQueries.grid(eq(TENANT), any(), any(), any(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new HealthGridPage(List.of(), null, PageResult.MAX_LIMIT, false,
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(policyRepo.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(List.of());

        java.util.List<Incident> twelveIncidents = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            UUID incId = UUID.randomUUID();
            Incident inc = new Incident(
                    incId, TENANT, "root:" + ENTITY_1 + ":" + i, "Incident " + i, "RESOLVED", "P2",
                    "alice", Map.of(), "CONCLUDED", "NONE", NOW.minusSeconds(600), NOW.minusSeconds(120),
                    null, null, 2L, NOW.minusSeconds(600), NOW.minusSeconds(120));
            twelveIncidents.add(inc);
            when(incidentRepo.listEvents(TENANT, incId)).thenReturn(List.of());
            if (i < 10) {
                when(frMock.captureIncidentWindow(TENANT, incId, "REPORT", "reporting-service"))
                        .thenReturn(new IncidentFlightRecorderBundle(
                                UUID.randomUUID(), TENANT, incId, "REPORT", "reporting-service",
                                NOW.minusSeconds(1500), NOW.plusSeconds(780), "COMPLETE", 100, List.of(),
                                inc, List.of(), List.of(), List.of(), List.of(), List.of(),
                                Map.of(), List.of(), null, List.of(), List.of(), List.of(), NOW));
            }
        }
        when(incidentRepo.listByTenant(eq(TENANT), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(twelveIncidents);
        when(rcaRepo.listInvestigations(eq(TENANT), anyInt())).thenReturn(List.of());
        when(alertEventRepo.listByTenant(eq(TENANT), anyInt())).thenReturn(List.of());

        ReportingService.ReportRunExecution exec = wiredService.executeRun(
                TENANT, def.reportDefId(), 1, NOW.minusSeconds(3600), NOW, null, null, null, "alice");
        assertEquals("PARTIAL", exec.run().state());
        assertEquals(Boolean.TRUE, exec.run().quality().get("truncated"));
        assertEquals(Boolean.TRUE, exec.run().quality().get("dataTruncated"));
        assertEquals(10, exec.run().quality().get("flightRecorderIncidentCount"));
        assertEquals(Boolean.TRUE, exec.run().quality().get("flightRecorderTruncated"));
    }
}
