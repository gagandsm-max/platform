package com.platform.core.api;

import com.platform.core.domain.intelligence.OperationalIntelligencePipelineService;
import com.platform.core.domain.intelligence.OperationalIntelligencePipelineService.PipelineCycleResult;
import com.platform.core.domain.intelligence.OperationalIntelligenceScheduleState;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Observability & governed execution control for the Operational Intelligence pipeline.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class OperationalIntelligenceController {

    private final OperationalIntelligencePipelineService pipeline;

    public OperationalIntelligenceController(OperationalIntelligencePipelineService pipeline) {
        this.pipeline = pipeline;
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
        payload.put("pendingTelemetryTriggers", pipeline.pendingTelemetryTenantCount());
        Map<String, Long> telemetry = pipeline.getSelfObservabilitySnapshot();
        if (telemetry != null) {
            payload.putAll(telemetry);
        }
        return payload;
    }

    @PostMapping("/operational-intelligence:run")
    public PipelineCycleResult runNow(
            @PathVariable UUID tenantId,
            @RequestParam(defaultValue = "true") boolean bypassCadence
    ) {
        PipelineCycleResult result = pipeline.runTenantCycle(tenantId, bypassCadence);
        if (result == null) {
            throw new com.platform.core.domain.DomainException(
                    "STALE_VERSION", "Operational intelligence evaluation lease is currently held");
        }
        return result;
    }
}
