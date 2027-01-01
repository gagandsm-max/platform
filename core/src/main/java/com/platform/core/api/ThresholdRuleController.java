package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.ThresholdRule;
import com.platform.core.domain.alert.ThresholdRuleService;
import com.platform.core.domain.alert.ThresholdRuleService.RuleCommand;
import com.platform.core.security.audit.AuditAction;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tenant-scoped threshold rule lifecycle API.
 * Reads use alerts.read; create, edit, enable and disable require tenant.update.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/threshold-rules")
public class ThresholdRuleController {

    private final ThresholdRuleService rules;
    private final SecurityAuditEmitter audit;

    public ThresholdRuleController(ThresholdRuleService rules, SecurityAuditEmitter audit) {
        this.rules = rules;
        this.audit = audit;
    }

    public record RuleRequest(
            String title,
            String metricId,
            String operator,
            Double limitValue,
            Integer consecutiveSamples,
            String severity,
            String unknownBehavior,
            Boolean enabled
    ) {
    }

    public record RuleResponse(
            UUID ruleId,
            UUID tenantId,
            boolean sharedDefault,
            String title,
            String metricId,
            String operator,
            double limitValue,
            int consecutiveSamples,
            String severity,
            String unknownBehavior,
            boolean enabled,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record RuleListResponse(List<RuleResponse> items, int total) {
    }

    @GetMapping
    public RuleListResponse list(@PathVariable UUID tenantId) {
        List<RuleResponse> items = rules.list(tenantId).stream()
                .map(ThresholdRuleController::toResponse)
                .toList();
        return new RuleListResponse(items, items.size());
    }

    @GetMapping("/{ruleId}")
    public RuleResponse get(@PathVariable UUID tenantId, @PathVariable UUID ruleId) {
        return toResponse(rules.get(tenantId, ruleId));
    }

    @PostMapping
    public ResponseEntity<RuleResponse> create(@PathVariable UUID tenantId, @RequestBody RuleRequest body) {
        try {
            ThresholdRule created = rules.create(tenantId, toCommand(body));
            recordAudit(AuditActions.ALERT_THRESHOLD_RULE_CREATE, AuditOutcome.SUCCESS,
                    tenantId, "THRESHOLD_RULE_CREATED", created);
            return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(created));
        } catch (DomainException ex) {
            recordFailure(AuditActions.ALERT_THRESHOLD_RULE_CREATE, tenantId, null, ex);
            throw ex;
        }
    }

    @PutMapping("/{ruleId}")
    public RuleResponse update(
            @PathVariable UUID tenantId,
            @PathVariable UUID ruleId,
            @RequestBody RuleRequest body
    ) {
        try {
            ThresholdRule updated = rules.update(tenantId, ruleId, toCommand(body));
            recordAudit(AuditActions.ALERT_THRESHOLD_RULE_UPDATE, AuditOutcome.SUCCESS,
                    tenantId, "THRESHOLD_RULE_UPDATED", updated);
            return toResponse(updated);
        } catch (DomainException ex) {
            recordFailure(AuditActions.ALERT_THRESHOLD_RULE_UPDATE, tenantId, ruleId, ex);
            throw ex;
        }
    }

    @PostMapping("/{ruleId}/enable")
    public RuleResponse enable(@PathVariable UUID tenantId, @PathVariable UUID ruleId) {
        try {
            ThresholdRule updated = rules.setEnabled(tenantId, ruleId, true);
            recordAudit(AuditActions.ALERT_THRESHOLD_RULE_ENABLE, AuditOutcome.SUCCESS,
                    tenantId, "THRESHOLD_RULE_ENABLED", updated);
            return toResponse(updated);
        } catch (DomainException ex) {
            recordFailure(AuditActions.ALERT_THRESHOLD_RULE_ENABLE, tenantId, ruleId, ex);
            throw ex;
        }
    }

    @PostMapping("/{ruleId}/disable")
    public RuleResponse disable(@PathVariable UUID tenantId, @PathVariable UUID ruleId) {
        try {
            ThresholdRule updated = rules.setEnabled(tenantId, ruleId, false);
            recordAudit(AuditActions.ALERT_THRESHOLD_RULE_DISABLE, AuditOutcome.SUCCESS,
                    tenantId, "THRESHOLD_RULE_DISABLED", updated);
            return toResponse(updated);
        } catch (DomainException ex) {
            recordFailure(AuditActions.ALERT_THRESHOLD_RULE_DISABLE, tenantId, ruleId, ex);
            throw ex;
        }
    }

    private static RuleCommand toCommand(RuleRequest body) {
        if (body == null) {
            return null;
        }
        return new RuleCommand(
                body.title(),
                body.metricId(),
                body.operator(),
                body.limitValue(),
                body.consecutiveSamples(),
                body.severity(),
                body.unknownBehavior(),
                body.enabled()
        );
    }

    private static RuleResponse toResponse(ThresholdRule rule) {
        return new RuleResponse(
                rule.ruleId(),
                rule.tenantId(),
                rule.sharedDefault(),
                rule.title(),
                rule.metricId(),
                rule.operator(),
                rule.limitValue(),
                rule.consecutiveSamples(),
                rule.severity(),
                rule.unknownBehavior(),
                rule.enabled(),
                rule.createdAt(),
                rule.updatedAt()
        );
    }

    private void recordAudit(
            AuditAction action,
            AuditOutcome outcome,
            UUID tenantId,
            String reasonCode,
            ThresholdRule rule
    ) {
        PrincipalContext principal = PlatformSecurityContext.requirePrincipal();
        UUID actor = parseUuid(principal.subjectId());
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("rule_id", rule.ruleId().toString());
        metadata.put("metric_id", rule.metricId());
        metadata.put("operator", rule.operator());
        metadata.put("limit_value", Double.toString(rule.limitValue()));
        metadata.put("consecutive_samples", Integer.toString(rule.consecutiveSamples()));
        metadata.put("severity", rule.severity());
        metadata.put("enabled", Boolean.toString(rule.enabled()));
        audit.emitUserEvent(
                AuditCategory.SECURITY_ADMINISTRATION,
                action,
                outcome,
                actor,
                tenantId,
                reasonCode,
                metadata
        );
    }

    private void recordFailure(AuditAction action, UUID tenantId, UUID ruleId, DomainException ex) {
        UUID actor = PlatformSecurityContext.currentPrincipal()
                .map(PrincipalContext::subjectId)
                .map(ThresholdRuleController::parseUuid)
                .orElse(null);
        Map<String, String> metadata = new LinkedHashMap<>();
        if (ruleId != null) {
            metadata.put("rule_id", ruleId.toString());
        }
        metadata.put("error_code", ex.getCode());
        AuditOutcome outcome = "THRESHOLD_RULE_SHARED_DEFAULT".equals(ex.getCode())
                ? AuditOutcome.DENIED
                : AuditOutcome.FAILURE;
        audit.emitUserEvent(
                AuditCategory.SECURITY_ADMINISTRATION,
                action,
                outcome,
                actor,
                tenantId,
                ex.getCode(),
                metadata
        );
    }

    private static UUID parseUuid(String raw) {
        try {
            return raw == null ? null : UUID.fromString(raw);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
