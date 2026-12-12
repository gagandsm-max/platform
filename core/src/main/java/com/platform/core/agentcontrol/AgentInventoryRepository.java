package com.platform.core.agentcontrol;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Bounded tenant inventory projection; never selects certificate or credential columns. */
@Repository
public class AgentInventoryRepository {
    private static final String PROJECTION = """
            SELECT a.agent_id, a.tenant_id, a.site_id, a.status AS control_status,
                   b.entity_id, b.binding_state, b.system_name,
                   b.first_enrolled_at, b.last_heartbeat_at,
                   s.sensor_id, s.generation AS assignment_generation, s.status AS assignment_status
              FROM platform.agent a
              LEFT JOIN platform.entity_agent_binding b
                ON b.tenant_id=a.tenant_id AND b.agent_id=a.agent_id
              LEFT JOIN platform.agent_sensor_assignment s
                ON s.tenant_id=a.tenant_id AND s.agent_id=a.agent_id AND s.status='ACTIVE'
             WHERE a.tenant_id=:tenant
            """;
    private static final RowMapper<AgentInventoryRecord> ROW = (rs, row) ->
            new AgentInventoryRecord(
                    rs.getString("agent_id"), rs.getObject("tenant_id", UUID.class),
                    rs.getObject("site_id", UUID.class), rs.getString("control_status"),
                    rs.getObject("entity_id", UUID.class), rs.getString("binding_state"),
                    rs.getString("system_name"), instant(rs.getTimestamp("first_enrolled_at")),
                    instant(rs.getTimestamp("last_heartbeat_at")), rs.getString("sensor_id"),
                    rs.getObject("assignment_generation", Long.class), rs.getString("assignment_status"));

    private final NamedParameterJdbcTemplate jdbc;

    public AgentInventoryRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<AgentInventoryRecord> list(UUID tenantId, int limit, long offset) {
        return jdbc.query(PROJECTION + " ORDER BY a.agent_id LIMIT :limit OFFSET :offset",
                new MapSqlParameterSource("tenant", tenantId)
                        .addValue("limit", limit).addValue("offset", offset), ROW);
    }

    public long count(UUID tenantId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM platform.agent WHERE tenant_id=:tenant",
                new MapSqlParameterSource("tenant", tenantId), Long.class);
        if (count == null) {
            throw new IllegalStateException("Agent inventory count was not returned");
        }
        return count;
    }

    public Optional<AgentInventoryRecord> find(UUID tenantId, String agentId) {
        return jdbc.query(PROJECTION + " AND a.agent_id=:agent",
                new MapSqlParameterSource("tenant", tenantId).addValue("agent", agentId), ROW)
                .stream().findFirst();
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
