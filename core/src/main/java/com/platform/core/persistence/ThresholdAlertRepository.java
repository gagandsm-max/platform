package com.platform.core.persistence;

import com.platform.core.domain.alert.ThresholdRule;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ThresholdAlertRepository {

    public record EvalState(
            int consecutiveCount,
            Instant lastSampleAt,
            String lastSequenceId,
            UUID openAlertId
    ) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public ThresholdAlertRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ThresholdRule> rulesForMetric(String metricId) {
        return jdbc.query(
                """
                SELECT rule_id, title, metric_id, operator, limit_value, consecutive_samples, severity, unknown_behavior
                  FROM platform.threshold_rule
                 WHERE metric_id = :metricId
                """,
                new MapSqlParameterSource("metricId", metricId),
                (rs, rowNum) -> new ThresholdRule(
                        rs.getObject("rule_id", UUID.class),
                        rs.getString("title"),
                        rs.getString("metric_id"),
                        rs.getString("operator"),
                        rs.getDouble("limit_value"),
                        rs.getInt("consecutive_samples"),
                        rs.getString("severity"),
                        rs.getString("unknown_behavior")
                )
        );
    }

    public boolean entityExists(UUID tenantId, UUID entityId) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM platform.entity
                 WHERE tenant_id = :tenantId AND entity_id = :entityId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("entityId", entityId),
                Integer.class
        );
        return count != null && count > 0;
    }

    public Optional<EvalState> findState(UUID tenantId, UUID entityId, UUID ruleId) {
        List<EvalState> rows = jdbc.query(
                """
                SELECT consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                  FROM platform.threshold_eval_state
                 WHERE tenant_id = :tenantId AND entity_id = :entityId AND rule_id = :ruleId
                """,
                key(tenantId, entityId, ruleId),
                (rs, rowNum) -> readState(rs)
        );
        return rows.stream().findFirst();
    }

    /**
     * Creates the evaluation row if needed and locks it for this transaction.
     * Concurrent batches for the same tenant, device, and rule then apply one at a time.
     */
    public EvalState lockState(UUID tenantId, UUID entityId, UUID ruleId) {
        jdbc.update(
                """
                INSERT INTO platform.threshold_eval_state (
                    tenant_id, entity_id, rule_id, consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                ) VALUES (
                    :tenantId, :entityId, :ruleId, 0, NULL, NULL, NULL
                )
                ON CONFLICT (tenant_id, entity_id, rule_id) DO NOTHING
                """,
                key(tenantId, entityId, ruleId)
        );
        List<EvalState> rows = jdbc.query(
                """
                SELECT consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                  FROM platform.threshold_eval_state
                 WHERE tenant_id = :tenantId AND entity_id = :entityId AND rule_id = :ruleId
                 FOR UPDATE
                """,
                key(tenantId, entityId, ruleId),
                (rs, rowNum) -> readState(rs)
        );
        if (rows.isEmpty()) {
            throw new IllegalStateException("threshold evaluation state was not locked");
        }
        return rows.get(0);
    }

    /** JDBC row locks end with the transaction. Test stores may override this. */
    public void unlockState(UUID tenantId, UUID entityId, UUID ruleId) {
    }

    private static EvalState readState(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new EvalState(
                rs.getInt("consecutive_count"),
                rs.getTimestamp("last_sample_at") == null ? null : rs.getTimestamp("last_sample_at").toInstant(),
                rs.getString("last_sequence_id"),
                rs.getObject("open_alert_id", UUID.class)
        );
    }

    public void saveState(UUID tenantId, UUID entityId, UUID ruleId, EvalState state) {
        jdbc.update(
                """
                INSERT INTO platform.threshold_eval_state (
                    tenant_id, entity_id, rule_id, consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                ) VALUES (
                    :tenantId, :entityId, :ruleId, :count, :sampleAt, :sequenceId, :alertId
                )
                ON CONFLICT (tenant_id, entity_id, rule_id) DO UPDATE SET
                    consecutive_count = EXCLUDED.consecutive_count,
                    last_sample_at = EXCLUDED.last_sample_at,
                    last_sequence_id = EXCLUDED.last_sequence_id,
                    open_alert_id = EXCLUDED.open_alert_id
                """,
                key(tenantId, entityId, ruleId)
                        .addValue("count", state.consecutiveCount())
                        .addValue("sampleAt", state.lastSampleAt() == null ? null : Timestamp.from(state.lastSampleAt()))
                        .addValue("sequenceId", state.lastSequenceId())
                        .addValue("alertId", state.openAlertId())
        );
    }

    public Optional<UUID> findOpenAlert(UUID tenantId, String alertKey) {
        List<UUID> rows = jdbc.query(
                """
                SELECT alert_id FROM platform.alert_current
                 WHERE tenant_id = :tenantId
                   AND alert_key = :alertKey
                   AND lifecycle_state <> 'CLOSED'
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("alertKey", alertKey),
                (rs, rowNum) -> rs.getObject("alert_id", UUID.class)
        );
        return rows.stream().findFirst();
    }

    public void insertAlert(
            UUID alertId,
            UUID tenantId,
            String alertKey,
            UUID entityId,
            UUID policyId,
            String severity,
            Instant firedAt,
            String evidenceRef
    ) {
        jdbc.update(
                """
                INSERT INTO platform.alert_current (
                    alert_id, tenant_id, alert_key, entity_id, policy_id, policy_version_no,
                    semantic_state, severity, confidence, lifecycle_state, overlay_flags,
                    occurrence_count, first_fired_at, last_evaluated_at, evidence_ref
                ) VALUES (
                    :alertId, :tenantId, :alertKey, :entityId, :policyId, 1,
                    'DEGRADED', :severity, 'MEDIUM', 'NEW', '{}',
                    1, :firedAt, :firedAt, :evidenceRef
                )
                """,
                new MapSqlParameterSource()
                        .addValue("alertId", alertId)
                        .addValue("tenantId", tenantId)
                        .addValue("alertKey", alertKey)
                        .addValue("entityId", entityId)
                        .addValue("policyId", policyId)
                        .addValue("severity", severity)
                        .addValue("firedAt", Timestamp.from(firedAt))
                        .addValue("evidenceRef", evidenceRef)
        );
    }

    public void touchAlert(UUID tenantId, UUID alertId, Instant evaluatedAt) {
        jdbc.update(
                """
                UPDATE platform.alert_current
                   SET last_evaluated_at = :evaluatedAt
                 WHERE tenant_id = :tenantId
                   AND alert_id = :alertId
                   AND lifecycle_state <> 'CLOSED'
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("alertId", alertId)
                        .addValue("evaluatedAt", Timestamp.from(evaluatedAt))
        );
    }

    public void closeAlert(UUID tenantId, UUID alertId, Instant evaluatedAt) {
        jdbc.update(
                """
                UPDATE platform.alert_current
                   SET lifecycle_state = 'CLOSED',
                       last_evaluated_at = :evaluatedAt
                 WHERE tenant_id = :tenantId
                   AND alert_id = :alertId
                   AND lifecycle_state <> 'CLOSED'
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("alertId", alertId)
                        .addValue("evaluatedAt", Timestamp.from(evaluatedAt))
        );
    }

    private static MapSqlParameterSource key(UUID tenantId, UUID entityId, UUID ruleId) {
        return new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("entityId", entityId)
                .addValue("ruleId", ruleId);
    }
}
