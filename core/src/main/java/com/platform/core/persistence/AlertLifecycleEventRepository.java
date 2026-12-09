package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class AlertLifecycleEventRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<AlertLifecycleEvent> rowMapper;

    public AlertLifecycleEventRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rowMapper = (rs, rowNum) -> {
            String detailJson = rs.getString("detail");
            Map<String, Object> detail = Map.of();
            if (detailJson != null && !detailJson.isBlank()) {
                try {
                    detail = this.mapper.readValue(detailJson, new TypeReference<>() {});
                } catch (Exception ignored) {
                    detail = Map.of();
                }
            }
            return new AlertLifecycleEvent(
                    rs.getObject("event_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getObject("alert_id", UUID.class),
                    rs.getLong("seq"),
                    rs.getString("from_state"),
                    rs.getString("to_state"),
                    rs.getString("actor_type"),
                    rs.getString("actor_id"),
                    rs.getString("reason"),
                    detail,
                    JdbcTime.instant(rs.getTimestamp("occurred_at"))
            );
        };
    }

    public long nextSeqForAlert(UUID tenantId, UUID alertId) {
        Long max = jdbc.queryForObject(
                """
                SELECT COALESCE(MAX(seq), 0)::bigint
                  FROM platform.alert_lifecycle_event
                 WHERE tenant_id = :tenantId AND alert_id = :alertId
                """,
                Map.of("tenantId", tenantId, "alertId", alertId),
                Long.class
        );
        return (max == null ? 0L : max) + 1L;
    }

    public void append(AlertLifecycleEvent event) {
        String detailJson;
        try {
            detailJson = mapper.writeValueAsString(event.detail() == null ? Map.of() : event.detail());
        } catch (Exception e) {
            detailJson = "{}";
        }
        jdbc.update("""
                INSERT INTO platform.alert_lifecycle_event (
                    event_id, tenant_id, alert_id, seq, from_state, to_state,
                    actor_type, actor_id, reason, detail, occurred_at
                ) VALUES (
                    :eventId, :tenantId, :alertId, :seq, :fromState, :toState,
                    :actorType, :actorId, :reason, CAST(:detail AS JSONB), :occurredAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("eventId", event.eventId())
                        .addValue("tenantId", event.tenantId())
                        .addValue("alertId", event.alertId())
                        .addValue("seq", event.seq())
                        .addValue("fromState", event.fromState())
                        .addValue("toState", event.toState())
                        .addValue("actorType", event.actorType())
                        .addValue("actorId", event.actorId())
                        .addValue("reason", event.reason())
                        .addValue("detail", detailJson)
                        .addValue("occurredAt", JdbcTime.ts(event.occurredAt())));
    }

    public List<AlertLifecycleEvent> listForAlert(UUID tenantId, UUID alertId) {
        return jdbc.query("""
                SELECT * FROM platform.alert_lifecycle_event
                 WHERE tenant_id = :tenantId AND alert_id = :alertId
                 ORDER BY seq ASC
                """,
                Map.of("tenantId", tenantId, "alertId", alertId),
                rowMapper);
    }

    public List<AlertLifecycleEvent> listByTenant(UUID tenantId, int limit) {
        return jdbc.query("""
                SELECT * FROM platform.alert_lifecycle_event
                 WHERE tenant_id = :tenantId
                 ORDER BY occurred_at DESC, seq DESC
                 LIMIT :limit
                """,
                Map.of("tenantId", tenantId, "limit", Math.max(1, Math.min(limit, 5000))),
                rowMapper);
    }

    /** OI7-01: Scoped bounded query so unrelated tenant events never evict an older incident's history. */
    public List<AlertLifecycleEvent> listForAlertsInWindow(
            UUID tenantId,
            Collection<UUID> alertIds,
            Instant fromInclusive,
            Instant toInclusive,
            int limit
    ) {
        if (alertIds == null || alertIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT * FROM platform.alert_lifecycle_event
                 WHERE tenant_id = :tenantId
                   AND alert_id IN (:alertIds)
                   AND occurred_at >= :fromTs
                   AND occurred_at <= :toTs
                 ORDER BY occurred_at ASC, seq ASC
                 LIMIT :limit
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("alertIds", alertIds)
                        .addValue("fromTs", JdbcTime.ts(fromInclusive))
                        .addValue("toTs", JdbcTime.ts(toInclusive))
                        .addValue("limit", Math.max(1, Math.min(limit, 5000))),
                rowMapper);
    }
}
