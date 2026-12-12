package com.platform.core.api;

import com.platform.core.agentcontrol.AgentInventoryRecord;
import com.platform.core.agentcontrol.AgentInventoryRepository;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Read-only Agent estate. Authorization requires explicit tenant-scoped agent.read. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/agents")
public class AgentInventoryController {
    private final AgentInventoryRepository agents;
    private final TenantService tenants;

    public AgentInventoryController(AgentInventoryRepository agents, TenantService tenants) {
        this.agents = agents;
        this.tenants = tenants;
    }

    @GetMapping
    public ResponseEntity<PageResult<AgentInventoryRecord>> list(
            @PathVariable UUID tenantId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String agentId
    ) {
        PageResult.normalizePage(page);
        int size = PageResult.normalizeLimit(limit);
        if (agentId != null && (agentId.isBlank() || agentId.length() > 128)) {
            throw new DomainException("VALIDATION_FAILED", "Agent identity must contain 1..128 characters");
        }
        tenants.requireExists(tenantId);
        if (agentId != null) {
            // The control authority accepts opaque trimmed IDs. Keep encoded identity in the
            // query, not the browser path, whose percent/traversal restrictions remain intact.
            List<AgentInventoryRecord> matches = agents.find(tenantId, agentId.trim())
                    .map(List::of).orElseGet(List::of);
            List<AgentInventoryRecord> items = page == 1 ? matches : List.of();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(new PageResult<>(items, page, size, matches.size(), false));
        }
        var items = agents.list(tenantId, size, PageResult.offset(page, size));
        long total = agents.count(tenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new PageResult<>(items, page, size, total, (long) page * size < total));
    }

    @GetMapping("/{agentId}")
    public ResponseEntity<AgentInventoryRecord> get(@PathVariable UUID tenantId, @PathVariable String agentId) {
        if (agentId == null || !agentId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")) {
            throw new DomainException("VALIDATION_FAILED", "Invalid Agent identity");
        }
        tenants.requireExists(tenantId);
        var value = agents.find(tenantId, agentId)
                .orElseThrow(() -> new DomainException("RESOURCE_NOT_FOUND", "Agent not found"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
