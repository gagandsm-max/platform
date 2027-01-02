package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.ThresholdAlertRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Tenant-scoped lifecycle management for threshold alert rules.
 * Built-in defaults (tenant_id IS NULL) are visible to all tenants as read-only
 * and cannot be edited, enabled, or disabled via tenant APIs.
 */
@Service
public class ThresholdRuleService {

    static final int MAX_TENANT_RULES = 200;
    /**
     * Enabled tenant rules on one metric. Evaluation runs inside the ingestion
     * request, so this cap bounds work for a maximum 1000-sample batch.
     * Shared defaults are additional and fixed by migration.
     */
    static final int MAX_ENABLED_RULES_PER_METRIC = 4;
    static final int MAX_TITLE_LENGTH = 128;
    static final int MAX_CONSECUTIVE_SAMPLES = 100;

    private static final String IF_OPER_STATUS_PREFIX = ".1.3.6.1.2.1.2.2.1.8.";
    private static final Set<String> OPERATORS = Set.of("GT", "GE", "LT", "LE", "EQ", "NE");
    private static final Set<String> SEVERITIES = Set.of("INFO", "WARNING", "MINOR", "MAJOR", "CRITICAL");
    private static final Set<String> UNKNOWN_BEHAVIORS = Set.of("SKIP", "RESET");

    public record RuleCommand(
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

    private record MetricBounds(double min, double max) {
    }

    private final ThresholdAlertRepository store;
    private final TenantService tenants;
    private final Clock clock;
    private AlertNotificationService notifications;

    @Autowired
    public ThresholdRuleService(ThresholdAlertRepository store, TenantService tenants) {
        this(store, tenants, Clock.systemUTC());
    }

    @Autowired(required = false)
    void setNotifications(AlertNotificationService notifications) {
        this.notifications = notifications;
    }

    ThresholdRuleService(ThresholdAlertRepository store, TenantService tenants, Clock clock) {
        this.store = store;
        this.tenants = tenants;
        this.clock = clock;
    }

    public List<ThresholdRule> list(UUID tenantId) {
        tenants.requireExists(tenantId);
        return store.listVisibleForTenant(tenantId);
    }

    public ThresholdRule get(UUID tenantId, UUID ruleId) {
        tenants.requireExists(tenantId);
        if (ruleId == null) {
            throw new DomainException("VALIDATION_FAILED", "ruleId is required");
        }
        ThresholdRule rule = store.findRuleById(ruleId)
                .orElseThrow(() -> new DomainException("THRESHOLD_RULE_NOT_FOUND", "Threshold rule not found"));
        if (rule.tenantId() != null && !rule.tenantId().equals(tenantId)) {
            throw new DomainException("THRESHOLD_RULE_NOT_FOUND", "Threshold rule not found");
        }
        return rule;
    }

    @Transactional("transactionManager")
    public ThresholdRule create(UUID tenantId, RuleCommand command) {
        tenants.requireExists(tenantId);
        ValidatedRule valid = validate(command);
        if (store.countTenantRules(tenantId) >= MAX_TENANT_RULES) {
            throw new DomainException(
                    "THRESHOLD_RULE_LIMIT_EXCEEDED",
                    "Tenant threshold rule limit reached (" + MAX_TENANT_RULES + ")"
            );
        }
        boolean enabled = command.enabled() == null || command.enabled();
        if (enabled) {
            requireEnabledMetricCapacity(tenantId, valid.metricId(), null);
        }
        Instant now = clock.instant();
        UUID ruleId = UUID.randomUUID();
        return store.insertRule(
                ruleId,
                tenantId,
                valid.title(),
                valid.metricId(),
                valid.operator(),
                valid.limitValue(),
                valid.consecutiveSamples(),
                valid.severity(),
                valid.unknownBehavior(),
                enabled,
                now
        );
    }

    @Transactional("transactionManager")
    public ThresholdRule update(UUID tenantId, UUID ruleId, RuleCommand command) {
        tenants.requireExists(tenantId);
        if (ruleId == null) {
            throw new DomainException("VALIDATION_FAILED", "ruleId is required");
        }
        ThresholdRule existing = requireMutableTenantRule(tenantId, ruleId);
        ValidatedRule valid = validate(command);
        Instant now = clock.instant();
        boolean metricChanged = !existing.metricId().equals(valid.metricId());
        if (metricChanged && existing.enabled()) {
            requireEnabledMetricCapacity(tenantId, valid.metricId(), ruleId);
        }
        ThresholdRule updated = store.updateTenantRule(
                tenantId,
                ruleId,
                valid.title(),
                valid.metricId(),
                valid.operator(),
                valid.limitValue(),
                valid.consecutiveSamples(),
                valid.severity(),
                valid.unknownBehavior(),
                now
        ).orElseThrow(() -> new DomainException("THRESHOLD_RULE_NOT_FOUND", "Threshold rule not found"));
        store.resetRuleEvalState(tenantId, ruleId, metricChanged);
        if (metricChanged) {
            notifyCleared(tenantId, store.closeOpenAlertsForRule(tenantId, ruleId, now));
        }
        return updated;
    }

    @Transactional("transactionManager")
    public ThresholdRule setEnabled(UUID tenantId, UUID ruleId, boolean enabled) {
        tenants.requireExists(tenantId);
        if (ruleId == null) {
            throw new DomainException("VALIDATION_FAILED", "ruleId is required");
        }
        ThresholdRule existing = requireMutableTenantRule(tenantId, ruleId);
        if (existing.enabled() == enabled) {
            return existing;
        }
        if (enabled) {
            requireEnabledMetricCapacity(tenantId, existing.metricId(), ruleId);
        }
        Instant now = clock.instant();
        ThresholdRule updated = store.setTenantRuleEnabled(tenantId, ruleId, enabled, now)
                .orElseThrow(() -> new DomainException("THRESHOLD_RULE_NOT_FOUND", "Threshold rule not found"));
        store.resetRuleEvalState(tenantId, ruleId, !enabled);
        if (!enabled) {
            notifyCleared(tenantId, store.closeOpenAlertsForRule(tenantId, ruleId, now));
        }
        return updated;
    }

    private void requireEnabledMetricCapacity(UUID tenantId, String metricId, UUID excludingRuleId) {
        if (store.countEnabledTenantRulesForMetric(tenantId, metricId, excludingRuleId)
                >= MAX_ENABLED_RULES_PER_METRIC) {
            throw new DomainException(
                    "THRESHOLD_RULE_LIMIT_EXCEEDED",
                    "Enabled threshold rule limit reached for this metric ("
                            + MAX_ENABLED_RULES_PER_METRIC + ")"
            );
        }
    }

    private void notifyCleared(UUID tenantId, List<UUID> alertIds) {
        if (notifications == null || alertIds == null) {
            return;
        }
        for (UUID alertId : alertIds) {
            notifications.enqueue(tenantId, alertId, "CLEAR");
        }
    }

    private ThresholdRule requireMutableTenantRule(UUID tenantId, UUID ruleId) {
        ThresholdRule existing = store.findRuleById(ruleId)
                .orElseThrow(() -> new DomainException("THRESHOLD_RULE_NOT_FOUND", "Threshold rule not found"));
        if (existing.tenantId() == null) {
            throw new DomainException(
                    "THRESHOLD_RULE_SHARED_DEFAULT",
                    "Shared default threshold rules cannot be modified"
            );
        }
        if (!existing.tenantId().equals(tenantId)) {
            throw new DomainException("THRESHOLD_RULE_NOT_FOUND", "Threshold rule not found");
        }
        return existing;
    }

    private record ValidatedRule(
            String title,
            String metricId,
            String operator,
            double limitValue,
            int consecutiveSamples,
            String severity,
            String unknownBehavior
    ) {
    }

    private static ValidatedRule validate(RuleCommand command) {
        if (command == null) {
            throw new DomainException("VALIDATION_FAILED", "Threshold rule payload is required");
        }
        String title = validateTitle(command.title());
        String metricId = validateMetricId(command.metricId());
        MetricBounds bounds = boundsForMetric(metricId);
        String operator = validateOperator(command.operator());
        double limitValue = validateLimit(command.limitValue(), bounds);
        int consecutiveSamples = validateConsecutiveSamples(command.consecutiveSamples());
        String severity = validateSeverity(command.severity());
        String unknownBehavior = validateUnknownBehavior(command.unknownBehavior());
        return new ValidatedRule(title, metricId, operator, limitValue, consecutiveSamples, severity, unknownBehavior);
    }

    private static String validateTitle(String raw) {
        if (raw == null) {
            throw new DomainException("VALIDATION_FAILED", "title is required");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_TITLE_LENGTH) {
            throw new DomainException("VALIDATION_FAILED", "title must be between 1 and 128 characters");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new DomainException("VALIDATION_FAILED", "title must not contain control characters");
            }
        }
        return trimmed;
    }

    private static String validateMetricId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "metricId is required");
        }
        String trimmed = raw.trim();
        if (boundsForMetricOrNull(trimmed) == null) {
            throw new DomainException(
                    "VALIDATION_FAILED",
                    "metricId must be a supported ping, CPU, memory, disk, service, temperature or SNMP interface status metric"
            );
        }
        return trimmed;
    }

    private static MetricBounds boundsForMetric(String metricId) {
        MetricBounds bounds = boundsForMetricOrNull(metricId);
        if (bounds == null) {
            throw new DomainException("VALIDATION_FAILED", "metricId is not supported");
        }
        return bounds;
    }

    private static MetricBounds boundsForMetricOrNull(String metricId) {
        return switch (metricId) {
            case "icmp.packet_loss_pct", "system.cpu.utilization", "system.memory.utilization",
                    "system.filesystem.utilization" -> new MetricBounds(0.0, 100.0);
            case "system.service.state", "system.ssh.reachable" -> new MetricBounds(0.0, 1.0);
            case "system.thermal.zone.temp_c" -> new MetricBounds(-50.0, 200.0);
            case "icmp.rtt_avg_micros" -> new MetricBounds(0.0, 60_000_000.0);
            default -> {
                if (metricId.startsWith(IF_OPER_STATUS_PREFIX)) {
                    String suffix = metricId.substring(IF_OPER_STATUS_PREFIX.length());
                    if (isPositiveInt32(suffix)) {
                        yield new MetricBounds(0.0, 100.0);
                    }
                }
                yield null;
            }
        };
    }

    private static boolean isPositiveInt32(String text) {
        if (text.isEmpty() || text.length() > 10 || text.charAt(0) < '1' || text.charAt(0) > '9') {
            return false;
        }
        for (int i = 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            return Integer.parseInt(text) >= 1;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private static String validateOperator(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "operator is required");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!OPERATORS.contains(normalized)) {
            throw new DomainException("VALIDATION_FAILED", "operator must be one of GT, GE, LT, LE, EQ, NE");
        }
        return normalized;
    }

    private static double validateLimit(Double value, MetricBounds bounds) {
        if (value == null || !Double.isFinite(value)) {
            throw new DomainException("VALIDATION_FAILED", "limitValue must be a finite number");
        }
        double v = value;
        if (v < bounds.min() || v > bounds.max()) {
            throw new DomainException(
                    "VALIDATION_FAILED",
                    "limitValue must be between " + formatBound(bounds.min()) + " and " + formatBound(bounds.max())
            );
        }
        return v == 0.0 ? 0.0 : v;
    }

    private static String formatBound(double d) {
        return d == Math.rint(d) ? Long.toString((long) d) : Double.toString(d);
    }

    private static int validateConsecutiveSamples(Integer samples) {
        if (samples == null || samples < 1 || samples > MAX_CONSECUTIVE_SAMPLES) {
            throw new DomainException(
                    "VALIDATION_FAILED",
                    "consecutiveSamples must be between 1 and " + MAX_CONSECUTIVE_SAMPLES
            );
        }
        return samples;
    }

    private static String validateSeverity(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "severity is required");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!SEVERITIES.contains(normalized)) {
            throw new DomainException(
                    "VALIDATION_FAILED",
                    "severity must be one of INFO, WARNING, MINOR, MAJOR, CRITICAL"
            );
        }
        return normalized;
    }

    private static String validateUnknownBehavior(String raw) {
        if (raw == null || raw.isBlank()) {
            return "SKIP";
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!UNKNOWN_BEHAVIORS.contains(normalized)) {
            throw new DomainException("VALIDATION_FAILED", "unknownBehavior must be SKIP or RESET");
        }
        return normalized;
    }
}
