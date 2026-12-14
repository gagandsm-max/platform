package com.platform.core.api;

import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.health.HealthQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * Platform_17 OP-DAF-HLT-SUMMARY / OP-DAF-HLT-GRID under the tenant API base.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/query")
public class HealthQueryController {

    private final HealthQueryService healthQueries;

    public HealthQueryController(HealthQueryService healthQueries) {
        this.healthQueries = healthQueries;
    }

    @GetMapping("/health:summary")
    public HealthSummaryDto summary(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String site_id,
            @RequestParam(required = false) String group_id,
            @RequestParam(required = false) String service_id,
            @RequestParam(required = false) String region_id,
            @RequestParam(required = false) String as_of
    ) {
        return healthQueries.summary(
                tenantId,
                site_id,
                group_id,
                service_id,
                region_id,
                parseAsOf(as_of)
        );
    }

    @GetMapping("/health:grid")
    public HealthGridPage grid(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String site_id,
            @RequestParam(required = false) String group_id,
            @RequestParam(required = false) String service_id,
            @RequestParam(required = false) String region_id,
            @RequestParam(required = false) String domain,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String as_of
    ) {
        return healthQueries.grid(
                tenantId,
                site_id,
                group_id,
                service_id,
                region_id,
                domain,
                cursor,
                limit,
                parseAsOf(as_of)
        );
    }

    private static Instant parseAsOf(String asOf) {
        if (asOf == null || asOf.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(asOf.trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", "as_of must be an ISO-8601 timestamp");
        }
    }
}
