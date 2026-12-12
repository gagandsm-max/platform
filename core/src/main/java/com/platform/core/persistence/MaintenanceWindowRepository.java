package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.alert.MaintenanceWindow;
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
public class MaintenanceWindowRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<MaintenanceWindow> rowMapper;

    public MaintenanceWindowRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rowMapper = (rs, rowNum) -> {
            Map<String, Object> scope = Map.of();
            String json = rs.getString("scope");
            if (json != null && !json.isBlank()) {
                try {
                    scope = this.mapper.readValue(json, new TypeReference<>() {});
                } catch (Exception ignored) {
                    scope = Map.of();
                }
            }
            return new MaintenanceWindow(
                    rs.getObject("window_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    scope,
                    rs.getString("timezone"),
                    rs.getString("recurrence"),
                    JdbcTime.instant(rs.getTimestamp("starts_at")),
                    JdbcTime.instant(rs.getTimestamp("ends_at")),
                    rs.getString("effect"),
                    rs.getString("state"),
                    rs.getString("reason"),
                    rs.getString("ticket_ref"),
                    JdbcTime.instant(rs.getTimestamp("ended_early_at")),
                    rs.getLong("version"),
                    JdbcTime.instant(rs.getTimestamp("created_at")),
                    JdbcTime.instant(rs.getTimestamp("updated_at")),
                    rs.getString("created_by")
            );
        };
    }

    public void insert(MaintenanceWindow w) {
        jdbc.update("""
                INSERT INTO platform.maintenance_window (
                    window_id, tenant_id, scope, timezone, recurrence, starts_at, ends_at,
                    effect, state, reason, ticket_ref, ended_early_at, version,
                    created_at, updated_at, created_by
                ) VALUES (
                    :windowId, :tenantId, CAST(:scope AS JSONB), :timezone, :recurrence, :startsAt, :endsAt,
                    :effect, :state, :reason, :ticketRef, :endedEarlyAt, :version,
                    :createdAt, :updatedAt, :createdBy
                )
                """,
                new MapSqlParameterSource()
                        .addValue("windowId", w.windowId())
                        .addValue("tenantId", w.tenantId())
                        .addValue("scope", writeJson(w.scope()))
                        .addValue("timezone", w.timezone())
                        .addValue("recurrence", w.recurrence())
                        .addValue("startsAt", JdbcTime.ts(w.startsAt()))
                        .addValue("endsAt", JdbcTime.ts(w.endsAt()))
                        .addValue("effect", w.effect())
                        .addValue("state", w.state())
                        .addValue("reason", w.reason())
                        .addValue("ticketRef", w.ticketRef())
                        .addValue("endedEarlyAt", JdbcTime.ts(w.endedEarlyAt()))
                        .addValue("version", w.version())
                        .addValue("createdAt", JdbcTime.ts(w.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(w.updatedAt()))
                        .addValue("createdBy", w.createdBy()));
    }

    public Optional<MaintenanceWindow> findByTenantAndId(UUID tenantId, UUID windowId) {
        return jdbc.query(
                "SELECT * FROM platform.maintenance_window WHERE tenant_id = :tenantId AND window_id = :windowId",
                Map.of("tenantId", tenantId, "windowId", windowId),
                rowMapper).stream().findFirst();
    }

    public List<MaintenanceWindow> listByTenant(UUID tenantId, String state) {
        if (state == null) {
            return jdbc.query(
                    "SELECT * FROM platform.maintenance_window WHERE tenant_id = :tenantId ORDER BY starts_at DESC",
                    Map.of("tenantId", tenantId), rowMapper);
        }
        return jdbc.query(
                "SELECT * FROM platform.maintenance_window WHERE tenant_id = :tenantId AND state = :state ORDER BY starts_at DESC",
                Map.of("tenantId", tenantId, "state", state), rowMapper);
    }

    public int updateState(UUID tenantId, UUID windowId, String state, Instant endedEarlyAt, long expectedVersion, Instant now) {
        return jdbc.update("""
                UPDATE platform.maintenance_window
                   SET state = :state,
                       ended_early_at = COALESCE(:endedEarlyAt, ended_early_at),
                       version = version + 1,
                       updated_at = :now
                 WHERE tenant_id = :tenantId AND window_id = :windowId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("windowId", windowId)
                        .addValue("state", state)
                        .addValue("endedEarlyAt", JdbcTime.ts(endedEarlyAt))
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("now", JdbcTime.ts(now)));
    }

    public int updateWindow(
            UUID tenantId,
            UUID windowId,
            Instant startsAt,
            Instant endsAt,
            String effect,
            String reason,
            String ticketRef,
            long expectedVersion,
            Instant now
    ) {
        return jdbc.update("""
                UPDATE platform.maintenance_window
                   SET starts_at = COALESCE(:startsAt, starts_at),
                       ends_at = COALESCE(:endsAt, ends_at),
                       effect = COALESCE(:effect, effect),
                       reason = COALESCE(:reason, reason),
                       ticket_ref = COALESCE(:ticketRef, ticket_ref),
                       version = version + 1,
                       updated_at = :now
                 WHERE tenant_id = :tenantId AND window_id = :windowId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("windowId", windowId)
                        .addValue("startsAt", JdbcTime.ts(startsAt))
                        .addValue("endsAt", JdbcTime.ts(endsAt))
                        .addValue("effect", effect)
                        .addValue("reason", reason)
                        .addValue("ticketRef", ticketRef)
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("now", JdbcTime.ts(now)));
    }

    private String writeJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj == null ? Map.of() : obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
