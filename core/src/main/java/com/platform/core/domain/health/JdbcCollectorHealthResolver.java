package com.platform.core.domain.health;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PostgreSQL-backed collector health assessor evaluating Agent bindings and Sensor authority/watermarks
 * before target failure is asserted (Platform_22 §5).
 */
@Component
public class JdbcCollectorHealthResolver implements CollectorHealthPort {

    private final NamedParameterJdbcTemplate jdbc;
    private final Duration staleThreshold;

    public JdbcCollectorHealthResolver(
            NamedParameterJdbcTemplate jdbc,
            @Value("${platform.telemetry.read.freshness-threshold-seconds:300}") long freshnessSeconds
    ) {
        this.jdbc = jdbc;
        this.staleThreshold = Duration.ofSeconds(Math.max(60, freshnessSeconds * 2));
    }

    @Override
    public Map<UUID, CollectorHealthAssessment> assessEntities(
            UUID tenantId,
            List<UUID> entityIds,
            Instant evaluatedAt
    ) {
        if (tenantId == null || entityIds == null || entityIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CollectorHealthAssessment> result = new LinkedHashMap<>();
        try {
            Map<UUID, CollectorHealthAssessment> agentAssessments = assessAgents(tenantId, entityIds, evaluatedAt);
            Map<UUID, CollectorHealthAssessment> sensorAssessments = assessSensors(tenantId, entityIds, evaluatedAt);

            for (UUID entityId : entityIds) {
                CollectorHealthAssessment agent = agentAssessments.get(entityId);
                CollectorHealthAssessment sensor = sensorAssessments.get(entityId);
                if (agent != null && sensor != null) {
                    result.put(entityId, merge(agent, sensor));
                } else if (agent != null) {
                    result.put(entityId, agent);
                } else if (sensor != null) {
                    result.put(entityId, sensor);
                } else {
                    result.put(entityId, CollectorHealthAssessment.unknown("NO_ASSIGNED_COLLECTOR"));
                }
            }
        } catch (DataAccessException ex) {
            for (UUID entityId : entityIds) {
                result.put(entityId, CollectorHealthAssessment.unknown("COLLECTOR_STATE_UNAVAILABLE"));
            }
        }
        return Map.copyOf(result);
    }

    private Map<UUID, CollectorHealthAssessment> assessAgents(
            UUID tenantId,
            List<UUID> entityIds,
            Instant evaluatedAt
    ) {
        String sql = """
                SELECT eab.entity_id,
                       eab.agent_id,
                       eab.binding_state,
                       eab.last_heartbeat_at,
                       a.status AS agent_status
                  FROM platform.entity_agent_binding eab
                  JOIN platform.agent a
                    ON a.tenant_id = eab.tenant_id AND a.agent_id = eab.agent_id
                 WHERE eab.tenant_id = :tenantId
                   AND eab.entity_id IN (:entityIds)
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("entityIds", entityIds);

        Map<UUID, CollectorHealthAssessment> map = new HashMap<>();
        jdbc.query(sql, params, rs -> {
            UUID entityId = rs.getObject("entity_id", UUID.class);
            String agentId = rs.getString("agent_id");
            String bindingState = rs.getString("binding_state");
            String agentStatus = rs.getString("agent_status");
            Timestamp hbTs = rs.getTimestamp("last_heartbeat_at");
            Instant hb = hbTs == null ? null : hbTs.toInstant();

            if (!"ACTIVE".equals(agentStatus) || "REVOKED".equals(bindingState)) {
                map.put(entityId, new CollectorHealthAssessment(
                        CollectorHealthAssessment.OFFLINE, "AGENT_DISABLED_OR_REVOKED", agentId, hb));
                return;
            }
            if ("SECURITY_HOLD".equals(bindingState) || "PENDING_APPROVAL".equals(bindingState)) {
                map.put(entityId, new CollectorHealthAssessment(
                        CollectorHealthAssessment.DEGRADED, "AGENT_BINDING_" + bindingState, agentId, hb));
                return;
            }
            if (hb == null || Duration.between(hb, evaluatedAt).compareTo(staleThreshold) > 0) {
                map.put(entityId, new CollectorHealthAssessment(
                        CollectorHealthAssessment.OFFLINE, "AGENT_HEARTBEAT_STALE", agentId, hb));
                return;
            }
            map.put(entityId, new CollectorHealthAssessment(
                    CollectorHealthAssessment.HEALTHY, "AGENT_ACTIVE", agentId, hb));
        });
        return map;
    }

    private Map<UUID, CollectorHealthAssessment> assessSensors(
            UUID tenantId,
            List<UUID> entityIds,
            Instant evaluatedAt
    ) {
        String sql = """
                SELECT sae.entity_id,
                       s.sensor_id,
                       s.status AS sensor_status,
                       w.updated_at AS watermark_updated_at,
                       scs.observed_outcome AS control_outcome
                  FROM platform.sensor s
                  LEFT JOIN platform.sensor_allowed_entity sae
                    ON sae.tenant_id = s.tenant_id AND sae.sensor_id = s.sensor_id
                   AND sae.entity_id IN (:entityIds)
                  LEFT JOIN platform.sensor_telemetry_watermark w
                    ON w.tenant_id = s.tenant_id AND w.sensor_id = s.sensor_id
                  LEFT JOIN platform.sensor_control_state scs
                    ON scs.tenant_id = s.tenant_id AND scs.sensor_id = s.sensor_id
                 WHERE s.tenant_id = :tenantId
                   AND (s.allow_all_tenant_entities = TRUE OR sae.entity_id IS NOT NULL)
                 ORDER BY s.sensor_id ASC
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("entityIds", entityIds);

        List<SensorRow> rows = jdbc.query(sql, params, (rs, rowNum) -> new SensorRow(
                rs.getObject("entity_id", UUID.class),
                rs.getString("sensor_id"),
                rs.getString("sensor_status"),
                rs.getTimestamp("watermark_updated_at") == null ? null : rs.getTimestamp("watermark_updated_at").toInstant(),
                rs.getString("control_outcome")
        ));

        Map<UUID, CollectorHealthAssessment> result = new HashMap<>();
        SensorRow tenantWideBest = null;
        for (SensorRow row : rows) {
            CollectorHealthAssessment assessed = toSensorAssessment(row, evaluatedAt);
            if (row.entityId() != null) {
                result.merge(row.entityId(), assessed, JdbcCollectorHealthResolver::preferHealthier);
            } else if (tenantWideBest == null
                    || rankHealth(assessed.status()) > rankHealth(toSensorAssessment(tenantWideBest, evaluatedAt).status())) {
                tenantWideBest = row;
            }
        }
        if (tenantWideBest != null) {
            CollectorHealthAssessment shared = toSensorAssessment(tenantWideBest, evaluatedAt);
            for (UUID entityId : entityIds) {
                result.putIfAbsent(entityId, shared);
            }
        }
        return result;
    }

    private CollectorHealthAssessment toSensorAssessment(SensorRow row, Instant evaluatedAt) {
        if (!"ACTIVE".equals(row.sensorStatus())) {
            return new CollectorHealthAssessment(
                    CollectorHealthAssessment.OFFLINE, "SENSOR_" + row.sensorStatus(), row.sensorId(), row.watermarkAt());
        }
        if ("REJECTED".equals(row.controlOutcome())) {
            return new CollectorHealthAssessment(
                    CollectorHealthAssessment.DEGRADED, "SENSOR_CONTROL_REJECTED", row.sensorId(), row.watermarkAt());
        }
        if (row.watermarkAt() != null && Duration.between(row.watermarkAt(), evaluatedAt).compareTo(staleThreshold) > 0) {
            return new CollectorHealthAssessment(
                    CollectorHealthAssessment.OFFLINE, "SENSOR_WATERMARK_STALE", row.sensorId(), row.watermarkAt());
        }
        if (row.watermarkAt() == null) {
            return new CollectorHealthAssessment(
                    CollectorHealthAssessment.HEALTHY, "SENSOR_ACTIVE_NO_WATERMARK_YET", row.sensorId(), null);
        }
        return new CollectorHealthAssessment(
                CollectorHealthAssessment.HEALTHY, "SENSOR_ACTIVE", row.sensorId(), row.watermarkAt());
    }

    private static CollectorHealthAssessment merge(CollectorHealthAssessment agent, CollectorHealthAssessment sensor) {
        if (rankHealth(agent.status()) <= rankHealth(sensor.status())) {
            return agent;
        }
        return sensor;
    }

    private static CollectorHealthAssessment preferHealthier(CollectorHealthAssessment a, CollectorHealthAssessment b) {
        return rankHealth(a.status()) >= rankHealth(b.status()) ? a : b;
    }

    private static int rankHealth(String status) {
        return switch (status) {
            case CollectorHealthAssessment.HEALTHY -> 3;
            case CollectorHealthAssessment.DEGRADED -> 2;
            case CollectorHealthAssessment.UNKNOWN -> 1;
            default -> 0; // OFFLINE
        };
    }

    private record SensorRow(
            UUID entityId,
            String sensorId,
            String sensorStatus,
            Instant watermarkAt,
            String controlOutcome
    ) {
    }
}
