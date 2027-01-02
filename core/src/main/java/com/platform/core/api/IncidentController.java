package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.incident.IncidentReadService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Incident reads, under alerts.read. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/incidents")
public class IncidentController {

    private final IncidentReadService incidents;

    public IncidentController(IncidentReadService incidents) {
        this.incidents = incidents;
    }

    @GetMapping
    public List<IncidentReadService.Incident> list(@PathVariable UUID tenantId) {
        return incidents.latest(tenantId);
    }

    @GetMapping("/{incidentId}")
    public IncidentReadService.Incident get(@PathVariable UUID tenantId, @PathVariable UUID incidentId) {
        return incidents.get(tenantId, incidentId).orElseThrow(
                () -> new DomainException("ENTITY_NOT_FOUND", "Incident not found"));
    }
}
