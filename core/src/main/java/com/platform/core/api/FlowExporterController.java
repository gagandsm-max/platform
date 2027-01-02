package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Lets an operator accept flow exports from a device: the device joins the network Sensor's scope, and
 * the Sensor then accepts exports from its primary IPv4 management address.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class FlowExporterController {

    private final NamedParameterJdbcTemplate jdbc;
    private final SecurityAuditEmitter audit;

    public FlowExporterController(NamedParameterJdbcTemplate jdbc, SecurityAuditEmitter audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public record Settings(String sensorId) {
    }

    @PutMapping("/entities/{entityId}/flow-exporter")
    public Map<String, String> enable(@PathVariable UUID tenantId, @PathVariable UUID entityId,
                                      @RequestBody Settings settings) {
        if (settings.sensorId() == null || settings.sensorId().isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "sensorId is required");
        }
        MapSqlParameterSource key = new MapSqlParameterSource("tenant", tenantId)
                .addValue("entity", entityId).addValue("sensor", settings.sensorId());
        String address = jdbc.queryForList("""
                SELECT m.address FROM platform.entity_management_endpoint m
                  JOIN platform.entity e ON e.tenant_id = m.tenant_id AND e.entity_id = m.entity_id
                 WHERE m.tenant_id = :tenant AND m.entity_id = :entity AND m.is_primary
                   AND m.address_type = 'IPV4' AND e.lifecycle_state = 'ACTIVE'
                """, key, String.class).stream().findFirst().orElseThrow(() -> new DomainException(
                "VALIDATION_FAILED", "The device must be active and have a primary IPv4 management address"));
        if (jdbc.queryForList("""
                SELECT 1 FROM platform.sensor WHERE tenant_id = :tenant AND sensor_id = :sensor
                   AND status = 'ACTIVE' AND role IN ('NETWORK', 'STREAMING_EVENT')
                """, key).isEmpty()) {
            throw new DomainException("VALIDATION_FAILED", "Sensor is not active or cannot receive flows");
        }
        jdbc.update("""
                INSERT INTO platform.sensor_allowed_entity (tenant_id, sensor_id, entity_id, created_at)
                VALUES (:tenant, :sensor, :entity, clock_timestamp())
                ON CONFLICT (tenant_id, sensor_id, entity_id) DO NOTHING
                """, key);
        audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.FLOW_EXPORTER_ENABLE,
                AuditOutcome.SUCCESS, tenantId, "FLOW_EXPORTER_ENABLED",
                Map.of("entity_id", entityId.toString(), "sensor_id", settings.sensorId()));
        return Map.of("entityId", entityId.toString(), "sensorId", settings.sensorId(), "address", address);
    }
}
