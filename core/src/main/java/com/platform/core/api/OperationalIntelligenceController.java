package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentEvent;
import com.platform.core.domain.incident.RcaFeedback;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.intelligence.OperationalIntelligencePipelineService;
import com.platform.core.domain.intelligence.OperationalIntelligencePipelineService.PipelineCycleResult;
import com.platform.core.domain.intelligence.OperationalIntelligenceScheduleState;
import com.platform.core.domain.intelligence.OperationalValueAnalyticsService;
import com.platform.core.domain.intelligence.OperationalValueAnalyticsService.ValueSnapshot;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.RcaRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tenant-scoped observability, MTTR value summary, & governed execution control for the
 * Operational Intelligence pipeline. Never exposes cross-tenant metrics or global cycle state.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class OperationalIntelligenceController {

    private final OperationalIntelligencePipelineService pipeline;
    private final TenantService tenants;
    private final OperationalValueAnalyticsService valueAnalytics;
    private final AlertCurrentRepository alertRepo;
    private final AlertLifecycleEventRepository alertEventRepo;
    private final IncidentRepository incidentRepo;
    private final RcaRepository rcaRepo;

    public OperationalIntelligenceController(OperationalIntelligencePipelineService pipeline) {
        this(pipeline, null, null, null, null, null, null);
    }

    @Autowired
    public OperationalIntelligenceController(
            OperationalIntelligencePipelineService pipeline,
            @Nullable TenantService tenants,
            @Nullable OperationalValueAnalyticsService valueAnalytics,
            @Nullable AlertCurrentRepository alertRepo,
            @Nullable AlertLifecycleEventRepository alertEventRepo,
            @Nullable IncidentRepository incidentRepo,
            @Nullable RcaRepository rcaRepo
    ) {
        this.pipeline = pipeline;
        this.tenants = tenants;
        this.valueAnalytics = valueAnalytics;
        this.alertRepo = alertRepo;
        this.alertEventRepo = alertEventRepo;
        this.incidentRepo = incidentRepo;
        this.rcaRepo = rcaRepo;
    }

    @GetMapping("/operational-intelligence/status")
    public Map<String, Object> status(@PathVariable UUID tenantId) {
        OperationalIntelligenceScheduleState state = pipeline.getStatus(tenantId);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenantId", state.tenantId().toString());
        payload.put("lastStatus", state.lastStatus());
        payload.put("lastRunAt", state.lastRunAt() == null ? "" : state.lastRunAt().toString());
        payload.put("lastTelemetryAt", state.lastTelemetryAt() == null ? "" : state.lastTelemetryAt().toString());
        payload.put("lastErrorCode", state.lastErrorCode() == null ? "" : state.lastErrorCode());
        payload.put("policiesEvaluated", state.policiesEvaluated());
        payload.put("alertsTouched", state.alertsTouched());
        payload.put("incidentsTouched", state.incidentsTouched());
        payload.put("rcaEvaluated", state.rcaEvaluated());
        payload.put("reportsExecuted", state.reportsExecuted());
        payload.put("leaseActive", state.leaseOwner() != null);
        payload.put("pendingTelemetryTriggers", pipeline.isTenantTelemetryTriggerPending(tenantId) ? 1 : 0);
        Map<String, Long> telemetry = pipeline.getTenantSelfObservabilitySnapshot(tenantId);
        if (telemetry != null) {
            payload.putAll(telemetry);
        }
        return payload;
    }

    @GetMapping("/operational-intelligence/value-summary")
    public Map<String, Object> valueSummary(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to
    ) {
        if (tenants != null) {
            tenants.requireExists(tenantId);
        } else {
            pipeline.getStatus(tenantId);
        }
        Instant windowTo = parseOptionalInstant(to, "to");
        Instant windowFrom = parseOptionalInstant(from, "from");
        if (windowFrom != null && windowTo != null && windowTo.isBefore(windowFrom)) {
            throw new DomainException("VALIDATION_FAILED", "to must not precede from");
        }
        OperationalValueAnalyticsService engine = valueAnalytics != null
                ? valueAnalytics
                : new OperationalValueAnalyticsService();
        List<String> truncationReasons = new java.util.ArrayList<>();
        List<AlertCurrent> alerts = alertRepo == null
                ? List.of()
                : alertRepo.listFiltered(tenantId, null, null, null, null, null, null, null, PageResult.MAX_LIMIT, 0L);
        if (alerts.size() >= PageResult.MAX_LIMIT) {
            truncationReasons.add("alerts_truncated");
        }
        List<AlertLifecycleEvent> rawAlertEvents = alertEventRepo == null
                ? List.of()
                : alertEventRepo.listByTenant(tenantId, 1001);
        if (rawAlertEvents.size() > 1000) {
            truncationReasons.add("alert_events_truncated");
        }
        List<AlertLifecycleEvent> alertEvents = rawAlertEvents.size() > 1000
                ? rawAlertEvents.subList(0, 1000)
                : rawAlertEvents;

        List<Incident> incidents = incidentRepo == null
                ? List.of()
                : incidentRepo.listByTenant(tenantId, null, null, null, PageResult.MAX_LIMIT, 0L);
        if (incidents.size() >= PageResult.MAX_LIMIT) {
            truncationReasons.add("incidents_truncated");
        }
        Map<UUID, List<IncidentEvent>> incEvents = new HashMap<>();
        if (incidentRepo != null && incidents != null) {
            if (incidents.size() > 50) {
                truncationReasons.add("incident_events_truncated");
            }
            int cap = Math.min(50, incidents.size());
            boolean innerIncEventsTruncated = false;
            for (int i = 0; i < cap; i++) {
                UUID incId = incidents.get(i).incidentId();
                List<IncidentEvent> rawEvs = incidentRepo.listEventsBounded(tenantId, incId, 501);
                if (rawEvs != null && rawEvs.size() > 500) {
                    innerIncEventsTruncated = true;
                    incEvents.put(incId, rawEvs.subList(0, 500));
                } else {
                    incEvents.put(incId, rawEvs == null ? List.of() : rawEvs);
                }
            }
            if (innerIncEventsTruncated && !truncationReasons.contains("incident_events_truncated")) {
                truncationReasons.add("incident_events_truncated");
            }
        }
        List<RcaInvestigation> rawInvestigations = rcaRepo == null
                ? List.of()
                : rcaRepo.listInvestigations(tenantId, 501);
        if (rawInvestigations.size() > 500) {
            truncationReasons.add("rca_investigations_truncated");
        }
        List<RcaInvestigation> investigations = rawInvestigations.size() > 500
                ? rawInvestigations.subList(0, 500)
                : rawInvestigations;
        Map<UUID, List<RcaRevision>> revs = new HashMap<>();
        Map<UUID, List<RcaFeedback>> feedbacks = new HashMap<>();
        if (rcaRepo != null && investigations != null) {
            if (investigations.size() > 50) {
                truncationReasons.add("rca_histories_truncated");
            }
            int cap = Math.min(50, investigations.size());
            boolean revsTruncated = false;
            boolean feedbackTruncated = false;
            for (int i = 0; i < cap; i++) {
                UUID rcaId = investigations.get(i).rcaId();
                List<RcaRevision> rawRevs = rcaRepo.listRevisionsBounded(tenantId, rcaId, 101);
                if (rawRevs != null && rawRevs.size() > 100) {
                    revsTruncated = true;
                    revs.put(rcaId, rawRevs.subList(0, 100));
                } else {
                    revs.put(rcaId, rawRevs == null ? List.of() : rawRevs);
                }
                List<RcaFeedback> rawFeedback = rcaRepo.listFeedbackBounded(tenantId, rcaId, 101);
                if (rawFeedback != null && rawFeedback.size() > 100) {
                    feedbackTruncated = true;
                    feedbacks.put(rcaId, rawFeedback.subList(0, 100));
                } else {
                    feedbacks.put(rcaId, rawFeedback == null ? List.of() : rawFeedback);
                }
            }
            if (revsTruncated) {
                truncationReasons.add("rca_revisions_truncated");
            }
            if (feedbackTruncated) {
                truncationReasons.add("rca_feedback_truncated");
            }
        }
        ValueSnapshot snapshot = engine.compute(
                alerts, alertEvents, incidents, incEvents, investigations, revs, feedbacks, windowFrom, windowTo);
        boolean truncated = !truncationReasons.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenantId.toString());
        out.put("state", truncated ? "PARTIAL" : "COMPLETE");
        out.put("truncated", truncated);
        out.put("truncationReasons", List.copyOf(truncationReasons));
        out.put("methodology", OperationalValueAnalyticsService.METHODOLOGY);
        out.put("value", snapshot);
        return out;
    }

    @PostMapping("/operational-intelligence:run")
    public PipelineCycleResult runNow(
            @PathVariable UUID tenantId,
            @RequestParam(defaultValue = "true") boolean bypassCadence
    ) {
        PipelineCycleResult result = pipeline.runTenantCycle(tenantId, bypassCadence);
        if (result == null) {
            throw new DomainException(
                    "STALE_VERSION", "Operational intelligence evaluation lease is currently held");
        }
        return result;
    }

    private static Instant parseOptionalInstant(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainException("VALIDATION_FAILED", field + " must be an ISO-8601 instant");
        }
    }
}
