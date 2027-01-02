package com.platform.core.api;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Lists enrolled Sensors belonging to a tenant for operator device assignment. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/sensors")
public class TenantSensorController {

    private final NamedParameterJdbcTemplate jdbc;

    public TenantSensorController(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record TenantSensorSummary(
            String sensorId,
            UUID siteId,
            String role,
            String status,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    @GetMapping
    public List<TenantSensorSummary> list(@PathVariable UUID tenantId) {
        return jdbc.query("""
                SELECT sensor_id, site_id, role, status, created_at, updated_at
                  FROM platform.sensor
                 WHERE tenant_id = :tenantId
                 ORDER BY sensor_id
                """,
                new MapSqlParameterSource("tenantId", tenantId),
                (rs, n) -> new TenantSensorSummary(
                        rs.getString("sensor_id"),
                        rs.getObject("site_id", UUID.class),
                        rs.getString("role"),
                        rs.getString("status"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at").toInstant()));
    }
}
