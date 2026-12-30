package com.platform.core.api;

import com.platform.core.api.dto.AlertDtos.AlertResponse;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertReadService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant-scoped current-alert reads. Authorization is alerts.read on the tenant.
 * The tenant path id is a selector, not proof of authority.
 * List pages are ordered by alert_id descending. That key does not change when an alert is re-evaluated.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/alerts")
public class AlertController {

    private final AlertReadService alerts;

    public AlertController(AlertReadService alerts) {
        this.alerts = alerts;
    }

    @GetMapping
    public PageResult<AlertResponse> list(
            @PathVariable UUID tenantId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) UUID entity,
            @RequestParam(required = false) Instant since
    ) {
        PageResult<AlertCurrent> result = alerts.list(tenantId, page, limit, state, severity, entity, since);
        return new PageResult<>(
                result.items().stream().map(AlertController::toResponse).toList(),
                result.page(),
                result.limit(),
                result.total(),
                result.hasMore()
        );
    }

    @GetMapping("/{alertId}")
    public AlertResponse get(@PathVariable UUID tenantId, @PathVariable UUID alertId) {
        return toResponse(alerts.get(tenantId, alertId));
    }

    private static AlertResponse toResponse(AlertCurrent alert) {
        return new AlertResponse(
                alert.alertId(),
                alert.tenantId(),
                alert.alertKey(),
                alert.entityId(),
                alert.policyId(),
                alert.policyVersionNo(),
                alert.semanticState(),
                alert.severity(),
                alert.confidence(),
                alert.lifecycleState(),
                alert.assigneeRef(),
                alert.ackedBy(),
                alert.ackedAt(),
                alert.overlayFlags(),
                alert.occurrenceCount(),
                alert.firstFiredAt(),
                alert.lastEvaluatedAt(),
                alert.evidenceRef(),
                alert.incidentId()
        );
    }
}
