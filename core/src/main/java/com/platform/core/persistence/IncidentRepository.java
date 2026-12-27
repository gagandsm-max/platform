package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentEvent;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class IncidentRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<Incident> incidentMapper;
    private final RowMapper<IncidentEvent> eventMapper;

    public IncidentRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.incidentMapper = (rs, rowNum) -> new Incident(
                rs.getObject("incident_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("correlation_key"),
                rs.getString("title"),
                rs.getString("state"),
                rs.getString("priority"),
                rs.getString("owner_ref"),
                parseMap(rs.getString("root_scope")),
                rs.getString("rca_status"),
                rs.getString("itsm_sync_state"),
                JdbcTime.instant(rs.getTimestamp("opened_at")),
                JdbcTime.instant(rs.getTimestamp("resolved_at")),
                JdbcTime.instant(rs.getTimestamp("closed_at")),
                rs.getObject("reopen_of", UUID.class),
                rs.getLong("version"),
                JdbcTime.instant(rs.getTimestamp("created_at")),
                JdbcTime.instant(rs.getTimestamp("updated_at"))
        );
        this.eventMapper = (rs, rowNum) -> new IncidentEvent(
                rs.getObject("event_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("incident_id", UUID.class),
                rs.getLong("seq"),
                rs.getString("type"),
                rs.getString("actor"),
                rs.getString("reason"),
                parseMap(rs.getString("detail")),
                JdbcTime.instant(rs.getTimestamp("occurred_at"))
        );
    }

    public void insert(Incident inc) {
        jdbc.update("""
                INSERT INTO platform.incident (
                    incident_id, tenant_id, correlation_key, title, state, priority, owner_ref,
                    root_scope, rca_status, itsm_sync_state, opened_at, resolved_at, closed_at,
                    reopen_of, version, created_at, updated_at
                ) VALUES (
                    :incidentId, :tenantId, :correlationKey, :title, :state, :priority, :ownerRef,
                    CAST(:rootScope AS JSONB), :rcaStatus, :itsmSyncState, :openedAt, :resolvedAt, :closedAt,
                    :reopenOf, :version, :createdAt, :updatedAt
                )
                """, incidentParams(inc));
    }

    public boolean insertIfNoOpenConflict(Incident inc) {
        int rows = jdbc.update("""
                INSERT INTO platform.incident (
                    incident_id, tenant_id, correlation_key, title, state, priority, owner_ref,
                    root_scope, rca_status, itsm_sync_state, opened_at, resolved_at, closed_at,
                    reopen_of, version, created_at, updated_at
                ) VALUES (
                    :incidentId, :tenantId, :correlationKey, :title, :state, :priority, :ownerRef,
                    CAST(:rootScope AS JSONB), :rcaStatus, :itsmSyncState, :openedAt, :resolvedAt, :closedAt,
                    :reopenOf, :version, :createdAt, :updatedAt
                )
                ON CONFLICT (tenant_id, correlation_key) WHERE state IN ('OPEN', 'ACKNOWLEDGED', 'INVESTIGATING') DO NOTHING
                """, incidentParams(inc));
        return rows > 0;
    }

    private MapSqlParameterSource incidentParams(Incident inc) {
        return new MapSqlParameterSource()
                .addValue("incidentId", inc.incidentId())
                .addValue("tenantId", inc.tenantId())
                .addValue("correlationKey", inc.correlationKey())
                .addValue("title", inc.title())
                .addValue("state", inc.state())
                .addValue("priority", inc.priority())
                .addValue("ownerRef", inc.ownerRef())
                .addValue("rootScope", writeJson(inc.rootScope()))
                .addValue("rcaStatus", inc.rcaStatus())
                .addValue("itsmSyncState", inc.itsmSyncState())
                .addValue("openedAt", JdbcTime.ts(inc.openedAt()))
                .addValue("resolvedAt", JdbcTime.ts(inc.resolvedAt()))
                .addValue("closedAt", JdbcTime.ts(inc.closedAt()))
                .addValue("reopenOf", inc.reopenOf())
                .addValue("version", inc.version())
                .addValue("createdAt", JdbcTime.ts(inc.createdAt()))
                .addValue("updatedAt", JdbcTime.ts(inc.updatedAt()));
    }

    public Optional<Incident> findByTenantAndId(UUID tenantId, UUID incidentId) {
        return jdbc.query(
                "SELECT * FROM platform.incident WHERE tenant_id = :tenantId AND incident_id = :incidentId",
                Map.of("tenantId", tenantId, "incidentId", incidentId),
                incidentMapper).stream().findFirst();
    }

    public Optional<Incident> findByTenantAndIdForUpdate(UUID tenantId, UUID incidentId) {
        return jdbc.query(
                "SELECT * FROM platform.incident WHERE tenant_id = :tenantId AND incident_id = :incidentId FOR UPDATE",
                Map.of("tenantId", tenantId, "incidentId", incidentId),
                incidentMapper).stream().findFirst();
    }

    public Optional<Incident> findOpenByCorrelationKeyForUpdate(UUID tenantId, String correlationKey) {
        return jdbc.query("""
                SELECT * FROM platform.incident
                 WHERE tenant_id = :tenantId
                   AND correlation_key = :correlationKey
                   AND state IN ('OPEN', 'ACKNOWLEDGED', 'INVESTIGATING')
                   FOR UPDATE
                """,
                Map.of("tenantId", tenantId, "correlationKey", correlationKey),
                incidentMapper).stream().findFirst();
    }

    public List<Incident> listByTenant(
            UUID tenantId, String state, String priority, String ownerRef, int limit, long offset
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("limit", limit)
                .addValue("offset", offset);
        StringBuilder sql = new StringBuilder("SELECT * FROM platform.incident WHERE tenant_id = :tenantId");
        if (state != null) {
            sql.append(" AND state = :state");
            params.addValue("state", state);
        }
        if (priority != null) {
            sql.append(" AND priority = :priority");
            params.addValue("priority", priority);
        }
        if (ownerRef != null) {
            sql.append(" AND owner_ref = :ownerRef");
            params.addValue("ownerRef", ownerRef);
        }
        sql.append(" ORDER BY opened_at DESC, incident_id DESC LIMIT :limit OFFSET :offset");
        return jdbc.query(sql.toString(), params, incidentMapper);
    }

    public int updateIncidentStateWithVersionCheck(
            UUID tenantId,
            UUID incidentId,
            String state,
            String priority,
            String ownerRef,
            String rcaStatus,
            Instant resolvedAt,
            Instant closedAt,
            long expectedVersion,
            Instant updatedAt
    ) {
        return jdbc.update("""
                UPDATE platform.incident
                   SET state = COALESCE(:state, state),
                       priority = COALESCE(:priority, priority),
                       owner_ref = COALESCE(:ownerRef, owner_ref),
                       rca_status = COALESCE(:rcaStatus, rca_status),
                       resolved_at = CASE
                           WHEN :state IN ('OPEN', 'ACKNOWLEDGED', 'INVESTIGATING') THEN NULL
                           ELSE COALESCE(:resolvedAt, resolved_at)
                       END,
                       closed_at = CASE
                           WHEN :state IN ('OPEN', 'ACKNOWLEDGED', 'INVESTIGATING') THEN NULL
                           ELSE COALESCE(:closedAt, closed_at)
                       END,
                       version = version + 1,
                       updated_at = :updatedAt
                 WHERE tenant_id = :tenantId AND incident_id = :incidentId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("incidentId", incidentId)
                        .addValue("state", state)
                        .addValue("priority", priority)
                        .addValue("ownerRef", ownerRef)
                        .addValue("rcaStatus", rcaStatus)
                        .addValue("resolvedAt", JdbcTime.ts(resolvedAt))
                        .addValue("closedAt", JdbcTime.ts(closedAt))
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("updatedAt", JdbcTime.ts(updatedAt)));
    }

    public void linkAlert(UUID incidentId, UUID alertId, UUID tenantId, Instant linkedAt, String linkedBy) {
        jdbc.update("""
                INSERT INTO platform.incident_alert_link (
                    incident_id, alert_id, tenant_id, linked_at, linked_by, link_state
                ) VALUES (
                    :incidentId, :alertId, :tenantId, :linkedAt, :linkedBy, 'ACTIVE'
                )
                ON CONFLICT (incident_id, alert_id) DO UPDATE SET
                    link_state = 'ACTIVE',
                    linked_at = EXCLUDED.linked_at,
                    linked_by = EXCLUDED.linked_by
                """,
                Map.of("incidentId", incidentId, "alertId", alertId, "tenantId", tenantId,
                        "linkedAt", JdbcTime.ts(linkedAt), "linkedBy", linkedBy));
    }

    public int unlinkAlert(UUID tenantId, UUID incidentId, UUID alertId) {
        return jdbc.update("""
                UPDATE platform.incident_alert_link
                   SET link_state = 'REMOVED'
                 WHERE tenant_id = :tenantId AND incident_id = :incidentId
                   AND alert_id = :alertId AND link_state = 'ACTIVE'
                """,
                Map.of("tenantId", tenantId, "incidentId", incidentId, "alertId", alertId));
    }

    public List<UUID> listLinkedAlertIds(UUID tenantId, UUID incidentId) {
        return jdbc.queryForList("""
                SELECT alert_id FROM platform.incident_alert_link
                 WHERE tenant_id = :tenantId AND incident_id = :incidentId AND link_state = 'ACTIVE'
                 ORDER BY linked_at ASC
                """,
                Map.of("tenantId", tenantId, "incidentId", incidentId), UUID.class);
    }

    public List<UUID> listLinkedAlertIdsBounded(UUID tenantId, UUID incidentId, int limit) {
        return jdbc.queryForList("""
                SELECT alert_id FROM platform.incident_alert_link
                 WHERE tenant_id = :tenantId AND incident_id = :incidentId AND link_state = 'ACTIVE'
                 ORDER BY linked_at ASC
                 LIMIT :limit
                """,
                Map.of("tenantId", tenantId, "incidentId", incidentId, "limit", Math.max(1, limit)), UUID.class);
    }

    public Optional<UUID> findActiveIncidentForAlert(UUID tenantId, UUID alertId) {
        return jdbc.queryForList("""
                SELECT incident_id FROM platform.incident_alert_link
                 WHERE tenant_id = :tenantId AND alert_id = :alertId AND link_state = 'ACTIVE'
                """,
                Map.of("tenantId", tenantId, "alertId", alertId), UUID.class).stream().findFirst();
    }

    public long nextSeqForIncident(UUID tenantId, UUID incidentId) {
        Long max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seq), 0)::bigint FROM platform.incident_event WHERE tenant_id = :tenantId AND incident_id = :incidentId",
                Map.of("tenantId", tenantId, "incidentId", incidentId), Long.class);
        return (max == null ? 0L : max) + 1L;
    }

    public void appendEvent(IncidentEvent event) {
        jdbc.update("""
                INSERT INTO platform.incident_event (
                    event_id, tenant_id, incident_id, seq, type, actor, reason, detail, occurred_at
                ) VALUES (
                    :eventId, :tenantId, :incidentId, :seq, :type, :actor, :reason, CAST(:detail AS JSONB), :occurredAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("eventId", event.eventId())
                        .addValue("tenantId", event.tenantId())
                        .addValue("incidentId", event.incidentId())
                        .addValue("seq", event.seq())
                        .addValue("type", event.type())
                        .addValue("actor", event.actor())
                        .addValue("reason", event.reason())
                        .addValue("detail", writeJson(event.detail()))
                        .addValue("occurredAt", JdbcTime.ts(event.occurredAt())));
    }

    public List<IncidentEvent> listEvents(UUID tenantId, UUID incidentId) {
        return jdbc.query("""
                SELECT * FROM platform.incident_event
                 WHERE tenant_id = :tenantId AND incident_id = :incidentId
                 ORDER BY seq ASC
                """,
                Map.of("tenantId", tenantId, "incidentId", incidentId),
                eventMapper);
    }

    public List<IncidentEvent> listEventsBounded(UUID tenantId, UUID incidentId, int limit) {
        return jdbc.query("""
                SELECT * FROM platform.incident_event
                 WHERE tenant_id = :tenantId AND incident_id = :incidentId
                 ORDER BY seq ASC
                 LIMIT :limit
                """,
                Map.of("tenantId", tenantId, "incidentId", incidentId, "limit", Math.max(1, limit)),
                eventMapper);
    }

    public List<IncidentEvent> listPinnedEventsBounded(UUID tenantId, UUID incidentId, int limit) {
        return jdbc.query("""
                SELECT * FROM platform.incident_event
                 WHERE tenant_id = :tenantId AND incident_id = :incidentId AND type = 'FLIGHT_RECORDER_PINNED'
                 ORDER BY seq DESC
                 LIMIT :limit
                """,
                Map.of("tenantId", tenantId, "incidentId", incidentId, "limit", Math.max(1, limit)),
                eventMapper);
    }

    public Optional<IncidentEvent> findPinnedEventByWindowId(UUID tenantId, UUID incidentId, UUID evidenceWindowId) {
        return jdbc.query("""
                SELECT * FROM platform.incident_event
                 WHERE tenant_id = :tenantId
                   AND incident_id = :incidentId
                   AND type = 'FLIGHT_RECORDER_PINNED'
                   AND detail->>'evidenceWindowId' = :windowId
                 ORDER BY seq DESC
                 LIMIT 1
                """,
                Map.of("tenantId", tenantId, "incidentId", incidentId,
                        "windowId", evidenceWindowId.toString()),
                eventMapper).stream().findFirst();
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(json);
            if (root == null || root.isNull()) {
                return Map.of();
            }
            if (!root.isObject()) {
                throw new IllegalStateException("Expected JSON object in IncidentRepository column");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = (Map<String, Object>) jsonNodeToJava(root);
            return parsed;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception e) {
            throw new IllegalStateException("Corrupted JSON payload in IncidentRepository", e);
        }
    }

    private static Object jsonNodeToJava(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isObject()) {
            java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                map.put(entry.getKey(), jsonNodeToJava(entry.getValue()));
            }
            return map;
        }
        if (node.isArray()) {
            java.util.ArrayList<Object> list = new java.util.ArrayList<>(node.size());
            for (var item : node) {
                list.add(jsonNodeToJava(item));
            }
            return list;
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber()) {
            if (node.canConvertToInt()) {
                return node.intValue();
            }
            if (node.canConvertToLong()) {
                return node.longValue();
            }
            return node.bigIntegerValue();
        }
        if (node.isFloatingPointNumber()) {
            return node.doubleValue();
        }
        if (node.isNumber()) {
            return node.numberValue();
        }
        return node.asText();
    }

    private String writeJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj == null ? Map.of() : obj);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize IncidentRepository JSON payload", e);
        }
    }
}
