package com.platform.core.persistence;

import com.platform.core.domain.alert.AlertCurrent;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class AlertCurrentRepository {

    /**
     * Page order uses the alert primary key. {@code alert_id} does not change when an alert is
     * re-evaluated, so an offset page cannot skip or repeat a row merely because
     * {@code last_evaluated_at} moved. {@code last_evaluated_at} remains a filter, not the sort key.
     */
    static final String LIST_ORDER_BY = "alert_id DESC";

    private static final String COLUMNS = """
            alert_id, tenant_id, alert_key, entity_id, policy_id, policy_version_no,
            semantic_state, severity, confidence, lifecycle_state, assignee_ref, acked_by, acked_at,
            overlay_flags, occurrence_count, first_fired_at, last_evaluated_at, evidence_ref, incident_id
            """;

    private static final RowMapper<AlertCurrent> MAPPER = (rs, rowNum) -> new AlertCurrent(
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
            readFlags(rs.getArray("overlay_flags")),
            rs.getInt("occurrence_count"),
            JdbcTime.instant(rs.getTimestamp("first_fired_at")),
            JdbcTime.instant(rs.getTimestamp("last_evaluated_at")),
            rs.getString("evidence_ref"),
            rs.getObject("incident_id", UUID.class)
    );

    private final NamedParameterJdbcTemplate jdbc;

    public AlertCurrentRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AlertCurrent> find(UUID tenantId, UUID alertId) {
        List<AlertCurrent> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM platform.alert_current WHERE tenant_id = :tenantId AND alert_id = :alertId",
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("alertId", alertId),
                MAPPER
        );
        return rows.stream().findFirst();
    }

    public long count(UUID tenantId, String state, String severity, UUID entityId, Instant since) {
        MapSqlParameterSource params = params(tenantId, state, severity, entityId, since);
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM platform.alert_current" + where(state, severity, entityId, since),
                params,
                Long.class
        );
        return total == null ? 0L : total;
    }

    public List<AlertCurrent> list(
            UUID tenantId,
            String state,
            String severity,
            UUID entityId,
            Instant since,
            int limit,
            long offset
    ) {
        MapSqlParameterSource params = params(tenantId, state, severity, entityId, since)
                .addValue("limit", limit)
                .addValue("offset", offset);
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM platform.alert_current"
                        + where(state, severity, entityId, since)
                        + " ORDER BY " + LIST_ORDER_BY + " LIMIT :limit OFFSET :offset",
                params,
                MAPPER
        );
    }

    private static String where(String state, String severity, UUID entityId, Instant since) {
        StringBuilder sql = new StringBuilder(" WHERE tenant_id = :tenantId");
        if (state != null) {
            sql.append(" AND lifecycle_state = :state");
        } else {
            // A cleared threshold alert is CLOSED and leaves the default current list.
            sql.append(" AND lifecycle_state <> 'CLOSED'");
        }
        if (severity != null) {
            sql.append(" AND severity = :severity");
        }
        if (entityId != null) {
            sql.append(" AND entity_id = :entityId");
        }
        if (since != null) {
            sql.append(" AND last_evaluated_at >= :since");
        }
        return sql.toString();
    }

    private static MapSqlParameterSource params(
            UUID tenantId,
            String state,
            String severity,
            UUID entityId,
            Instant since
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("tenantId", tenantId);
        if (state != null) {
            params.addValue("state", state);
        }
        if (severity != null) {
            params.addValue("severity", severity);
        }
        if (entityId != null) {
            params.addValue("entityId", entityId);
        }
        if (since != null) {
            params.addValue("since", JdbcTime.ts(since));
        }
        return params;
    }

    private static List<String> readFlags(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object raw = array.getArray();
        if (!(raw instanceof Object[] values)) {
            return List.of();
        }
        List<String> flags = new ArrayList<>();
        for (Object value : values) {
            if (value != null) {
                flags.add(value.toString());
            }
        }
        return List.copyOf(flags);
    }
}
