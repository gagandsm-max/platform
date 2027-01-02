package com.platform.core.api;

import com.platform.core.telemetry.read.FlowQueryService;
import com.platform.core.telemetry.read.FlowQueryService.TopTalkersResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant-scoped Top Talkers read. Authorization is flow.read on the tenant.
 * The tenant path id is a selector, not proof of authority.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/flows")
public class FlowQueryController {

    private final FlowQueryService flowQueryService;

    public FlowQueryController(FlowQueryService flowQueryService) {
        this.flowQueryService = flowQueryService;
    }

    @GetMapping("/top-talkers")
    public TopTalkersResult topTalkers(
            @PathVariable UUID tenantId,
            @RequestParam Instant from,
            @RequestParam Instant to,
            @RequestParam(required = false) String dimension,
            @RequestParam(required = false) String metric,
            @RequestParam(required = false) Integer limit
    ) {
        return flowQueryService.topTalkers(tenantId, from, to, dimension, metric, limit);
    }
}
