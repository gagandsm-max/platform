package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class AlertReadService {

    private static final Set<String> LIFECYCLE_STATES = Set.of(
            "NEW", "ACKNOWLEDGED", "ASSIGNED", "INVESTIGATING",
            "MONITORING_RECOVERY", "RESOLVED", "CLOSED"
    );
    private static final Pattern SEVERITY = Pattern.compile("^[A-Z][A-Z0-9_]{0,11}$");

    private final AlertCurrentRepository alerts;
    private final TenantService tenants;

    public AlertReadService(AlertCurrentRepository alerts, TenantService tenants) {
        this.alerts = alerts;
        this.tenants = tenants;
    }

    public PageResult<AlertCurrent> list(
            UUID tenantId,
            int page,
            Integer limit,
            String state,
            String severity,
            UUID entityId,
            Instant since
    ) {
        tenants.requireExists(tenantId);
        int p = PageResult.normalizePage(page);
        int l = PageResult.normalizeLimit(limit);
        String normalizedState = normalizeState(state);
        String normalizedSeverity = normalizeSeverity(severity);
        long total = alerts.count(tenantId, normalizedState, normalizedSeverity, entityId, since);
        return new PageResult<>(
                alerts.list(tenantId, normalizedState, normalizedSeverity, entityId, since, l, PageResult.offset(p, l)),
                p,
                l,
                total,
                (long) p * l < total
        );
    }

    public AlertCurrent get(UUID tenantId, UUID alertId) {
        tenants.requireExists(tenantId);
        return alerts.find(tenantId, alertId)
                .orElseThrow(() -> new DomainException("ALERT_NOT_FOUND", "Alert not found"));
    }

    private static String normalizeState(String state) {
        if (state == null || state.isBlank()) {
            return null;
        }
        String value = state.trim().toUpperCase(Locale.ROOT);
        if (!LIFECYCLE_STATES.contains(value)) {
            throw new DomainException("VALIDATION_FAILED", "state is not a supported alert lifecycle state");
        }
        return value;
    }

    private static String normalizeSeverity(String severity) {
        if (severity == null || severity.isBlank()) {
            return null;
        }
        String value = severity.trim().toUpperCase(Locale.ROOT);
        if (!SEVERITY.matcher(value).matches()) {
            throw new DomainException("VALIDATION_FAILED", "severity is not a supported alert severity token");
        }
        return value;
    }
}
