package com.platform.core.persistence;

import com.platform.core.domain.intelligence.OperationalIntelligenceScheduleState;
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
public class OperationalIntelligencePipelineRepository {

    private static final RowMapper<OperationalIntelligenceScheduleState> MAPPER = (rs, rowNum) ->
            new OperationalIntelligenceScheduleState(
                    rs.getObject("tenant_id", UUID.class),
                    JdbcTime.instant(rs.getTimestamp("last_run_at")),
                    JdbcTime.instant(rs.getTimestamp("last_telemetry_at")),
                    rs.getString("last_status"),
                    rs.getString("last_error_code"),
                    rs.getInt("policies_evaluated"),
                    rs.getInt("alerts_touched"),
                    rs.getInt("incidents_touched"),
                    rs.getInt("rca_evaluated"),
                    rs.getInt("reports_executed"),
                    rs.getString("lease_owner"),
                    JdbcTime.instant(rs.getTimestamp("lease_expires_at")),
                    rs.getLong("version"),
                    JdbcTime.instant(rs.getTimestamp("updated_at"))
            );

    private final NamedParameterJdbcTemplate jdbc;

    public OperationalIntelligencePipelineRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<UUID> listCandidateTenants(int limit) {
        return jdbc.queryForList("""
                SELECT t.tenant_id
                  FROM platform.tenant t
                  LEFT JOIN platform.op_intel_schedule_state s
                    ON s.tenant_id = t.tenant_id
                 WHERE t.status = 'ACTIVE'
                   AND (
                        EXISTS (SELECT 1 FROM platform.alert_policy ap WHERE ap.tenant_id = t.tenant_id AND ap.lifecycle_state = 'ACTIVE')
                     OR EXISTS (SELECT 1 FROM platform.report_obligation ro WHERE ro.tenant_id = t.tenant_id AND ro.state = 'ACTIVE')
                     OR EXISTS (SELECT 1 FROM platform.alert_current ac WHERE ac.tenant_id = t.tenant_id AND ac.lifecycle_state <> 'CLOSED')
                     OR (s.last_telemetry_at IS NOT NULL AND (s.last_run_at IS NULL OR s.last_telemetry_at > s.last_run_at))
                     OR s.last_status IN ('FAILED', 'RUNNING')
                   )
                 ORDER BY
                    CASE
                        WHEN s.last_status IN ('FAILED', 'RUNNING')
                          OR (s.last_telemetry_at IS NOT NULL AND (s.last_run_at IS NULL OR s.last_telemetry_at > s.last_run_at))
                        THEN 0
                        ELSE 1
                    END ASC,
                    COALESCE(s.last_run_at, TIMESTAMPTZ '1970-01-01 00:00:00+00') ASC,
                    t.tenant_id ASC
                 LIMIT :limit
                """,
                Map.of("limit", Math.max(1, Math.min(limit, 200))),
                UUID.class);
    }

    public boolean tryClaimTenantLease(UUID tenantId, String leaseClaimId, Instant now, Instant leaseExpiresAt) {
        int rows = jdbc.update("""
                INSERT INTO platform.op_intel_schedule_state (
                    tenant_id, last_status, lease_owner, lease_expires_at, version, updated_at
                ) VALUES (
                    :tenantId, 'RUNNING', :leaseOwner, :leaseExpiresAt, 1, :now
                )
                ON CONFLICT (tenant_id) DO UPDATE SET
                    last_status = 'RUNNING',
                    lease_owner = EXCLUDED.lease_owner,
                    lease_expires_at = EXCLUDED.lease_expires_at,
                    version = platform.op_intel_schedule_state.version + 1,
                    updated_at = EXCLUDED.updated_at
                 WHERE platform.op_intel_schedule_state.lease_expires_at IS NULL
                    OR platform.op_intel_schedule_state.lease_expires_at < :now
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("leaseOwner", leaseClaimId)
                        .addValue("leaseExpiresAt", JdbcTime.ts(leaseExpiresAt))
                        .addValue("now", JdbcTime.ts(now)));
        return rows > 0;
    }

    public void recordTelemetryArrival(UUID tenantId, Instant observedAt, Instant now) {
        jdbc.update("""
                INSERT INTO platform.op_intel_schedule_state (
                    tenant_id, last_telemetry_at, last_status, version, updated_at
                ) VALUES (
                    :tenantId, :observedAt, 'IDLE', 1, :now
                )
                ON CONFLICT (tenant_id) DO UPDATE SET
                    last_telemetry_at = GREATEST(
                        COALESCE(platform.op_intel_schedule_state.last_telemetry_at, EXCLUDED.last_telemetry_at),
                        EXCLUDED.last_telemetry_at
                    ),
                    updated_at = EXCLUDED.updated_at
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("observedAt", JdbcTime.ts(observedAt))
                        .addValue("now", JdbcTime.ts(now)));
    }

    public boolean renewOrVerifyLease(UUID tenantId, String leaseClaimId, Instant now, Instant leaseExpiresAt) {
        int rows = jdbc.update("""
                UPDATE platform.op_intel_schedule_state
                   SET lease_expires_at = :leaseExpiresAt,
                       updated_at = :now
                 WHERE tenant_id = :tenantId
                   AND lease_owner = :leaseOwner
                   AND lease_expires_at IS NOT NULL
                   AND lease_expires_at >= :now
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("leaseOwner", leaseClaimId)
                        .addValue("leaseExpiresAt", JdbcTime.ts(leaseExpiresAt))
                        .addValue("now", JdbcTime.ts(now)));
        return rows > 0;
    }

    public int completeCycle(
            UUID tenantId,
            String leaseClaimId,
            Instant now,
            String status,
            String errorCode,
            int policiesEvaluated,
            int alertsTouched,
            int incidentsTouched,
            int rcaEvaluated,
            int reportsExecuted
    ) {
        return jdbc.update("""
                UPDATE platform.op_intel_schedule_state
                   SET last_run_at = :now,
                       last_status = :status,
                       last_error_code = :errorCode,
                       policies_evaluated = :policies,
                       alerts_touched = :alerts,
                       incidents_touched = :incidents,
                       rca_evaluated = :rca,
                       reports_executed = :reports,
                       lease_owner = NULL,
                       lease_expires_at = NULL,
                       version = version + 1,
                       updated_at = :now
                 WHERE tenant_id = :tenantId
                   AND lease_owner = :leaseOwner
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("leaseOwner", leaseClaimId)
                        .addValue("now", JdbcTime.ts(now))
                        .addValue("status", status)
                        .addValue("errorCode", errorCode)
                        .addValue("policies", policiesEvaluated)
                        .addValue("alerts", alertsTouched)
                        .addValue("incidents", incidentsTouched)
                        .addValue("rca", rcaEvaluated)
                        .addValue("reports", reportsExecuted));
    }

    public Optional<OperationalIntelligenceScheduleState> findByTenant(UUID tenantId) {
        return jdbc.query(
                "SELECT * FROM platform.op_intel_schedule_state WHERE tenant_id = :tenantId",
                Map.of("tenantId", tenantId),
                MAPPER).stream().findFirst();
    }
}
