package com.platform.core.security.http;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.platform.core.api.AlertController;
import com.platform.core.api.AlertPolicyController;
import com.platform.core.api.IncidentAndRcaController;
import com.platform.core.api.MaintenanceWindowController;
import com.platform.core.api.OperationalIntelligenceController;
import com.platform.core.api.ReportingController;
import com.platform.core.api.SuppressionRuleController;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertGenerationService;
import com.platform.core.domain.alert.AlertLifecycleService;
import com.platform.core.domain.alert.AlertPolicyService;
import com.platform.core.domain.alert.AlertQueryService;
import com.platform.core.domain.alert.SuppressionRule;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentCorrelationService;
import com.platform.core.domain.incident.IncidentFlightRecorderBundle;
import com.platform.core.domain.incident.IncidentFlightRecorderService;
import com.platform.core.domain.incident.RcaEngineService;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.intelligence.OperationalIntelligencePipelineService;
import com.platform.core.domain.intelligence.OperationalIntelligenceScheduleState;
import com.platform.core.domain.reporting.ReportArtifact;
import com.platform.core.domain.reporting.ReportDefinition;
import com.platform.core.domain.reporting.ReportRenderer;
import com.platform.core.domain.reporting.ReportRun;
import com.platform.core.domain.reporting.ReportingService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.SuppressionRuleRepository;
import com.platform.core.security.authorization.Permission;
import com.platform.core.security.authorization.PermissionGrant;
import com.platform.core.security.authorization.PermissionGrantDirectory;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.ResourceScope;
import com.platform.core.security.authorization.ResourceType;
import com.platform.core.security.identity.DirectoryIdentityResolver;
import com.platform.core.security.identity.IdentityDirectory;
import com.platform.core.security.identity.IdentityProviderType;
import com.platform.core.security.identity.IdentityResolver;
import com.platform.core.security.identity.PlatformSubject;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = OperationalIntelligenceWebMvcTest.TestApplication.class)
@AutoConfigureMockMvc
class OperationalIntelligenceWebMvcTest {

    private static final String ISSUER = "https://idp.platform.test/realms/platform";
    private static final String AUDIENCE = "platform-core-api";
    private static final String PROVIDER = "platform-oidc";
    private static final KeyPair KEY_PAIR = rsaKeyPair();
    private static final UUID SUBJECT_ADMIN = UUID.fromString("018f0e0a-0000-7000-8000-0000000000ab");
    private static final UUID SUBJECT_READER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000ac");
    private static final UUID SUBJECT_ACK_ONLY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000ad");
    private static final UUID SUBJECT_CLOSE_ONLY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000ae");
    private static final UUID SUBJECT_INC_READ_ONLY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000af");
    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ALERT_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000c01");
    private static final UUID INC_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000d001");
    private static final UUID RCA_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000e001");
    private static final UUID DEF_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000f101");
    private static final UUID RUN_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000f201");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Autowired private MockMvc mockMvc;

    @MockBean private AlertQueryService alertQueryService;
    @MockBean private AlertLifecycleService alertLifecycleService;
    @MockBean private AlertPolicyService alertPolicyService;
    @MockBean private AlertGenerationService alertGenerationService;
    @MockBean private IncidentCorrelationService incidentService;
    @MockBean private RcaEngineService rcaService;
    @MockBean private IncidentFlightRecorderService flightRecorderService;
    @MockBean private ReportingService reportingService;
    @MockBean private OperationalIntelligencePipelineService pipelineService;
    @MockBean private TenantService tenantService;
    @MockBean private SuppressionRuleRepository suppressionRuleRepository;
    @MockBean private IncidentRepository incidentRepository;

    @Test
    void alertAcknowledgeHonorsIfMatchEtagAndRejectsUnauthorizedReader() throws Exception {
        AlertCurrent acked = new AlertCurrent(
                ALERT_1, TENANT_A, "k", UUID.randomUUID(), UUID.randomUUID(), 1,
                "DEGRADED", "MAJOR", "HIGH", "ACKNOWLEDGED", null, "op-admin", NOW,
                List.of(), 1, NOW, NOW, "ev:1", null, 2L, NOW, NOW);
        when(alertLifecycleService.acknowledge(eq(TENANT_A), eq(ALERT_1), eq(1L), eq(SUBJECT_ADMIN.toString()), any()))
                .thenReturn(acked);

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT_1 + ":acknowledge")
                        .header("Authorization", "Bearer " + signedJwt("reader"))
                        .header("If-Match", "\"1\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"checking\"}"))
                .andExpect(status().isNotFound()); // concealed authz deny

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT_1 + ":acknowledge")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .header("If-Match", "\"1\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"checking\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.lifecycleState").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.version").value(2));

        // Strict H3 If-Match validation: missing precondition or conflicting header/body fails with 400 VALIDATION_FAILED
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT_1 + ":acknowledge")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"missing precondition\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT_1 + ":acknowledge")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .header("If-Match", "\"2\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":1,\"note\":\"mismatch\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT_1 + ":acknowledge")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .header("If-Match", "*")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"wildcard\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // B1: Header-only If-Match succeeds on incident AssignReq when JSON expectedVersion is omitted
        Incident assigned = new Incident(
                INC_1, TENANT_A, "root:1", "Incident", "OPEN", "P1", "noc-1",
                Map.of(), "PENDING", "NONE", NOW, null, null, null, 2L, NOW, NOW);
        when(incidentService.assign(eq(TENANT_A), eq(INC_1), eq(1L), eq("noc-1"), eq(SUBJECT_ADMIN.toString()), eq("triage")))
                .thenReturn(assigned);
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + ":assign")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .header("If-Match", "\"1\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assigneeRef\":\"noc-1\",\"reason\":\"triage\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.version").value(2));

        // S4: Missing precondition on incident NoteReq or suppression-rules:enable fails closed
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + ":note")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"no version\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        UUID ruleId = UUID.fromString("018f0e0a-0000-7000-8000-000000009901");
        when(suppressionRuleRepository.findByTenantAndId(TENANT_A, ruleId))
                .thenReturn(Optional.of(new SuppressionRule(ruleId, TENANT_A, "dep", "DEPENDENCY", Map.of(), Map.of(), false, 1L, NOW, NOW)));
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/suppression-rules/" + ruleId + ":enable")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void rcaRerunReturnsAcceptedAndReportingStreamsPdfWithSha256() throws Exception {
        RcaRevision rev = new RcaRevision(
                RCA_1, TENANT_A, 2, "INCONCLUSIVE", Map.of("summary", "missing"), "UNKNOWN",
                List.of(), List.of("ev:1"), List.of(), List.of("collector:1"), List.of(),
                "ag-deterministic-rca-1.0", "rules-p22-v1", new byte[]{1, 2}, NOW);
        RcaEngineService.ManualRcaPrefetch rerunPrefetch = new RcaEngineService.ManualRcaPrefetch(
                INC_1, NOW, Set.of(), Map.of(), null, List.of());
        when(rcaService.prefetchManualRcaByRcaId(TENANT_A, RCA_1)).thenReturn(rerunPrefetch);
        when(rcaService.evaluateManualRcaWithPrefetched(eq(TENANT_A), eq(INC_1), any(), eq(rerunPrefetch)))
                .thenReturn(rev);

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/rca/" + RCA_1 + ":rerun")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isAccepted())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.outcome").value("INCONCLUSIVE"));

        // OI-CUM-02 / OI14-R1: manual HTTP endpoints must use external prefetch + locked revalidation, never old in-lock entrypoints.
        when(rcaService.prefetchManualIncidentRca(TENANT_A, INC_1)).thenReturn(rerunPrefetch);
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/rca:evaluate")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("INCONCLUSIVE"));

        when(rcaService.prefetchManualIncidentRca(TENANT_A, INC_1))
                .thenThrow(new DomainException("ALERT_STORE_UNAVAILABLE", "Telemetry store unavailable"));
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/rca:evaluate")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ALERT_STORE_UNAVAILABLE"));

        org.mockito.Mockito.doReturn(rerunPrefetch).when(rcaService).prefetchManualIncidentRca(TENANT_A, INC_1);
        when(rcaService.evaluateManualRcaWithPrefetched(eq(TENANT_A), eq(INC_1), any(), eq(rerunPrefetch)))
                .thenThrow(new DomainException("RESOURCE_CONFLICT", "Service membership changed after telemetry prefetch"));
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/rca:evaluate")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESOURCE_CONFLICT"));

        verify(rcaService, never()).rerunByRcaId(any(), any(), any());
        verify(rcaService, never()).evaluateIncidentRca(any(), any(), any());

        var rendered = ReportRenderer.render(
                "PDF", "Executive Report", "OPERATIONAL_EXECUTIVE",
                TENANT_A.toString(), null, NOW.toString(), "partial=false",
                List.of(new ReportRenderer.ReportRow("HEALTH", "Core Router", "r1", "UP", "UP", "FULL", "")));
        ReportArtifact artifact = new ReportArtifact(
                UUID.randomUUID(), TENANT_A, RUN_1, "PDF", rendered.sha256(),
                rendered.payload().length, "db://art", rendered.payload(), null, "AVAILABLE",
                NOW.plusSeconds(3600), NOW);
        when(reportingService.downloadArtifact(TENANT_A, RUN_1)).thenReturn(artifact);

        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/report-runs/" + RUN_1 + "/artifact")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andExpect(header().string("X-Content-SHA256", ReportingService.hex(rendered.sha256())));

        when(reportingService.downloadArtifact(TENANT_A, RUN_1))
                .thenThrow(new DomainException("ARTIFACT_EXPIRED", "Report artifact has expired"));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/report-runs/" + RUN_1 + "/artifact")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("ARTIFACT_EXPIRED"));
    }

    @Test
    void bulkActionEnforcesPerActionPermissionAndRejectsGenericAlertsAckEscalation() throws Exception {
        when(alertLifecycleService.bulkAction(eq(TENANT_A), any(), eq("ACKNOWLEDGE"), any(), any(), any()))
                .thenReturn(List.of(new AlertLifecycleService.BulkItemResult(ALERT_1.toString(), "APPLIED", null, 2L)));
        when(alertLifecycleService.bulkAction(eq(TENANT_A), any(), eq("CLOSE"), any(), any(), any()))
                .thenReturn(List.of(new AlertLifecycleService.BulkItemResult(ALERT_1.toString(), "APPLIED", null, 3L)));

        // ack-only caller may bulk ACKNOWLEDGE, but MUST be denied (403) when requesting CLOSE or ASSIGN
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts:bulk-action")
                        .header("Authorization", "Bearer " + signedJwt("ack-only"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"alertId\":\"" + ALERT_1 + "\",\"expectedVersion\":1}],\"action\":\"ACKNOWLEDGE\",\"reason\":\"ok\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$[0].result").value("APPLIED"));

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts:bulk-action")
                        .header("Authorization", "Bearer " + signedJwt("ack-only"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"alertId\":\"" + ALERT_1 + "\",\"expectedVersion\":1}],\"action\":\"CLOSE\",\"reason\":\"escalate\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_AUTHORIZED"));

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts:bulk-action")
                        .header("Authorization", "Bearer " + signedJwt("ack-only"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"alertId\":\"" + ALERT_1 + "\",\"expectedVersion\":1}],\"action\":\"ASSIGN\",\"assigneeRef\":\"noc-2\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_AUTHORIZED"));

        // close-only caller (without alerts.ack) may bulk CLOSE, but is denied on ACKNOWLEDGE
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts:bulk-action")
                        .header("Authorization", "Bearer " + signedJwt("close-only"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"alertId\":\"" + ALERT_1 + "\",\"expectedVersion\":1}],\"action\":\"CLOSE\",\"reason\":\"resolved\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$[0].result").value("APPLIED"));

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/alerts:bulk-action")
                        .header("Authorization", "Bearer " + signedJwt("close-only"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"alertId\":\"" + ALERT_1 + "\",\"expectedVersion\":1}],\"action\":\"ACKNOWLEDGE\",\"reason\":\"try\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_AUTHORIZED"));
    }

    @Test
    void maintenancePreviewPipelineEndpointsAndArtifactRevokeDispatchCleanly() throws Exception {
        when(alertLifecycleService.listMaintenanceWindows(TENANT_A, null)).thenReturn(List.of());
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/maintenance-windows:preview")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope\":{\"scopeKind\":\"TENANT\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.affectedCount").value(0));

        when(pipelineService.getStatus(TENANT_A)).thenReturn(
                com.platform.core.domain.intelligence.OperationalIntelligenceScheduleState.idle(TENANT_A));
        when(pipelineService.runTenantCycle(TENANT_A, true)).thenReturn(
                new com.platform.core.domain.intelligence.OperationalIntelligencePipelineService.PipelineCycleResult(
                        TENANT_A, "SUCCEEDED", 2, 1, 1, 1, 0, NOW));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/operational-intelligence/status")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastStatus").value("IDLE"));

        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/operational-intelligence:run")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.policiesEvaluated").value(2));

        ReportArtifact revoked = new ReportArtifact(
                UUID.randomUUID(), TENANT_A, RUN_1, "PDF", new byte[]{1, 2},
                10L, "db://art", new byte[]{1}, null, "REVOKED", NOW.plusSeconds(3600), NOW);
        when(reportingService.revokeArtifact(TENANT_A, RUN_1)).thenReturn(revoked);
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/report-runs/" + RUN_1 + "/artifact:revoke")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("REVOKED"));

        // OI6-03: Tenant status uses strictly tenant-scoped observability & trigger flag; cross-tenant denied
        UUID tenantB = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b2");
        when(pipelineService.getStatus(TENANT_A)).thenReturn(OperationalIntelligenceScheduleState.idle(TENANT_A));
        when(pipelineService.isTenantTelemetryTriggerPending(TENANT_A)).thenReturn(false);
        when(pipelineService.getTenantSelfObservabilitySnapshot(TENANT_A)).thenReturn(Map.of(
                "cyclesStarted", 0L, "cyclesSucceeded", 0L, "cyclesPartial", 0L,
                "cyclesFailed", 0L, "prefetchDriftRetries", 0L, "overflowTelemetryTriggers", 0L,
                "lastCycleDurationMs", 0L));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/operational-intelligence/status")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(TENANT_A.toString()))
                .andExpect(jsonPath("$.pendingTelemetryTriggers").value(0))
                .andExpect(jsonPath("$.cyclesStarted").value(0));
        mockMvc.perform(get("/api/v1/tenants/" + tenantB + "/operational-intelligence/status")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/operational-intelligence/value-summary")
                        .header("Authorization", "Bearer " + signedJwt("reader")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/operational-intelligence/value-summary")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(TENANT_A.toString()))
                .andExpect(jsonPath("$.methodology").value("OBSERVED_TIMESTAMP_DELTAS_AND_REVISION_COUNTS_ONLY"));

        // Flight Recorder retrieval + durable pin endpoints require INCIDENTS_READ / INCIDENTS_MANAGE,
        // and protect RCA contents behind RCA_VIEW (OI9-02).
        Incident inc = new Incident(INC_1, TENANT_A, "root:1", "Outage", "OPEN", "P1", "admin",
                Map.of(), "PENDING", "NONE", NOW, null, null, null, 1L, NOW, NOW);
        RcaRevision secretRca = new RcaRevision(
                RCA_1, TENANT_A, 1, "CONCLUDED", Map.of("entityId", "r1"), "HIGH",
                List.of(), List.of("ev:1"), List.of(), List.of(), List.of(),
                "ag-deterministic-rca-1.0", "rules-p22-v1", new byte[]{1}, NOW);
        IncidentFlightRecorderBundle bundleWithRca = new IncidentFlightRecorderBundle(
                UUID.randomUUID(), TENANT_A, INC_1, "ON_DEMAND", SUBJECT_ADMIN.toString(),
                NOW.minusSeconds(900), NOW.plusSeconds(900), "COMPLETE", 100, List.of(),
                inc, List.of(), List.of(), List.of(), List.of(), List.of(),
                Map.of(), Map.of(), List.of(), secretRca, List.of(), List.of(),
                List.of(new IncidentFlightRecorderBundle.TimelineEntry(NOW, "RCA_REVISION", "rca:1", "CONCLUDED", "eng", "GOOD")),
                NOW);
        when(flightRecorderService.captureIncidentWindow(
                eq(TENANT_A), eq(INC_1), eq("ON_DEMAND"), any())).thenReturn(bundleWithRca);
        when(flightRecorderService.getPinnedWindow(TENANT_A, INC_1, bundleWithRca.evidenceWindowId()))
                .thenReturn(new IncidentFlightRecorderBundle.PinnedManifest(
                        bundleWithRca.evidenceWindowId(), UUID.randomUUID(), "abc", "COMPLETE", 100, List.of(), bundleWithRca));
        when(flightRecorderService.listPinnedWindows(TENANT_A, INC_1)).thenReturn(List.of());
        when(flightRecorderService.pinIncidentWindow(eq(TENANT_A), eq(INC_1), eq("PINNED"), eq(SUBJECT_ADMIN.toString())))
                .thenReturn(new IncidentFlightRecorderBundle.PinnedManifest(
                        bundleWithRca.evidenceWindowId(), UUID.randomUUID(), "abc", "COMPLETE", 100, List.of(), bundleWithRca));

        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/flight-recorder")
                        .header("Authorization", "Bearer " + signedJwt("reader")))
                .andExpect(status().isNotFound());
        // Caller with INCIDENTS_READ but WITHOUT RCA_VIEW cannot access /rca and receives RCA-redacted bundle (OI9-02)
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/rca")
                        .header("Authorization", "Bearer " + signedJwt("incidents-read-only")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/flight-recorder")
                        .header("Authorization", "Bearer " + signedJwt("incidents-read-only")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundle.latestRcaRevision").doesNotExist())
                .andExpect(jsonPath("$.bundle.rcaFeedback").isEmpty())
                .andExpect(jsonPath("$.bundle.timeline").isEmpty())
                .andExpect(jsonPath("$.bundle.missingSources[0]").value("rca:REDACTED_REQUIRES_RCA_VIEW"));
        // Caller with RCA_VIEW receives full unredacted bundle, and ?windowId= retrieves exact pinned snapshot (OI9-03)
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/flight-recorder")
                        .param("windowId", bundleWithRca.evidenceWindowId().toString())
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundle.latestRcaRevision.outcome").value("CONCLUDED"))
                .andExpect(jsonPath("$.bundle.state").value("COMPLETE"));
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/flight-recorder:pin")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.manifestHash").value("abc"));

        // Http error mappings: SERVICE_UNAVAILABLE -> 503, invalid value-summary window -> 400, STALE_VERSION -> 409,
        // and OI9-06 truncation signaling when incident cap is reached.
        List<Incident> maxIncidents = new java.util.ArrayList<>();
        for (int i = 0; i < com.platform.core.api.PageResult.MAX_LIMIT; i++) {
            maxIncidents.add(inc);
        }
        when(incidentRepository.listByTenant(eq(TENANT_A), any(), any(), any(), eq(com.platform.core.api.PageResult.MAX_LIMIT), eq(0L)))
                .thenReturn(maxIncidents);
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/operational-intelligence/value-summary")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PARTIAL"))
                .andExpect(jsonPath("$.truncated").value(true))
                .andExpect(jsonPath("$.truncationReasons[0]").value("incidents_truncated"));

        when(flightRecorderService.captureIncidentWindow(
                eq(TENANT_A), eq(INC_1), eq("ON_DEMAND"), eq(SUBJECT_ADMIN.toString())))
                .thenThrow(new DomainException("SERVICE_UNAVAILABLE", "Incident Flight Recorder service is unavailable"));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/flight-recorder")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));

        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/operational-intelligence/value-summary")
                        .param("from", "2026-12-09T12:00:00Z")
                        .param("to", "2026-12-09T10:00:00Z")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        when(incidentService.acknowledge(eq(TENANT_A), eq(INC_1), eq(1L), eq(SUBJECT_ADMIN.toString()), any()))
                .thenThrow(new DomainException("STALE_VERSION", "Concurrent modification conflict"));
        mockMvc.perform(post("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + ":acknowledge")
                        .header("Authorization", "Bearer " + signedJwt("admin"))
                        .header("If-Match", "\"1\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"stale retry\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STALE_VERSION"));

        // R2: prior pinned event snapshots nested in bundle.incidentEvents are stripped for caller without RCA_VIEW
        com.platform.core.domain.incident.IncidentEvent rawPriorPin = new com.platform.core.domain.incident.IncidentEvent(
                UUID.randomUUID(), TENANT_A, INC_1, 1L, IncidentFlightRecorderService.EVENT_PINNED,
                "admin", "Pinned", Map.of(
                        "evidenceWindowId", UUID.randomUUID().toString(),
                        "manifestHash", "def",
                        "snapshot", Map.of("latestRcaRevision", Map.of("outcome", "CONCLUDED"))
                ), NOW);
        IncidentFlightRecorderBundle bundleWithNestedSnapshot = new IncidentFlightRecorderBundle(
                UUID.randomUUID(), TENANT_A, INC_1, "ON_DEMAND", SUBJECT_ADMIN.toString(),
                NOW.minusSeconds(900), NOW.plusSeconds(900), "COMPLETE", 100, List.of(),
                inc, List.of(rawPriorPin), List.of(), List.of(), List.of(), List.of(),
                Map.of(), Map.of(), List.of(), null, List.of(), List.of(), List.of(), NOW);
        when(flightRecorderService.captureIncidentWindow(
                eq(TENANT_A), eq(INC_1), eq("ON_DEMAND"), eq(SUBJECT_INC_READ_ONLY.toString())))
                .thenReturn(bundleWithNestedSnapshot);
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/incidents/" + INC_1 + "/flight-recorder")
                        .header("Authorization", "Bearer " + signedJwt("incidents-read-only")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundle.incidentEvents[0].detail.snapshot").doesNotExist())
                .andExpect(jsonPath("$.bundle.incidentEvents[0].detail.manifestHash").value("def"));

        // R5: inner 501-event incident history triggers PARTIAL + incident_events_truncated
        when(incidentRepository.listByTenant(eq(TENANT_A), any(), any(), any(), eq(com.platform.core.api.PageResult.MAX_LIMIT), eq(0L)))
                .thenReturn(List.of(inc));
        List<com.platform.core.domain.incident.IncidentEvent> over500Events = new java.util.ArrayList<>();
        for (int i = 0; i < 501; i++) {
            over500Events.add(new com.platform.core.domain.incident.IncidentEvent(
                    UUID.randomUUID(), TENANT_A, INC_1, i + 1L, "NOTE", "admin", "e" + i, Map.of(), NOW));
        }
        when(incidentRepository.listEventsBounded(TENANT_A, INC_1, 501)).thenReturn(over500Events);
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/operational-intelligence/value-summary")
                        .header("Authorization", "Bearer " + signedJwt("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PARTIAL"))
                .andExpect(jsonPath("$.truncated").value(true))
                .andExpect(jsonPath("$.truncationReasons[0]").value("incident_events_truncated"));
    }

    private static String signedJwt(String subject) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject(subject)
                .issueTime(Date.from(now.minusSeconds(30)))
                .notBeforeTime(Date.from(now.minusSeconds(30)))
                .expirationTime(Date.from(now.plusSeconds(600)))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner((RSAPrivateKey) KEY_PAIR.getPrivate()));
        return jwt.serialize();
    }

    private static KeyPair rsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            KafkaAutoConfiguration.class
    })
    @Import({
            HttpSecurityConfiguration.class,
            PlatformJwtAuthenticationConverter.class,
            AuthorizationRouteMapper.class,
            AuthorizationEnforcementFilter.class,
            SecurityErrorResponseWriter.class,
            SecurityAuditEmitter.class,
            ApiExceptionHandler.class,
            CorrelationIdFilter.class,
            AlertController.class,
            AlertPolicyController.class,
            MaintenanceWindowController.class,
            SuppressionRuleController.class,
            IncidentAndRcaController.class,
            ReportingController.class,
            OperationalIntelligenceController.class,
            TestSecurityBeans.class
    })
    static class TestApplication {
    }

    @Configuration
    static class TestSecurityBeans {
        @Bean @Primary
        OidcResourceServerProperties oidcResourceServerProperties() {
            OidcResourceServerProperties props = new OidcResourceServerProperties();
            props.setIssuerUri(ISSUER);
            props.setAudience(AUDIENCE);
            props.setProviderInstanceId(PROVIDER);
            return props;
        }

        @Bean @Primary
        JwtDecoder jwtDecoder() {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEY_PAIR.getPublic()).build();
            decoder.setJwtValidator(token -> org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.success());
            return decoder;
        }

        @Bean
        IdentityDirectory identityDirectory() {
            return key -> {
                if ("admin".equals(key.externalSubject().value())) {
                    return Optional.of(new IdentityDirectory.MappedIdentity(new PlatformSubject(SUBJECT_ADMIN), false));
                }
                if ("reader".equals(key.externalSubject().value())) {
                    return Optional.of(new IdentityDirectory.MappedIdentity(new PlatformSubject(SUBJECT_READER), false));
                }
                if ("ack-only".equals(key.externalSubject().value())) {
                    return Optional.of(new IdentityDirectory.MappedIdentity(new PlatformSubject(SUBJECT_ACK_ONLY), false));
                }
                if ("close-only".equals(key.externalSubject().value())) {
                    return Optional.of(new IdentityDirectory.MappedIdentity(new PlatformSubject(SUBJECT_CLOSE_ONLY), false));
                }
                if ("incidents-read-only".equals(key.externalSubject().value())) {
                    return Optional.of(new IdentityDirectory.MappedIdentity(new PlatformSubject(SUBJECT_INC_READ_ONLY), false));
                }
                return Optional.empty();
            };
        }

        @Bean
        IdentityResolver identityResolver(IdentityDirectory dir) {
            return new DirectoryIdentityResolver(dir);
        }

        @Bean
        PermissionGrantDirectory permissionGrantDirectory() {
            return subject -> {
                if (SUBJECT_ADMIN.equals(subject.subjectId())) {
                    Set<PermissionGrant> grants = new HashSet<>();
                    for (Permission p : List.of(
                            PlatformPermissions.HEALTH_READ,
                            PlatformPermissions.ALERTS_READ, PlatformPermissions.ALERTS_ACK,
                            PlatformPermissions.MAINTENANCE_MANAGE,
                            PlatformPermissions.POLICY_READ, PlatformPermissions.POLICY_MANAGE,
                            PlatformPermissions.INCIDENTS_READ, PlatformPermissions.INCIDENTS_MANAGE,
                            PlatformPermissions.RCA_VIEW, PlatformPermissions.RCA_FEEDBACK,
                            PlatformPermissions.REPORTS_MANAGE, PlatformPermissions.REPORTS_RUN,
                            PlatformPermissions.REPORTS_DOWNLOAD)) {
                        grants.add(new PermissionGrant(TENANT_A, p, ResourceScope.tenantWide(ResourceType.TENANT)));
                    }
                    return new PermissionGrantDirectory.PrincipalAuthorization(Set.of(TENANT_A), grants);
                }
                if (SUBJECT_READER.equals(subject.subjectId())) {
                    return new PermissionGrantDirectory.PrincipalAuthorization(
                            Set.of(TENANT_A),
                            Set.of(new PermissionGrant(TENANT_A, PlatformPermissions.ALERTS_READ,
                                    ResourceScope.tenantWide(ResourceType.TENANT))));
                }
                if (SUBJECT_ACK_ONLY.equals(subject.subjectId())) {
                    return new PermissionGrantDirectory.PrincipalAuthorization(
                            Set.of(TENANT_A),
                            Set.of(new PermissionGrant(TENANT_A, PlatformPermissions.ALERTS_ACK,
                                    ResourceScope.tenantWide(ResourceType.TENANT))));
                }
                if (SUBJECT_CLOSE_ONLY.equals(subject.subjectId())) {
                    return new PermissionGrantDirectory.PrincipalAuthorization(
                            Set.of(TENANT_A),
                            Set.of(new PermissionGrant(TENANT_A, PlatformPermissions.ALERTS_CLOSE,
                                    ResourceScope.tenantWide(ResourceType.TENANT))));
                }
                if (SUBJECT_INC_READ_ONLY.equals(subject.subjectId())) {
                    return new PermissionGrantDirectory.PrincipalAuthorization(
                            Set.of(TENANT_A),
                            Set.of(new PermissionGrant(TENANT_A, PlatformPermissions.INCIDENTS_READ,
                                    ResourceScope.tenantWide(ResourceType.TENANT))));
                }
                return new PermissionGrantDirectory.PrincipalAuthorization(Set.of(), Set.of());
            };
        }
    }
}
