package com.platform.core.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.platform.core.domain.sshmonitor.SshMonitorService;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Sensor side of agentless SSH monitoring. The Sensor is identified by its client certificate. */
@RestController
@RequestMapping("/api/v1/sensor/ssh-monitor")
public class SshMonitorSensorController {

    private final SshMonitorService monitors;
    private final SensorAuthorityResolver authority;

    public SshMonitorSensorController(SshMonitorService monitors, SensorAuthorityResolver authority) {
        this.monitors = monitors;
        this.authority = authority;
    }

    record ResultBody(@JsonProperty("lease_id") UUID leaseId, @JsonProperty("entity_id") UUID entityId,
                      @JsonProperty("error_code") String errorCode,
                      @JsonProperty("host_key_sha256") String hostKeySha256,
                      @JsonProperty("measurements") List<SshMonitorService.Measurement> measurements) {
    }

    @PostMapping("/tasks")
    public ResponseEntity<Map<String, Object>> task(HttpServletRequest request) {
        SensorScope scope = scope(request);
        Map<String, Object> body = new LinkedHashMap<>();
        monitors.claim(scope).ifPresentOrElse(task -> {
            body.put("has_task", true);
            body.put("lease_id", task.leaseId());
            body.put("entity_id", task.entityId());
            body.put("address", task.address());
            body.put("port", task.port());
            body.put("username", task.username());
            body.put("auth_kind", task.authKind());
            body.put("secret_b64", task.secret());
            body.put("host_key_policy", task.hostKeyPolicy());
            if (task.hostKeySha256() != null) {
                body.put("host_key_sha256", task.hostKeySha256());
            }
            body.put("services", task.services());
        }, () -> body.put("has_task", false));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping("/results")
    public ResponseEntity<Map<String, Object>> result(HttpServletRequest request, @RequestBody ResultBody body) {
        monitors.submit(scope(request), new SshMonitorService.Result(body.leaseId(), body.entityId(),
                body.errorCode(), body.hostKeySha256(), body.measurements()));
        return ResponseEntity.ok(Map.of("status", "ACCEPTED"));
    }

    @ExceptionHandler(IngestionException.class)
    ResponseEntity<Map<String, Object>> rejected(IngestionException e) {
        return ResponseEntity.status(e.getStatus()).body(Map.of(
                "status", "ERROR", "code", e.getCode(), "message", e.getMessage()));
    }

    private SensorScope scope(HttpServletRequest request) {
        Object attribute = request.getAttribute("jakarta.servlet.request.X509Certificate");
        if (!(attribute instanceof X509Certificate[] certificates) || certificates.length == 0) {
            throw new IngestionException(HttpStatus.UNAUTHORIZED, "ERR_AUTH_CLIENT_CERT_REQUIRED",
                    "mTLS client certificate authentication required");
        }
        SensorScope scope = authority.resolve(certificates[0]);
        if (scope == null) {
            throw new IngestionException(HttpStatus.FORBIDDEN, "ERR_SENSOR_AUTHORITY_UNAVAILABLE",
                    "Authoritative Sensor scope is unavailable");
        }
        return scope;
    }
}
