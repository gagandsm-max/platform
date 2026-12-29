package com.platform.core.api;

import com.platform.core.telemetry.read.EntityInterfaceRead;
import com.platform.core.telemetry.read.EntityInterfaceReadService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Lists interface selectors found in stored telemetry for one entity.
 * Authorization: nested entity GET → ENTITY_READ on the entity resource id.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/entities/{entityId}/interfaces")
public class EntityInterfaceController {

    private final EntityInterfaceReadService service;

    public EntityInterfaceController(EntityInterfaceReadService service) {
        this.service = service;
    }

    @GetMapping
    public InterfaceResponse list(
            @PathVariable UUID tenantId,
            @PathVariable UUID entityId,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) Integer limit
    ) {
        EntityInterfaceRead.Query query = EntityInterfaceRead.Query.parse(
                tenantId, entityId, from, to, limit, Instant.now());
        EntityInterfaceRead.Page page = service.read(query);
        return new InterfaceResponse(
                tenantId,
                entityId,
                query.fromInclusive().toString(),
                query.toExclusive().toString(),
                query.limit(),
                page.items().size(),
                page.truncated(),
                EntityInterfaceRead.IDENTITY_KIND,
                page.items().isEmpty() ? "NO_DATA" : "OBSERVED",
                page.items()
        );
    }

    public record InterfaceResponse(
            UUID tenantId,
            UUID entityId,
            String from,
            String to,
            int limit,
            int returned,
            boolean truncated,
            String identityKind,
            String observationState,
            List<EntityInterfaceRead.Item> items
    ) {}
}
