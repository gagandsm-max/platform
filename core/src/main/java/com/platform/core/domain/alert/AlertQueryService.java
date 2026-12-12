package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.AlertQueryDtos.AlertCurrentDto;
import com.platform.core.api.dto.AlertQueryDtos.AlertDataQuality;
import com.platform.core.api.dto.AlertQueryDtos.AlertListPage;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.IncidentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * OP-ALERT-LIST/GET against persisted {@code alert_current}.
 * Empty storage is not evaluation coverage: successful SQL does not imply FULL/CURRENT
 * customer monitoring coverage or that zero alerts were evaluated.
 */
@Service
public class AlertQueryService {

    public static final String COVERAGE_NONE = "NONE";
    public static final String COVERAGE_UNEVALUATED = "UNEVALUATED";
    public static final String FRESHNESS_MISSING = "MISSING";
    public static final String FRESHNESS_UNEVALUATED = "UNEVALUATED";
    public static final String REASON_ALERT_STORE_UNAVAILABLE = "ALERT_STORE_UNAVAILABLE";
    public static final String REASON_EMPTY_STORAGE_NO_EVALUATION = "EMPTY_STORAGE_NO_EVALUATION";
    public static final String REASON_STORAGE_ONLY_NO_EVALUATION = "STORAGE_ONLY_NO_EVALUATION";
    public static final String SOURCE_KIND_ALERT_CURRENT = "ALERT_CURRENT";

    private static final Set<String> LIFECYCLE_STATES = Set.of(
            "NEW", "ACKNOWLEDGED", "ASSIGNED", "INVESTIGATING", "MONITORING_RECOVERY", "RESOLVED", "CLOSED");
    private static final Set<String> SEVERITIES = Set.of(
            "CRITICAL", "MAJOR", "MINOR", "WARNING", "INFO");
    private static final Set<String> CONFIDENCES = Set.of(
            "HIGH", "MEDIUM", "LOW", "UNKNOWN");

    private final TenantService tenants;
    private final AlertCurrentRepository alerts;
    private final AlertPolicyRepository policies;
    private final IncidentRepository incidents;

    public AlertQueryService(TenantService tenants, AlertCurrentRepository alerts) {
        this(tenants, alerts, null, null);
    }

    @Autowired
    public AlertQueryService(
            TenantService tenants,
            AlertCurrentRepository alerts,
            @Nullable AlertPolicyRepository policies,
            @Nullable IncidentRepository incidents
    ) {
        this.tenants = tenants;
        this.alerts = alerts;
        this.policies = policies;
        this.incidents = incidents;
    }

    public AlertListPage list(
            UUID tenantId,
            String lifecycleState,
            String severity,
            String confidence,
            String entityId,
            String policyId,
            String assignee,
            String overlay,
            String cursor,
            Integer limit
    ) {
        tenants.requireExists(tenantId);
        Instant evaluatedAt = Instant.now();
        String lifecycle = normalizeOptionalEnum(lifecycleState, LIFECYCLE_STATES, "lifecycleState");
        String sev = normalizeOptionalEnum(severity, SEVERITIES, "severity");
        String conf = normalizeOptionalEnum(confidence, CONFIDENCES, "confidence");
        UUID entity = parseOptionalUuid(entityId, "entity");
        UUID policy = parseOptionalUuid(policyId, "policy");
        if (assignee != null && assignee.length() > 256) {
            throw new DomainException("VALIDATION_FAILED", "assignee must be <= 256 characters");
        }
        if (overlay != null && overlay.length() > 64) {
            throw new DomainException("VALIDATION_FAILED", "overlay must be <= 64 characters");
        }
        int page = decodeCursor(cursor);
        int pageLimit = PageResult.normalizeLimit(limit);
        long offset = PageResult.offset(page, pageLimit);

        try {
            long total = alerts.countFiltered(tenantId, lifecycle, sev, conf, entity, policy, assignee, overlay);
            List<AlertCurrent> rows = alerts.listFiltered(
                    tenantId, lifecycle, sev, conf, entity, policy, assignee, overlay, pageLimit, offset);
            boolean hasMore = (long) page * pageLimit < total;
            String nextCursor = hasMore ? String.valueOf(page + 1) : null;
            String revision = alerts.collectionRevision(tenantId);
            return new AlertListPage(
                    rows.stream().map(AlertQueryService::toDto).toList(),
                    nextCursor,
                    pageLimit,
                    false,
                    qualityForAvailableStore(tenantId, evaluatedAt, total == 0),
                    revision
            );
        } catch (DataAccessException ex) {
            return new AlertListPage(
                    List.of(),
                    null,
                    pageLimit,
                    false,
                    unavailableQuality(evaluatedAt),
                    "unavailable"
            );
        }
    }

    public AlertCurrentDto get(UUID tenantId, UUID alertId) {
        tenants.requireExists(tenantId);
        if (alertId == null) {
            throw new DomainException("VALIDATION_FAILED", "alertId is required");
        }
        try {
            return alerts.findByTenantAndId(tenantId, alertId)
                    .map(AlertQueryService::toDto)
                    .orElseThrow(() -> new DomainException("ALERT_NOT_FOUND", "Alert not found"));
        } catch (DataAccessException ex) {
            throw new DomainException("ALERT_STORE_UNAVAILABLE", "Alert store is unavailable");
        }
    }

    private AlertDataQuality qualityForAvailableStore(UUID tenantId, Instant evaluatedAt, boolean emptyStorage) {
        if (policies != null) {
            try {
                long evalStates = policies.countEvaluatedStates(tenantId);
                if (evalStates > 0) {
                    Instant lastEval = policies.latestEvalUpdatedAt(tenantId).orElse(evaluatedAt);
                    boolean fresh = Duration.between(lastEval, evaluatedAt).compareTo(Duration.ofMinutes(15)) <= 0;
                    return new AlertDataQuality(
                            fresh ? "FULL" : "PARTIAL",
                            fresh ? "POLICY_EVALUATION_CURRENT" : "POLICY_EVALUATION_STALE",
                            lastEval.toString(),
                            fresh ? "FRESH" : "STALE",
                            incidents != null,
                            false,
                            true
                    );
                }
            } catch (DataAccessException ignored) {
                // Fall back to storage-only unevaluated semantics if eval-state table unavailable.
            }
        }
        // Storage readability ≠ alert evaluation coverage/freshness (Issue #211 Master checkpoint).
        return new AlertDataQuality(
                COVERAGE_UNEVALUATED,
                emptyStorage ? REASON_EMPTY_STORAGE_NO_EVALUATION : REASON_STORAGE_ONLY_NO_EVALUATION,
                evaluatedAt.toString(),
                FRESHNESS_UNEVALUATED,
                false,
                false,
                true
        );
    }

    private static AlertDataQuality unavailableQuality(Instant evaluatedAt) {
        return new AlertDataQuality(
                COVERAGE_NONE,
                REASON_ALERT_STORE_UNAVAILABLE,
                evaluatedAt.toString(),
                FRESHNESS_MISSING,
                false,
                false,
                false
        );
    }

    private static AlertCurrentDto toDto(AlertCurrent alert) {
        return new AlertCurrentDto(
                alert.alertId().toString(),
                alert.alertKey(),
                alert.entityId().toString(),
                alert.policyId().toString(),
                alert.policyVersionNo(),
                alert.semanticState(),
                alert.severity(),
                alert.confidence(),
                alert.lifecycleState(),
                alert.assigneeRef(),
                alert.overlayFlags() == null ? List.of() : List.copyOf(alert.overlayFlags()),
                alert.occurrenceCount(),
                alert.firstFiredAt() == null ? null : alert.firstFiredAt().toString(),
                alert.lastEvaluatedAt() == null ? null : alert.lastEvaluatedAt().toString(),
                alert.evidenceRef(),
                alert.incidentId() == null ? null : alert.incidentId().toString(),
                SOURCE_KIND_ALERT_CURRENT,
                alert.version()
        );
    }

    private static String normalizeOptionalEnum(String value, Set<String> allowed, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new DomainException("VALIDATION_FAILED", field + " is not a supported value");
        }
        return normalized;
    }

    private static UUID parseOptionalUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", field + " must be a canonical UUID");
        }
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 1;
        }
        try {
            return PageResult.normalizePage(Integer.parseInt(cursor.trim()));
        } catch (NumberFormatException ex) {
            throw new DomainException("CURSOR_INVALID", "cursor must be a page integer when provided");
        }
    }
}
