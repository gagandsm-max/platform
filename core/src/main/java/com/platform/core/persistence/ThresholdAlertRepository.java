package com.platform.core.persistence;

import com.platform.core.domain.alert.ThresholdRule;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Collection;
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
                SELECT rule_id, tenant_id, title, metric_id, operator, limit_value,
                       consecutive_samples, severity, unknown_behavior, enabled, created_at, updated_at
                  FROM platform.threshold_rule
                 WHERE metric_id = :metricId
                   AND enabled = TRUE
                   AND tenant_id IS NULL
                 ORDER BY rule_id
                """,
                new MapSqlParameterSource("metricId", metricId),
                (rs, rowNum) -> readRule(rs)
        );
    }

    public List<ThresholdRule> rulesForTenantMetric(UUID tenantId, String metricId) {
        return jdbc.query(
                """
                SELECT rule_id, tenant_id, title, metric_id, operator, limit_value,
                       consecutive_samples, severity, unknown_behavior, enabled, created_at, updated_at
                  FROM platform.threshold_rule
                 WHERE metric_id = :metricId
                   AND enabled = TRUE
                   AND (tenant_id IS NULL OR tenant_id = :tenantId)
                 ORDER BY tenant_id NULLS FIRST, rule_id
                 FOR SHARE
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("metricId", metricId),
                (rs, rowNum) -> readRule(rs)
        );
    }

    public List<ThresholdRule> listVisibleForTenant(UUID tenantId) {
        return jdbc.query(
                """
                SELECT rule_id, tenant_id, title, metric_id, operator, limit_value,
                       consecutive_samples, severity, unknown_behavior, enabled, created_at, updated_at
                  FROM platform.threshold_rule
                 WHERE tenant_id IS NULL OR tenant_id = :tenantId
                 ORDER BY (tenant_id IS NOT NULL), created_at DESC, rule_id
                """,
                new MapSqlParameterSource("tenantId", tenantId),
                (rs, rowNum) -> readRule(rs)
        );
    }

    public Optional<ThresholdRule> findRuleById(UUID ruleId) {
        List<ThresholdRule> rows = jdbc.query(
                """
                SELECT rule_id, tenant_id, title, metric_id, operator, limit_value,
                       consecutive_samples, severity, unknown_behavior, enabled, created_at, updated_at
                  FROM platform.threshold_rule
                 WHERE rule_id = :ruleId
                """,
                new MapSqlParameterSource("ruleId", ruleId),
                (rs, rowNum) -> readRule(rs)
        );
        return rows.stream().findFirst();
    }

    public long countTenantRules(UUID tenantId) {
        Long count = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM platform.threshold_rule WHERE tenant_id = :tenantId
                """,
                new MapSqlParameterSource("tenantId", tenantId),
                Long.class
        );
        return count == null ? 0L : count;
    }

    public long countEnabledTenantRulesForMetric(UUID tenantId, String metricId, UUID excludingRuleId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("metricId", metricId);
        String sql = """
                SELECT COUNT(*) FROM platform.threshold_rule
                 WHERE tenant_id = :tenantId
                   AND metric_id = :metricId
                   AND enabled = TRUE
                """;
        if (excludingRuleId != null) {
            sql += " AND rule_id <> :excludingRuleId";
            params.addValue("excludingRuleId", excludingRuleId);
        }
        Long count = jdbc.queryForObject(sql, params, Long.class);
        return count == null ? 0L : count;
    }

    public ThresholdRule insertRule(
            UUID ruleId,
            UUID tenantId,
            String title,
            String metricId,
            String operator,
            double limitValue,
            int consecutiveSamples,
            String severity,
            String unknownBehavior,
            boolean enabled,
            Instant now
    ) {
        jdbc.update(
                """
                INSERT INTO platform.threshold_rule (
                    rule_id, tenant_id, title, metric_id, operator, limit_value,
                    consecutive_samples, severity, unknown_behavior, enabled, created_at, updated_at
                ) VALUES (
                    :ruleId, :tenantId, :title, :metricId, :operator, :limitValue,
                    :consecutiveSamples, :severity, :unknownBehavior, :enabled, :now, :now
                )
                """,
                new MapSqlParameterSource()
                        .addValue("ruleId", ruleId)
                        .addValue("tenantId", tenantId)
                        .addValue("title", title)
                        .addValue("metricId", metricId)
                        .addValue("operator", operator)
                        .addValue("limitValue", limitValue)
                        .addValue("consecutiveSamples", consecutiveSamples)
                        .addValue("severity", severity)
                        .addValue("unknownBehavior", unknownBehavior)
                        .addValue("enabled", enabled)
                        .addValue("now", Timestamp.from(now))
        );
        return findRuleById(ruleId).orElseThrow();
    }

    public Optional<ThresholdRule> updateTenantRule(
            UUID tenantId,
            UUID ruleId,
            String title,
            String metricId,
            String operator,
            double limitValue,
            int consecutiveSamples,
            String severity,
            String unknownBehavior,
            Instant now
    ) {
        int updated = jdbc.update(
                """
                UPDATE platform.threshold_rule
                   SET title = :title,
                       metric_id = :metricId,
                       operator = :operator,
                       limit_value = :limitValue,
                       consecutive_samples = :consecutiveSamples,
                       severity = :severity,
                       unknown_behavior = :unknownBehavior,
                       updated_at = :now
                 WHERE tenant_id = :tenantId
                   AND rule_id = :ruleId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("ruleId", ruleId)
                        .addValue("title", title)
                        .addValue("metricId", metricId)
                        .addValue("operator", operator)
                        .addValue("limitValue", limitValue)
                        .addValue("consecutiveSamples", consecutiveSamples)
                        .addValue("severity", severity)
                        .addValue("unknownBehavior", unknownBehavior)
                        .addValue("now", Timestamp.from(now))
        );
        return updated == 0 ? Optional.empty() : findRuleById(ruleId);
    }

    public Optional<ThresholdRule> setTenantRuleEnabled(UUID tenantId, UUID ruleId, boolean enabled, Instant now) {
        int updated = jdbc.update(
                """
                UPDATE platform.threshold_rule
                   SET enabled = :enabled,
                       updated_at = :now
                 WHERE tenant_id = :tenantId
                   AND rule_id = :ruleId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("ruleId", ruleId)
                        .addValue("enabled", enabled)
                        .addValue("now", Timestamp.from(now))
        );
        return updated == 0 ? Optional.empty() : findRuleById(ruleId);
    }

    public void resetRuleEvalState(UUID tenantId, UUID ruleId, boolean clearOpenAlert) {
        jdbc.update(
                """
                UPDATE platform.threshold_eval_state
                   SET consecutive_count = 0,
                       open_alert_id = CASE WHEN :clearOpenAlert THEN NULL ELSE open_alert_id END
                 WHERE tenant_id = :tenantId
                   AND rule_id = :ruleId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("ruleId", ruleId)
                        .addValue("clearOpenAlert", clearOpenAlert)
        );
    }

    public List<UUID> closeOpenAlertsForRule(UUID tenantId, UUID ruleId, Instant evaluatedAt) {
        return jdbc.query(
                """
                UPDATE platform.alert_current
                   SET lifecycle_state = 'CLOSED',
                       last_evaluated_at = :evaluatedAt
                 WHERE tenant_id = :tenantId
                   AND policy_id = :ruleId
                   AND lifecycle_state <> 'CLOSED'
                RETURNING alert_id
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("ruleId", ruleId)
                        .addValue("evaluatedAt", Timestamp.from(evaluatedAt)),
                (rs, rowNum) -> rs.getObject("alert_id", UUID.class)
        );
    }

    /**
     * Forgets the evaluation state of one entity's instances of a metric that will not be measured again,
     * except those in {@code kept}, and returns the alerts they had open.
     */
    public List<UUID> dropState(UUID tenantId, UUID entityId, String metricId, Collection<String> kept) {
        String except = kept.isEmpty() ? "" : " AND s.instance NOT IN (:kept)";
        return jdbc.query("DELETE FROM platform.threshold_eval_state s USING platform.threshold_rule r "
                        + "WHERE r.rule_id = s.rule_id AND r.metric_id = :metric "
                        + "AND s.tenant_id = :tenantId AND s.entity_id = :entityId" + except
                        + " RETURNING s.open_alert_id",
                new MapSqlParameterSource("tenantId", tenantId).addValue("entityId", entityId)
                        .addValue("metric", metricId).addValue("kept", kept),
                (rs, n) -> rs.getObject(1, UUID.class)).stream().filter(Objects::nonNull).toList();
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

    public Optional<EvalState> findState(UUID tenantId, UUID entityId, UUID ruleId, String instance) {
        List<EvalState> rows = jdbc.query(
                """
                SELECT consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                  FROM platform.threshold_eval_state
                 WHERE tenant_id = :tenantId AND entity_id = :entityId AND rule_id = :ruleId AND instance = :instance
                """,
                key(tenantId, entityId, ruleId).addValue("instance", instance),
                (rs, rowNum) -> readState(rs)
        );
        return rows.stream().findFirst();
    }

    /**
     * Creates the evaluation row if needed and locks it for this transaction.
     * Concurrent batches for the same tenant, device, and rule then apply one at a time.
     */
    public EvalState lockState(UUID tenantId, UUID entityId, UUID ruleId, String instance) {
        jdbc.update(
                """
                INSERT INTO platform.threshold_eval_state (
                    tenant_id, entity_id, rule_id, instance, consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                ) VALUES (
                    :tenantId, :entityId, :ruleId, :instance, 0, NULL, NULL, NULL
                )
                ON CONFLICT (tenant_id, entity_id, rule_id, instance) DO NOTHING
                """,
                key(tenantId, entityId, ruleId).addValue("instance", instance)
        );
        List<EvalState> rows = jdbc.query(
                """
                SELECT consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                  FROM platform.threshold_eval_state
                 WHERE tenant_id = :tenantId AND entity_id = :entityId AND rule_id = :ruleId AND instance = :instance
                 FOR UPDATE
                """,
                key(tenantId, entityId, ruleId).addValue("instance", instance),
                (rs, rowNum) -> readState(rs)
        );
        if (rows.isEmpty()) {
            throw new IllegalStateException("threshold evaluation state was not locked");
        }
        return rows.get(0);
    }

    /** JDBC row locks end with the transaction. Test stores may override this. */
    public void unlockState(UUID tenantId, UUID entityId, UUID ruleId, String instance) {
    }

    private static ThresholdRule readRule(ResultSet rs) throws SQLException {
        return new ThresholdRule(
                rs.getObject("rule_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("title"),
                rs.getString("metric_id"),
                rs.getString("operator"),
                rs.getDouble("limit_value"),
                rs.getInt("consecutive_samples"),
                rs.getString("severity"),
                rs.getString("unknown_behavior"),
                rs.getBoolean("enabled"),
                rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toInstant()
        );
    }

    private static EvalState readState(ResultSet rs) throws SQLException {
        return new EvalState(
                rs.getInt("consecutive_count"),
                rs.getTimestamp("last_sample_at") == null ? null : rs.getTimestamp("last_sample_at").toInstant(),
                rs.getString("last_sequence_id"),
                rs.getObject("open_alert_id", UUID.class)
        );
    }

    public void saveState(UUID tenantId, UUID entityId, UUID ruleId, String instance, EvalState state) {
        jdbc.update(
                """
                INSERT INTO platform.threshold_eval_state (
                    tenant_id, entity_id, rule_id, instance, consecutive_count, last_sample_at, last_sequence_id, open_alert_id
                ) VALUES (
                    :tenantId, :entityId, :ruleId, :instance, :count, :sampleAt, :sequenceId, :alertId
                )
                ON CONFLICT (tenant_id, entity_id, rule_id, instance) DO UPDATE SET
                    consecutive_count = EXCLUDED.consecutive_count,
                    last_sample_at = EXCLUDED.last_sample_at,
                    last_sequence_id = EXCLUDED.last_sequence_id,
                    open_alert_id = EXCLUDED.open_alert_id
                """,
                key(tenantId, entityId, ruleId).addValue("instance", instance)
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
