package com.platform.core.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import com.platform.core.sensorcontrol.pollgrant.LabPollAssignmentService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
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

    private static final int MAX_REQUEST_BYTES = 4096;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    @PutMapping(consumes = {MediaType.APPLICATION_JSON_VALUE, "application/*+json"})
    public LabPollAssignmentService.Assignment publish(
            @PathVariable UUID tenantId, @PathVariable UUID entityId, HttpServletRequest request) {
        byte[] raw;
        try {
            raw = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        } catch (IOException e) {
            throw new DomainException("VALIDATION_FAILED", "Polling assignment body is unreadable");
        }
        if (raw.length > MAX_REQUEST_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Polling assignment body is too large");
        }
        JsonNode body;
        try {
            body = MAPPER.readTree(raw);
        } catch (IOException e) {
            throw new DomainException("VALIDATION_FAILED", "Polling assignment body is invalid JSON");
        }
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
