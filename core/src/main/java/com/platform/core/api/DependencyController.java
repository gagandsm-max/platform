package com.platform.core.api;

import com.platform.core.domain.topology.DependencyService;
import com.platform.core.security.http.PlatformSecurityContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Operator API for device dependencies: entity.read to see them, entity.update to change them. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/entities")
public class DependencyController {

    public record Upstreams(List<UUID> upstreamEntityIds) {
    }

    private final DependencyService dependencies;

    public DependencyController(DependencyService dependencies) {
        this.dependencies = dependencies;
    }

    @GetMapping("/upstreams")
    public List<DependencyService.Link> links(@PathVariable UUID tenantId) {
        return dependencies.links(tenantId);
    }

    @GetMapping("/{entityId}/upstream")
    public Upstreams upstream(@PathVariable UUID tenantId, @PathVariable UUID entityId) {
        return new Upstreams(dependencies.upstreams(tenantId, entityId));
    }

    @PutMapping("/{entityId}/upstream")
    public Upstreams replace(@PathVariable UUID tenantId, @PathVariable UUID entityId,
                             @RequestBody Upstreams body) {
        return new Upstreams(dependencies.replace(tenantId, entityId, body.upstreamEntityIds(),
                PlatformSecurityContext.requirePrincipal().subjectId()));
    }
}
