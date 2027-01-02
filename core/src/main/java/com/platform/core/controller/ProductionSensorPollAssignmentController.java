package com.platform.core.controller;

import com.platform.core.domain.polling.DevicePollingService;
import com.platform.core.domain.polling.DevicePollingService.SensorPollAssignment;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;

/**
 * Production Sensor poll-assignment mTLS channel (active when lab-polling is disabled).
 * Authenticates the Sensor by X.509 client certificate and never exposes secrets to non-Sensor callers.
 */
@RestController
@ConditionalOnProperty(name = "platform.lab-polling.enabled", havingValue = "false", matchIfMissing = true)
public class ProductionSensorPollAssignmentController {

    private final SensorAuthorityResolver authority;
    private final DevicePollingService service;

    public ProductionSensorPollAssignmentController(
            SensorAuthorityResolver authority,
            DevicePollingService service
    ) {
        this.authority = authority;
        this.service = service;
    }

    @GetMapping("/api/v1/sensor/control/poll-assignments")
    public ResponseEntity<?> get(HttpServletRequest request) {
        Object attr = request.getAttribute("jakarta.servlet.request.X509Certificate");
        if (!(attr instanceof X509Certificate[] certs) || certs.length == 0 || certs[0] == null) {
            return error(HttpStatus.UNAUTHORIZED, "ERR_AUTH_CLIENT_CERT_REQUIRED",
                    "mTLS client certificate authentication required for Sensor control transport");
        }
        try {
            SensorScope scope = authority.resolve(certs[0]);
            if (scope == null || scope.sensorId() == null || scope.sensorId().isBlank()) {
                return error(HttpStatus.FORBIDDEN, "ERR_SENSOR_AUTHORITY_UNAVAILABLE",
                        "Authoritative Sensor Scope is unavailable");
            }
            List<SensorPollAssignment> assignments = service.forSensor(scope.tenantId(), scope.sensorId());
            if (assignments.isEmpty()) {
                return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "schemaVersion", 1,
                    "tenantId", scope.tenantId(),
                    "sensorId", scope.sensorId(),
                    "assignments", assignments));
        } catch (IngestionException e) {
            return error(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of(
                "status", "ERROR", "code", code, "message", message));
    }
}
