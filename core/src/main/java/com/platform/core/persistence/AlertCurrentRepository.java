package com.platform.core.persistence;

import com.platform.core.domain.alert.AlertCurrent;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class AlertCurrentRepository {

    private static final RowMapper<AlertCurrent> MAPPER = (rs, rowNum) -> {
        Array overlay = rs.getArray("overlay_flags");
        List<String> flags = List.of();
        if (overlay != null) {
            Object raw = overlay.getArray();
            if (raw instanceof String[] values) {
                flags = List.of(values);
            } else if (raw instanceof Object[] values) {
                flags = Arrays.stream(values).map(String::valueOf).toList();
            }
        }
        return new AlertCurrent(
                rs.getObject("alert_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("alert_key"),
                rs.getObject("entity_id", UUID.class),
                rs.getObject("policy_id", UUID.class),
                rs.getInt("policy_version_no"),
                rs.getString("semantic_state"),
                rs.getString("severity"),
                rs.getString("confidence"),
                rs.getString("lifecycle_state"),
                rs.getString("assignee_ref"),
                rs.getString("acked_by"),
                JdbcTime.instant(rs.getTimestamp("acked_at")),
                flags,
                rs.getInt("occurrence_count"),
                JdbcTime.instant(rs.getTimestamp("first_fired_at")),
                JdbcTime.instant(rs.getTimestamp("last_evaluated_at")),
                rs.getString("evidence_ref"),
                rs.getObject("incident_id", UUID.class),
                rs.getLong("version"),
                JdbcTime.instant(rs.getTimestamp("created_at")),
                JdbcTime.instant(rs.getTimestamp("updated_at"))
        );
    };

    private final NamedParameterJdbcTemplate jdbc;

    public AlertCurrentRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(AlertCurrent alert) {
        MapSqlParameterSource params = params(alert);
        jdbc.update("""
                INSERT INTO platform.alert_current (
                    alert_id, tenant_id, alert_key, entity_id, policy_id, policy_version_no,
                    semantic_state, severity, confidence, lifecycle_state, assignee_ref,
                    acked_by, acked_at, overlay_flags, occurrence_count, first_fired_at,
                    last_evaluated_at, evidence_ref, incident_id, version, created_at, updated_at
                ) VALUES (
                    :alertId, :tenantId, :alertKey, :entityId, :policyId, :policyVersionNo,
                    :semanticState, :severity, :confidence, :lifecycleState, :assigneeRef,
                    :ackedBy, :ackedAt, :overlayFlags, :occurrenceCount, :firstFiredAt,
                    :lastEvaluatedAt, :evidenceRef, :incidentId, :version, :createdAt, :updatedAt
                )
                """, params);
    }

    /**
     * Atomically inserts an open alert or skips cleanly without aborting the PostgreSQL transaction
     * if a concurrent writer won {@code uq_alert_current_open_key}.
     */
    public boolean insertIfNoOpenConflict(AlertCurrent alert) {
        int rows = jdbc.update("""
                INSERT INTO platform.alert_current (
                    alert_id, tenant_id, alert_key, entity_id, policy_id, policy_version_no,
                    semantic_state, severity, confidence, lifecycle_state, assignee_ref,
                    acked_by, acked_at, overlay_flags, occurrence_count, first_fired_at,
                    last_evaluated_at, evidence_ref, incident_id, version, created_at, updated_at
                ) VALUES (
                    :alertId, :tenantId, :alertKey, :entityId, :policyId, :policyVersionNo,
                    :semanticState, :severity, :confidence, :lifecycleState, :assigneeRef,
                    :ackedBy, :ackedAt, :overlayFlags, :occurrenceCount, :firstFiredAt,
                    :lastEvaluatedAt, :evidenceRef, :incidentId, :version, :createdAt, :updatedAt
                )
                ON CONFLICT (tenant_id, alert_key) WHERE lifecycle_state <> 'CLOSED' DO NOTHING
                """, params(alert));
        return rows > 0;
    }

    public Optional<AlertCurrent> findByTenantAndId(UUID tenantId, UUID alertId) {
        List<AlertCurrent> rows = jdbc.query(
                """
                SELECT * FROM platform.alert_current
                 WHERE tenant_id = :tenantId AND alert_id = :alertId
                """,
                Map.of("tenantId", tenantId, "alertId", alertId),
                MAPPER
        );
        return rows.stream().findFirst();
    }

    public Optional<AlertCurrent> findByTenantAndIdForUpdate(UUID tenantId, UUID alertId) {
        List<AlertCurrent> rows = jdbc.query(
                """
                SELECT * FROM platform.alert_current
                 WHERE tenant_id = :tenantId AND alert_id = :alertId
                   FOR UPDATE
                """,
                Map.of("tenantId", tenantId, "alertId", alertId),
                MAPPER
        );
        return rows.stream().findFirst();
    }

    public Optional<AlertCurrent> findOpenByTenantAndKeyForUpdate(UUID tenantId, String alertKey) {
        List<AlertCurrent> rows = jdbc.query(
                """
                SELECT * FROM platform.alert_current
                 WHERE tenant_id = :tenantId AND alert_key = :alertKey AND lifecycle_state <> 'CLOSED'
                   FOR UPDATE
                """,
                Map.of("tenantId", tenantId, "alertKey", alertKey),
                MAPPER
        );
        return rows.stream().findFirst();
    }

    public int updateAlertWithExpectedVersion(AlertCurrent alert, long expectedVersion) {
        MapSqlParameterSource params = params(alert).addValue("expectedVersion", expectedVersion);
        return jdbc.update("""
                UPDATE platform.alert_current
                   SET policy_version_no = :policyVersionNo,
                       semantic_state = :semanticState,
                       severity = :severity,
                       confidence = :confidence,
                       lifecycle_state = :lifecycleState,
                       assignee_ref = :assigneeRef,
                       acked_by = :ackedBy,
                       acked_at = :ackedAt,
                       overlay_flags = :overlayFlags,
                       occurrence_count = :occurrenceCount,
                       first_fired_at = :firstFiredAt,
                       last_evaluated_at = :lastEvaluatedAt,
                       evidence_ref = :evidenceRef,
                       incident_id = :incidentId,
                       version = version + 1,
                       updated_at = :updatedAt
                 WHERE tenant_id = :tenantId
                   AND alert_id = :alertId
                   AND version = :expectedVersion
                """, params);
    }

    public long countFiltered(
            UUID tenantId,
            String lifecycleState,
            String severity,
            String confidence,
            UUID entityId,
            UUID policyId,
            String assignee,
            String overlay
    ) {
        MapSqlParameterSource params = filterParams(
                tenantId, lifecycleState, severity, confidence, entityId, policyId, assignee, overlay);
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM platform.alert_current WHERE tenant_id = :tenantId"
                        + filterClause(lifecycleState, severity, confidence, entityId, policyId, assignee, overlay),
                params,
                Long.class
        );
        return total == null ? 0L : total;
    }

    public List<AlertCurrent> listFiltered(
            UUID tenantId,
            String lifecycleState,
            String severity,
            String confidence,
            UUID entityId,
            UUID policyId,
            String assignee,
            String overlay,
            int limit,
            long offset
    ) {
        MapSqlParameterSource params = filterParams(
                tenantId, lifecycleState, severity, confidence, entityId, policyId, assignee, overlay);
        params.addValue("limit", limit);
        params.addValue("offset", offset);
        return jdbc.query(
                """
                SELECT * FROM platform.alert_current
                 WHERE tenant_id = :tenantId
                """
                        + filterClause(lifecycleState, severity, confidence, entityId, policyId, assignee, overlay)
                        + """
                 ORDER BY last_evaluated_at DESC, alert_id DESC
                 LIMIT :limit OFFSET :offset
                """,
                params,
                MAPPER
        );
    }

    /**
     * Membership-sensitive collection revision for list ETag.
     * Combines row count, MAX(version), and MAX(updated_at) so insert/delete/content
     * changes are not invisible to a MAX(version)-only token.
     */
    public String collectionRevision(UUID tenantId) {
        Map<String, Object> row = jdbc.queryForMap(
                """
                SELECT COUNT(*)::bigint AS row_count,
                       COALESCE(MAX(version), 0)::bigint AS max_version,
                       COALESCE(EXTRACT(EPOCH FROM MAX(updated_at)) * 1000, 0)::bigint AS max_updated_ms
                  FROM platform.alert_current
                 WHERE tenant_id = :tenantId
                """,
                Map.of("tenantId", tenantId)
        );
        long count = ((Number) row.get("row_count")).longValue();
        long maxVersion = ((Number) row.get("max_version")).longValue();
        long maxUpdatedMs = ((Number) row.get("max_updated_ms")).longValue();
        return "c" + count + "-v" + maxVersion + "-u" + maxUpdatedMs;
    }

    private static String filterClause(
            String lifecycleState,
            String severity,
            String confidence,
            UUID entityId,
            UUID policyId,
            String assignee,
            String overlay
    ) {
        StringBuilder clause = new StringBuilder();
        if (lifecycleState != null) {
            clause.append(" AND lifecycle_state = :lifecycleState");
        }
        if (severity != null) {
            clause.append(" AND severity = :severity");
        }
        if (confidence != null) {
            clause.append(" AND confidence = :confidence");
        }
        if (entityId != null) {
            clause.append(" AND entity_id = :entityId");
        }
        if (policyId != null) {
            clause.append(" AND policy_id = :policyId");
        }
        if (assignee != null) {
            clause.append(" AND assignee_ref = :assignee");
        }
        if (overlay != null) {
            clause.append(" AND :overlay = ANY (overlay_flags)");
        }
        return clause.toString();
    }

    private static MapSqlParameterSource filterParams(
            UUID tenantId,
            String lifecycleState,
            String severity,
            String confidence,
            UUID entityId,
            UUID policyId,
            String assignee,
            String overlay
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("tenantId", tenantId);
        if (lifecycleState != null) {
            params.addValue("lifecycleState", lifecycleState);
        }
        if (severity != null) {
            params.addValue("severity", severity);
        }
        if (confidence != null) {
            params.addValue("confidence", confidence);
        }
        if (entityId != null) {
            params.addValue("entityId", entityId);
        }
        if (policyId != null) {
            params.addValue("policyId", policyId);
        }
        if (assignee != null) {
            params.addValue("assignee", assignee);
        }
        if (overlay != null) {
            params.addValue("overlay", overlay);
        }
        return params;
    }

    private MapSqlParameterSource params(AlertCurrent alert) {
        return new MapSqlParameterSource()
                .addValue("alertId", alert.alertId())
                .addValue("tenantId", alert.tenantId())
                .addValue("alertKey", alert.alertKey())
                .addValue("entityId", alert.entityId())
                .addValue("policyId", alert.policyId())
                .addValue("policyVersionNo", alert.policyVersionNo())
                .addValue("semanticState", alert.semanticState())
                .addValue("severity", alert.severity())
                .addValue("confidence", alert.confidence())
                .addValue("lifecycleState", alert.lifecycleState())
                .addValue("assigneeRef", alert.assigneeRef())
                .addValue("ackedBy", alert.ackedBy())
                .addValue("ackedAt", JdbcTime.ts(alert.ackedAt()))
                .addValue("overlayFlags", alert.overlayFlags() == null
                        ? new String[0]
                        : alert.overlayFlags().toArray(String[]::new))
                .addValue("occurrenceCount", alert.occurrenceCount())
                .addValue("firstFiredAt", JdbcTime.ts(alert.firstFiredAt()))
                .addValue("lastEvaluatedAt", JdbcTime.ts(alert.lastEvaluatedAt()))
                .addValue("evidenceRef", alert.evidenceRef())
                .addValue("incidentId", alert.incidentId())
                .addValue("version", alert.version())
                .addValue("createdAt", JdbcTime.ts(alert.createdAt()))
                .addValue("updatedAt", JdbcTime.ts(alert.updatedAt()));
    }
}
