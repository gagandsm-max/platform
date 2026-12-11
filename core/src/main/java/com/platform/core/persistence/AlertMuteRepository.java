package com.platform.core.persistence;

import com.platform.core.domain.alert.AlertMute;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class AlertMuteRepository {

    private static final RowMapper<AlertMute> MAPPER = (rs, rowNum) -> new AlertMute(
            rs.getObject("mute_id", UUID.class),
            rs.getObject("tenant_id", UUID.class),
            rs.getString("principal_id"),
            rs.getString("team_ref"),
            rs.getString("target_type"),
            rs.getString("target_ref"),
            JdbcTime.instant(rs.getTimestamp("muted_until")),
            rs.getString("reason"),
            rs.getBoolean("active"),
            rs.getLong("version"),
            JdbcTime.instant(rs.getTimestamp("created_at")),
            JdbcTime.instant(rs.getTimestamp("updated_at"))
    );

    private final NamedParameterJdbcTemplate jdbc;

    public AlertMuteRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(AlertMute mute) {
        jdbc.update("""
                INSERT INTO platform.alert_mute (
                    mute_id, tenant_id, principal_id, team_ref, target_type, target_ref,
                    muted_until, reason, active, version, created_at, updated_at
                ) VALUES (
                    :muteId, :tenantId, :principalId, :teamRef, :targetType, :targetRef,
                    :mutedUntil, :reason, :active, :version, :createdAt, :updatedAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("muteId", mute.muteId())
                        .addValue("tenantId", mute.tenantId())
                        .addValue("principalId", mute.principalId())
                        .addValue("teamRef", mute.teamRef())
                        .addValue("targetType", mute.targetType())
                        .addValue("targetRef", mute.targetRef())
                        .addValue("mutedUntil", JdbcTime.ts(mute.mutedUntil()))
                        .addValue("reason", mute.reason())
                        .addValue("active", mute.active())
                        .addValue("version", mute.version())
                        .addValue("createdAt", JdbcTime.ts(mute.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(mute.updatedAt())));
    }

    public int deactivateForAlert(UUID tenantId, String targetRef, Instant updatedAt) {
        return jdbc.update("""
                UPDATE platform.alert_mute
                   SET active = FALSE, updated_at = :updatedAt, version = version + 1
                 WHERE tenant_id = :tenantId AND target_type = 'ALERT' AND target_ref = :targetRef AND active = TRUE
                """,
                Map.of("tenantId", tenantId, "targetRef", targetRef, "updatedAt", JdbcTime.ts(updatedAt)));
    }

    public List<AlertMute> listActive(UUID tenantId, Instant now) {
        return jdbc.query("""
                SELECT * FROM platform.alert_mute
                 WHERE tenant_id = :tenantId AND active = TRUE AND muted_until > :now
                 ORDER BY muted_until ASC
                """,
                Map.of("tenantId", tenantId, "now", JdbcTime.ts(now)),
                MAPPER);
    }
}
