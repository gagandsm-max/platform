package com.platform.core.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.platform.core.domain.hypervisor.HypervisorService;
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

/** Sensor side of virtualization monitoring. The Sensor is identified by its client certificate. */
@RestController
@RequestMapping("/api/v1/sensor/hypervisor")
public class HypervisorSensorController {

    private final HypervisorService hypervisors;
    private final SensorAuthorityResolver authority;

    public HypervisorSensorController(HypervisorService hypervisors, SensorAuthorityResolver authority) {
        this.hypervisors = hypervisors;
        this.authority = authority;
    }

    record ResultBody(@JsonProperty("lease_id") UUID leaseId, @JsonProperty("entity_id") UUID entityId,
                      @JsonProperty("error_code") String errorCode,
                      @JsonProperty("tls_sha256") String tlsSha256,
                      @JsonProperty("objects") List<ObjectBody> objects) {
    }

    record ObjectBody(String kind, String ref, String name, String host, String state,
                      @JsonProperty("cpu_percent") Double cpuPercent,
                      @JsonProperty("memory_percent") Double memoryPercent,
                      @JsonProperty("capacity_bytes") Long capacityBytes,
                      @JsonProperty("used_bytes") Long usedBytes) {
    }

    @PostMapping("/tasks")
    public ResponseEntity<Map<String, Object>> task(HttpServletRequest request) {
        SensorScope scope = scope(request);
        Map<String, Object> body = new LinkedHashMap<>();
        hypervisors.claim(scope).ifPresentOrElse(task -> {
            body.put("has_task", true);
            body.put("lease_id", task.leaseId());
            body.put("entity_id", task.entityId());
            body.put("kind", task.kind());
            body.put("address", task.address());
            body.put("port", task.port());
            body.put("username", task.username());
            body.put("auth_kind", task.authKind());
            body.put("secret_b64", task.secret());
            if (task.tlsSha256() != null) {
                body.put("tls_sha256", task.tlsSha256());
            }
        }, () -> body.put("has_task", false));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping("/results")
    public ResponseEntity<Map<String, Object>> result(HttpServletRequest request, @RequestBody ResultBody body) {
        List<HypervisorService.Item> objects = body.objects() == null ? List.of() : body.objects().stream()
                .map(o -> o == null ? null : new HypervisorService.Item(o.kind(), o.ref(), o.name(), o.host(),
                        o.state(), o.cpuPercent(), o.memoryPercent(), o.capacityBytes(), o.usedBytes()))
                .toList();
        hypervisors.submit(scope(request), new HypervisorService.Result(body.leaseId(), body.entityId(),
                body.errorCode(), body.tlsSha256(), objects));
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
