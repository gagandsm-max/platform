package com.platform.core.domain.incident;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class IncidentReadService {

    static final int LIST_LIMIT = 100;

    public record Member(UUID alertId, UUID entityId, String entityName, String role, boolean suppressed,
                         String reason, Instant joinedAt, Instant leftAt) {
    }

    public record Incident(UUID incidentId, UUID rootEntityId, String rootName, String state, String cause,
                           String ruleVersion, Instant openedAt, Instant updatedAt, Instant resolvedAt,
                           String sensorId, Integer unmonitoredDevices, List<Member> members) {
    }

    private static final String SELECT = "SELECT i.*, COALESCE(e.display_name, 'Sensor ' || i.sensor_id) AS root_name FROM platform.incident i "
            + "LEFT JOIN platform.entity e ON e.tenant_id = i.tenant_id AND e.entity_id = i.root_entity_id "
            + "WHERE i.tenant_id = :tenant ";

    private final NamedParameterJdbcTemplate jdbc;

    public IncidentReadService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Unresolved first, then the newest. */
    @Transactional(value = "transactionManager", readOnly = true)
    public List<Incident> latest(UUID tenantId) {
        return read(SELECT + "ORDER BY (i.state = 'RESOLVED'), i.opened_at DESC LIMIT " + LIST_LIMIT,
                new MapSqlParameterSource("tenant", tenantId));
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public Optional<Incident> get(UUID tenantId, UUID incidentId) {
        return read(SELECT + "AND i.incident_id = :incident",
                new MapSqlParameterSource("tenant", tenantId).addValue("incident", incidentId)).stream().findFirst();
    }

    private List<Incident> read(String sql, MapSqlParameterSource params) {
        return jdbc.query(sql, params, (rs, n) -> {
            UUID id = rs.getObject("incident_id", UUID.class);
            return new Incident(id, rs.getObject("root_entity_id", UUID.class), rs.getString("root_name"),
                    rs.getString("state"), rs.getString("cause"), rs.getString("rule_version"),
                    instant(rs.getTimestamp("opened_at")), instant(rs.getTimestamp("updated_at")),
                    instant(rs.getTimestamp("resolved_at")), rs.getString("sensor_id"),
                    rs.getObject("unmonitored_devices", Integer.class), members(id));
        });
    }

    private List<Member> members(UUID incidentId) {
        return jdbc.query("SELECT m.*, e.display_name FROM platform.incident_member m "
                        + "JOIN platform.incident i ON i.incident_id = m.incident_id "
                        + "JOIN platform.entity e ON e.tenant_id = i.tenant_id AND e.entity_id = m.entity_id "
                        + "WHERE m.incident_id = :incident ORDER BY m.joined_at, m.causal_role, e.display_name",
                new MapSqlParameterSource("incident", incidentId),
                (rs, n) -> new Member(rs.getObject("alert_id", UUID.class), rs.getObject("entity_id", UUID.class),
                        rs.getString("display_name"), rs.getString("causal_role"), rs.getBoolean("suppressed"),
                        rs.getString("reason"), instant(rs.getTimestamp("joined_at")),
                        instant(rs.getTimestamp("left_at"))));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
