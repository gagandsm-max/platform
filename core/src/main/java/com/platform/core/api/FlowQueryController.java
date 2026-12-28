package com.platform.core.api;

import com.platform.core.telemetry.read.FlowQueryService;
import com.platform.core.telemetry.read.FlowQueryService.ConversationsResult;
import com.platform.core.telemetry.read.FlowQueryService.TopTalkersResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant-scoped flow analytics query endpoints for Stage 1 top talkers and conversations.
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
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) UUID exporterId
    ) {
        return flowQueryService.topTalkers(tenantId, from, to, limit, exporterId);
    }

    @GetMapping("/conversations")
    public ConversationsResult conversations(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) UUID exporterId
    ) {
        return flowQueryService.conversations(tenantId, from, to, limit, exporterId);
    }
}
