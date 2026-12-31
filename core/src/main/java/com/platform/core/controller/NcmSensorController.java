package com.platform.core.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.NcmSensorService;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Sensor-facing NCM hand-off over mTLS. Payload claims grant nothing. */
@RestController
@RequestMapping("/api/v1/sensor/ncm")
public class NcmSensorController {

    /** A 4 MiB configuration in base64 plus a small envelope. */
    private static final int MAX_RESULT_BYTES = 6 * 1024 * 1024;

    private final NcmSensorService ncm;
    private final SensorAuthorityResolver authority;
    private final ObjectMapper mapper;

    public NcmSensorController(NcmSensorService ncm, SensorAuthorityResolver authority, ObjectMapper mapper) {
        this.ncm = ncm;
        this.authority = authority;
        this.mapper = mapper;
    }

    record ResultBody(@JsonProperty("job_id") UUID jobId, @JsonProperty("entity_id") UUID entityId,
                      @JsonProperty("lease_generation") long leaseGeneration,
                      @JsonProperty("status") String status, @JsonProperty("error_code") String errorCode,
                      @JsonProperty("host_key_sha256") String hostKeySha256,
                      @JsonProperty("content_b64") byte[] content) {
    }

    @PostMapping("/tasks")
    public ResponseEntity<Map<String, Object>> task(HttpServletRequest request) {
        SensorScope scope = scope(request);
        Map<String, Object> body = new LinkedHashMap<>();
        ncm.claim(scope).ifPresentOrElse(task -> {
            body.put("has_task", true);
            body.put("job_id", task.jobId());
            body.put("entity_id", task.entityId());
            body.put("lease_generation", task.leaseGeneration());
            body.put("vendor", task.vendor());
            body.put("address", task.address());
            body.put("port", task.port());
            body.put("username", task.username());
            body.put("auth_kind", task.authKind());
            body.put("secret_b64", task.secret());
            body.put("host_key_policy", task.hostKeyPolicy());
            if (task.hostKeySha256() != null) {
                body.put("host_key_sha256", task.hostKeySha256());
            }
        }, () -> body.put("has_task", false));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping("/results")
    public ResponseEntity<Map<String, Object>> result(HttpServletRequest request) throws IOException {
        SensorScope scope = scope(request);
        byte[] raw = request.getInputStream().readNBytes(MAX_RESULT_BYTES + 1);
        if (raw.length > MAX_RESULT_BYTES) {
            throw new DomainException("VALIDATION_FAILED", "Result body is too large");
        }
        ResultBody body;
        try {
            body = mapper.readerFor(ResultBody.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(raw);
        } catch (IOException e) {
            // The parser message can quote the payload, so it is not passed on.
            throw new DomainException("VALIDATION_FAILED", "Result body is invalid");
        }
        if (!"SUCCEEDED".equals(body.status()) && !"FAILED".equals(body.status())) {
            throw new DomainException("VALIDATION_FAILED", "status must be SUCCEEDED or FAILED");
        }
        String outcome = ncm.submit(scope, new NcmSensorService.Submission(body.jobId(), body.entityId(),
                body.leaseGeneration(), "SUCCEEDED".equals(body.status()), body.errorCode(),
                body.hostKeySha256(), body.content()));
        return ResponseEntity.ok(Map.of("status", outcome));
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
