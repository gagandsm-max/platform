package com.platform.core.domain.health;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthDataQuality;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridItemDto;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.tenant.TenantService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * DAF-HLT query service. Without an alert_current/qualification store, scope and entity
 * rows remain {@code NO_DATA} — never collapsed to DOWN. Inventory identity may be listed;
 * alert/incident counters stay null when unevidenced.
 */
@Service
public class HealthQueryService {

    public static final String SEMANTIC_NO_DATA = "NO_DATA";
    public static final String COLLECTOR_UNKNOWN = "UNKNOWN";
    public static final String FRESHNESS_MISSING = "MISSING";
    public static final String COVERAGE_NONE = "NONE";
    public static final String REASON_ALERT_EVIDENCE_UNAVAILABLE = "ALERT_EVIDENCE_UNAVAILABLE";

    private static final Set<String> NETWORK_TYPES = Set.of(
            "network_device", "network", "router", "switch", "firewall", "load_balancer", "wireless_controller");
    private static final Set<String> INFRA_TYPES = Set.of(
            "host", "server", "vm", "hypervisor", "storage", "database", "container", "infrastructure");

    private final TenantService tenants;
    private final EntityService entities;

    public HealthQueryService(TenantService tenants, EntityService entities) {
        this.tenants = tenants;
        this.entities = entities;
    }

    public HealthSummaryDto summary(
            UUID tenantId,
            String siteId,
            String groupId,
            String serviceId,
            String regionId,
            Instant asOf
    ) {
        tenants.requireExists(tenantId);
        Instant evaluatedAt = Instant.now();
        Instant effectiveAsOf = validateAsOf(asOf, evaluatedAt);
        String scopeId = resolveScopeId(tenantId, siteId, groupId, serviceId, regionId);
        HealthDataQuality quality = quality(evaluatedAt, effectiveAsOf);
        // No alert qualification store yet: empty counts (not invented zeros per UP/DOWN).
        return new HealthSummaryDto(
                scopeId,
                SEMANTIC_NO_DATA,
                Map.of(),
                List.of(),
                quality
        );
    }

    public HealthGridPage grid(
            UUID tenantId,
            String siteId,
            String groupId,
            String serviceId,
            String regionId,
            String domain,
            String cursor,
            Integer limit,
            Instant asOf
    ) {
        tenants.requireExists(tenantId);
        Instant evaluatedAt = Instant.now();
        Instant effectiveAsOf = validateAsOf(asOf, evaluatedAt);
        resolveScopeId(tenantId, siteId, groupId, serviceId, regionId);

        int page = decodeCursor(cursor);
        int pageLimit = PageResult.normalizeLimit(limit);
        PageResult<Entity> pageResult = entities.list(tenantId, page, pageLimit);

        String normalizedDomain = domain == null || domain.isBlank()
                ? null
                : domain.trim().toLowerCase(Locale.ROOT);
        if (normalizedDomain != null
                && !normalizedDomain.equals("network")
                && !normalizedDomain.equals("infra")
                && !normalizedDomain.equals("infrastructure")) {
            throw new DomainException("VALIDATION_FAILED", "domain must be network or infra when provided");
        }

        List<HealthGridItemDto> items = new ArrayList<>();
        for (Entity entity : pageResult.items()) {
            if (!matchesDomain(entity.entityType(), normalizedDomain)) {
                continue;
            }
            if (siteId != null && !siteId.isBlank()) {
                UUID site = parseUuid(siteId, "site_id");
                if (entity.siteId() == null || !site.equals(entity.siteId())) {
                    continue;
                }
            }
            items.add(new HealthGridItemDto(
                    entity.entityId().toString(),
                    entity.displayName(),
                    SEMANTIC_NO_DATA,
                    null,
                    null,
                    COLLECTOR_UNKNOWN,
                    FRESHNESS_MISSING
            ));
        }

        String nextCursor = pageResult.hasMore() ? encodeCursor(page + 1) : null;
        return new HealthGridPage(
                List.copyOf(items),
                nextCursor,
                pageLimit,
                pageResult.hasMore(),
                quality(evaluatedAt, effectiveAsOf)
        );
    }

    private static HealthDataQuality quality(Instant evaluatedAt, Instant asOf) {
        return new HealthDataQuality(
                COVERAGE_NONE,
                REASON_ALERT_EVIDENCE_UNAVAILABLE,
                evaluatedAt.toString(),
                asOf == null ? null : asOf.toString(),
                FRESHNESS_MISSING
        );
    }

    private static Instant validateAsOf(Instant asOf, Instant evaluatedAt) {
        if (asOf == null) {
            return null;
        }
        if (asOf.isAfter(evaluatedAt.plusSeconds(60))) {
            throw new DomainException("STALE_AS_OF", "as_of must not be in the future");
        }
        return asOf;
    }

    private static String resolveScopeId(
            UUID tenantId,
            String siteId,
            String groupId,
            String serviceId,
            String regionId
    ) {
        int provided = 0;
        String scopeId = tenantId.toString();
        if (notBlank(siteId)) {
            provided++;
            scopeId = parseUuid(siteId, "site_id").toString();
        }
        if (notBlank(groupId)) {
            provided++;
            scopeId = parseUuid(groupId, "group_id").toString();
        }
        if (notBlank(serviceId)) {
            provided++;
            scopeId = parseUuid(serviceId, "service_id").toString();
        }
        if (notBlank(regionId)) {
            provided++;
            scopeId = regionId.trim();
        }
        if (provided > 1) {
            throw new DomainException("VALIDATION_FAILED", "provide at most one of site_id, group_id, service_id, region_id");
        }
        return scopeId;
    }

    private static boolean matchesDomain(String entityType, String domain) {
        if (domain == null) {
            return true;
        }
        String type = entityType == null ? "" : entityType.trim().toLowerCase(Locale.ROOT);
        if (domain.equals("network")) {
            return NETWORK_TYPES.contains(type) || type.contains("network") || type.contains("router")
                    || type.contains("switch") || type.contains("firewall");
        }
        return INFRA_TYPES.contains(type) || type.contains("host") || type.contains("server")
                || type.contains("vm") || type.contains("storage") || type.contains("database");
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 1;
        }
        try {
            int page = Integer.parseInt(cursor.trim());
            return PageResult.normalizePage(page);
        } catch (NumberFormatException ex) {
            throw new DomainException("CURSOR_INVALID", "cursor is invalid");
        } catch (DomainException ex) {
            throw new DomainException("QUERY_LIMITED", ex.getMessage());
        }
    }

    private static String encodeCursor(int page) {
        return Integer.toString(page);
    }

    private static UUID parseUuid(String value, String field) {
        try {
            return UUID.fromString(value.trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", field + " must be a UUID");
        }
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
