package com.platform.core.api;

import com.platform.core.domain.polling.DevicePollingService;
import com.platform.core.domain.polling.DevicePollingService.PollDeviceSummary;
import com.platform.core.domain.polling.DevicePollingService.UpsertPollDeviceCommand;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Tenant-authorized device polling configuration and Sensor assignment endpoints. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/poll-devices")
public class DevicePollingController {

    private final DevicePollingService service;

    public DevicePollingController(DevicePollingService service) {
        this.service = service;
    }

    @GetMapping
    public List<PollDeviceSummary> list(@PathVariable UUID tenantId) {
        return service.list(tenantId);
    }

    @PostMapping
    public ResponseEntity<PollDeviceSummary> create(
            @PathVariable UUID tenantId,
            @RequestBody UpsertPollDeviceCommand request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.createDevice(tenantId, request));
    }

    @PutMapping("/{entityId}")
    public PollDeviceSummary update(
            @PathVariable UUID tenantId,
            @PathVariable UUID entityId,
            @RequestBody UpsertPollDeviceCommand request
    ) {
        return service.editDevice(tenantId, entityId, request);
    }

    @PostMapping("/{entityId}/disable")
    public PollDeviceSummary disable(@PathVariable UUID tenantId, @PathVariable UUID entityId) {
        return service.setEnabled(tenantId, entityId, false);
    }

    @PostMapping("/{entityId}/enable")
    public PollDeviceSummary enable(@PathVariable UUID tenantId, @PathVariable UUID entityId) {
        return service.setEnabled(tenantId, entityId, true);
    }
}
