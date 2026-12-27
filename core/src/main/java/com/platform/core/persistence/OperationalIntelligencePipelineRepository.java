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
import java.util.function.Supplier;
import com.platform.core.domain.DomainException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

    private final TransactionTemplate transactions;

    public OperationalIntelligencePipelineRepository(NamedParameterJdbcTemplate jdbc,
                                                     TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    /** Lock the exact claim through all REQUIRED mutations and PostgreSQL commit.
     * A replacement claimant cannot pass this row lock, including after wall-clock expiry.
     * Expiry before the final commit callback rolls back every mutation in this cycle.
     */
    public <T> T executeFencedCycle(UUID tenantId, String claimId, Supplier<T> cycle) {
        return transactions.execute(status -> {
            List<Instant> expiries = jdbc.query("""
                    SELECT lease_expires_at FROM platform.op_intel_schedule_state
                     WHERE tenant_id = :tenant AND lease_owner = :owner
                       AND lease_expires_at > clock_timestamp()
                     FOR UPDATE NOWAIT
                    """, Map.of("tenant", tenantId, "owner", claimId),
                    (rs, n) -> JdbcTime.instant(rs.getTimestamp("lease_expires_at")));
            if (expiries.size() != 1) {
                throw staleLease();
            }
            Instant expiry = expiries.getFirst();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) {
                    Boolean active = jdbc.queryForObject(
                            "SELECT clock_timestamp() < :expiry", Map.of("expiry", JdbcTime.ts(expiry)), Boolean.class);
                    if (!Boolean.TRUE.equals(active)) {
                        throw staleLease();
                    }
                }
            });
            return cycle.get();
        });
    }

    private static DomainException staleLease() {
        return new DomainException("STALE_LEASE_LOST", "Operational intelligence claim expired or was replaced");
    }

    public List<UUID> listActiveTenantsAfter(UUID cursor, int limit) {
        return jdbc.queryForList("""
                SELECT tenant_id FROM platform.tenant
                 WHERE status = 'ACTIVE' AND (CAST(:cursor AS uuid) IS NULL OR tenant_id > CAST(:cursor AS uuid))
                 ORDER BY tenant_id LIMIT :limit
                """, new MapSqlParameterSource("cursor", cursor).addValue("limit", Math.max(1, limit)), UUID.class);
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
                     OR (s.last_status = 'PARTIAL' AND s.last_error_code LIKE 'PREFETCH_DEFERRED%')
                   )
                 ORDER BY
                    CASE
                        WHEN s.last_status IN ('FAILED', 'RUNNING')
                          OR (s.last_status = 'PARTIAL' AND s.last_error_code LIKE 'PREFETCH_DEFERRED%')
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
        long millis=java.time.Duration.between(now,leaseExpiresAt).toMillis();
        if(millis<=0)throw new IllegalArgumentException("Positive bounded lease duration required");
        int rows=jdbc.update("""
                WITH authority_clock AS (SELECT clock_timestamp() AS at)
                INSERT INTO platform.op_intel_schedule_state
                    (tenant_id,last_status,lease_owner,lease_expires_at,version,updated_at)
                SELECT :tenantId,'RUNNING',:leaseOwner,at+(:leaseMillis * interval '1 millisecond'),1,at
                FROM authority_clock
                ON CONFLICT (tenant_id) DO UPDATE SET
                    last_status='RUNNING',lease_owner=EXCLUDED.lease_owner,
                    lease_expires_at=EXCLUDED.lease_expires_at,
                    version=platform.op_intel_schedule_state.version+1,updated_at=EXCLUDED.updated_at
                WHERE platform.op_intel_schedule_state.lease_expires_at IS NULL
                   OR platform.op_intel_schedule_state.lease_expires_at <= (SELECT at FROM authority_clock)
                """,new MapSqlParameterSource("tenantId",tenantId).addValue("leaseOwner",leaseClaimId).addValue("leaseMillis",millis));
        return rows>0;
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

    public boolean renewOrVerifyLease(UUID tenantId,String leaseClaimId,Instant now,Instant leaseExpiresAt) {
        long millis=java.time.Duration.between(now,leaseExpiresAt).toMillis();
        if(millis<=0)throw new IllegalArgumentException("Positive bounded lease duration required");
        return jdbc.update("""
                WITH authority_clock AS (SELECT clock_timestamp() AS at)
                UPDATE platform.op_intel_schedule_state
                SET lease_expires_at=GREATEST(lease_expires_at,(SELECT at FROM authority_clock)+(:leaseMillis * interval '1 millisecond')),
                    updated_at=(SELECT at FROM authority_clock)
                WHERE tenant_id=:tenantId AND lease_owner=:leaseOwner
                  AND lease_expires_at>(SELECT at FROM authority_clock)
                """,new MapSqlParameterSource("tenantId",tenantId).addValue("leaseOwner",leaseClaimId).addValue("leaseMillis",millis))>0;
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
        return completeCycle(tenantId, leaseClaimId, now, status, errorCode,
                policiesEvaluated, alertsTouched, incidentsTouched, rcaEvaluated, reportsExecuted, true);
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
            int reportsExecuted,
            boolean advanceLastRunAt
    ) {
        return jdbc.update("""
                UPDATE platform.op_intel_schedule_state
                   SET last_run_at = CASE WHEN :advanceLastRunAt THEN :now ELSE last_run_at END,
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
                        .addValue("advanceLastRunAt", advanceLastRunAt)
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
