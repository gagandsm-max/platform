package com.platform.core.controller;

import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;

/**
 * Tells a Sensor which exporter addresses belong to which devices: the primary IPv4 management
 * address of each active device the Sensor serves. The Sensor is identified by its client certificate.
 */
@RestController
@RequestMapping("/api/v1/sensor/flow")
public class FlowExporterSensorController {

    static final int MAX_EXPORTERS = 5000;

    private final NamedParameterJdbcTemplate jdbc;
    private final SensorAuthorityResolver authority;

    public FlowExporterSensorController(NamedParameterJdbcTemplate jdbc, SensorAuthorityResolver authority) {
        this.jdbc = jdbc;
        this.authority = authority;
    }

    @PostMapping("/exporters")
    public ResponseEntity<Map<String, Object>> exporters(HttpServletRequest request) {
        SensorScope scope = scope(request);
        return ResponseEntity.ok(Map.of("tenant_id", scope.tenantId().toString(), "exporters", list(scope)));
    }

    List<Map<String, String>> list(SensorScope scope) {
        return jdbc.query("""
                SELECT m.entity_id, m.address
                  FROM platform.sensor s
                  JOIN platform.entity_management_endpoint m
                    ON m.tenant_id = s.tenant_id AND m.is_primary AND m.address_type = 'IPV4'
                  JOIN platform.entity e
                    ON e.tenant_id = m.tenant_id AND e.entity_id = m.entity_id AND e.lifecycle_state = 'ACTIVE'
                 WHERE s.tenant_id = :tenant AND s.sensor_id = :sensor AND s.status = 'ACTIVE'
                   AND s.role IN ('NETWORK', 'STREAMING_EVENT')
                   AND (s.allow_all_tenant_entities OR EXISTS (
                        SELECT 1 FROM platform.sensor_allowed_entity a
                         WHERE a.tenant_id = s.tenant_id AND a.sensor_id = s.sensor_id
                           AND a.entity_id = m.entity_id))
                 ORDER BY m.entity_id LIMIT :limit
                """, new MapSqlParameterSource("tenant", scope.tenantId()).addValue("sensor", scope.sensorId())
                        .addValue("limit", MAX_EXPORTERS),
                (rs, n) -> Map.of("entity_id", rs.getString("entity_id"), "address", rs.getString("address")))
                .stream().filter(row -> scope.isEntityAllowed(row.get("entity_id"))).toList();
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
