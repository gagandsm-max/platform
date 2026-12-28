package com.platform.core.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.core.sensorcontrol.pollgrant.LabPollAssignmentService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@ConditionalOnProperty(name = "platform.lab-polling.enabled", havingValue = "true")
@RequestMapping("/api/v1/tenants/{tenantId}/entities/{entityId}/poll-assignments")
public class LabPollAssignmentController {
    private final LabPollAssignmentService service;

    public LabPollAssignmentController(LabPollAssignmentService service) {
        this.service = service;
    }

    @PutMapping
    public LabPollAssignmentService.Assignment publish(
            @PathVariable UUID tenantId, @PathVariable UUID entityId, @RequestBody JsonNode body) {
        return service.publish(tenantId, entityId, body);
    }

    @GetMapping
    public List<LabPollAssignmentService.Assignment> list(
            @PathVariable UUID tenantId, @PathVariable UUID entityId) {
        return service.list(tenantId, entityId);
    }

    @DeleteMapping
    public ResponseEntity<Void> revoke(@PathVariable UUID tenantId, @PathVariable UUID entityId) {
        service.revoke(tenantId, entityId);
        return ResponseEntity.noContent().build();
    }
}
