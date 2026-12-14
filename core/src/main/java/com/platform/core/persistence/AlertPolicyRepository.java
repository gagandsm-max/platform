package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.alert.AlertPolicy;
import com.platform.core.domain.alert.AlertPolicyDefinitionV1;
import com.platform.core.domain.alert.AlertPolicyVersion;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.SubjectSelectorV1;
import com.platform.core.domain.alert.TriState;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class AlertPolicyRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<AlertPolicy> policyMapper;
    private final RowMapper<AlertPolicyVersion> versionMapper;

    public AlertPolicyRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.policyMapper = (rs, rowNum) -> {
            Map<String, Object> scope = Map.of();
            String scopeJson = rs.getString("scope");
            if (scopeJson != null && !scopeJson.isBlank()) {
                try {
                    scope = this.mapper.readValue(scopeJson, new TypeReference<>() {});
                } catch (Exception ignored) {
                    scope = Map.of();
                }
            }
            return new AlertPolicy(
                    rs.getObject("policy_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("name"),
                    rs.getString("evidence_class"),
                    scope,
                    rs.getString("lifecycle_state"),
                    (Integer) rs.getObject("current_version_no"),
                    rs.getLong("version"),
                    JdbcTime.instant(rs.getTimestamp("created_at")),
                    JdbcTime.instant(rs.getTimestamp("updated_at")),
                    rs.getString("created_by")
            );
        };
        this.versionMapper = (rs, rowNum) -> {
            AlertPolicyDefinitionV1 def;
            try {
                def = this.mapper.readValue(rs.getString("definition"), AlertPolicyDefinitionV1.class);
            } catch (Exception e) {
                throw new IllegalStateException("Corrupt stored policy definition JSON", e);
            }
            return new AlertPolicyVersion(
                    rs.getObject("policy_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getInt("version_no"),
                    def,
                    rs.getString("evidence_contract_ref"),
                    rs.getBytes("content_hash"),
                    rs.getString("state_at_creation"),
                    rs.getString("backtest_ref"),
                    rs.getString("shadow_ref"),
                    JdbcTime.instant(rs.getTimestamp("activated_at")),
                    rs.getString("activated_by"),
                    JdbcTime.instant(rs.getTimestamp("created_at"))
            );
        };
    }

    public void insertPolicy(AlertPolicy policy) {
        String scopeJson = writeJson(policy.scope() == null ? Map.of() : policy.scope());
        jdbc.update("""
                INSERT INTO platform.alert_policy (
                    policy_id, tenant_id, name, evidence_class, scope, lifecycle_state,
                    current_version_no, version, created_at, updated_at, created_by
                ) VALUES (
                    :policyId, :tenantId, :name, :evidenceClass, CAST(:scope AS JSONB), :lifecycleState,
                    :currentVersionNo, :version, :createdAt, :updatedAt, :createdBy
                )
                """,
                policyParams(policy, scopeJson));
    }

    /**
     * Inserts a policy atomically without aborting the PostgreSQL transaction on `(tenant_id, name)` conflict.
     */
    public boolean insertPolicyIfAbsent(AlertPolicy policy) {
        String scopeJson = writeJson(policy.scope() == null ? Map.of() : policy.scope());
        int rows = jdbc.update("""
                INSERT INTO platform.alert_policy (
                    policy_id, tenant_id, name, evidence_class, scope, lifecycle_state,
                    current_version_no, version, created_at, updated_at, created_by
                ) VALUES (
                    :policyId, :tenantId, :name, :evidenceClass, CAST(:scope AS JSONB), :lifecycleState,
                    :currentVersionNo, :version, :createdAt, :updatedAt, :createdBy
                )
                ON CONFLICT (tenant_id, name) DO NOTHING
                """,
                policyParams(policy, scopeJson));
        return rows == 1;
    }

    private static MapSqlParameterSource policyParams(AlertPolicy policy, String scopeJson) {
        return new MapSqlParameterSource()
                .addValue("policyId", policy.policyId())
                .addValue("tenantId", policy.tenantId())
                .addValue("name", policy.name())
                .addValue("evidenceClass", policy.evidenceClass())
                .addValue("scope", scopeJson)
                .addValue("lifecycleState", policy.lifecycleState())
                .addValue("currentVersionNo", policy.currentVersionNo())
                .addValue("version", policy.version())
                .addValue("createdAt", JdbcTime.ts(policy.createdAt()))
                .addValue("updatedAt", JdbcTime.ts(policy.updatedAt()))
                .addValue("createdBy", policy.createdBy());
    }

    public void insertVersion(AlertPolicyVersion version) {
        String defJson = writeJson(version.definition());
        jdbc.update("""
                INSERT INTO platform.alert_policy_version (
                    policy_id, tenant_id, version_no, definition, evidence_contract_ref,
                    content_hash, state_at_creation, backtest_ref, shadow_ref,
                    activated_at, activated_by, created_at
                ) VALUES (
                    :policyId, :tenantId, :versionNo, CAST(:definition AS JSONB), :contractRef,
                    :contentHash, :stateAtCreation, :backtestRef, :shadowRef,
                    :activatedAt, :activatedBy, :createdAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("policyId", version.policyId())
                        .addValue("tenantId", version.tenantId())
                        .addValue("versionNo", version.versionNo())
                        .addValue("definition", defJson)
                        .addValue("contractRef", version.evidenceContractRef())
                        .addValue("contentHash", version.contentHash())
                        .addValue("stateAtCreation", version.stateAtCreation())
                        .addValue("backtestRef", version.backtestRef())
                        .addValue("shadowRef", version.shadowRef())
                        .addValue("activatedAt", JdbcTime.ts(version.activatedAt()))
                        .addValue("activatedBy", version.activatedBy())
                        .addValue("createdAt", JdbcTime.ts(version.createdAt())));
    }

    public int updatePolicyLifecycleWithVersionCheck(
            UUID tenantId,
            UUID policyId,
            String lifecycleState,
            Integer currentVersionNo,
            long expectedVersion,
            Instant updatedAt
    ) {
        return jdbc.update("""
                UPDATE platform.alert_policy
                   SET lifecycle_state = :lifecycleState,
                       current_version_no = COALESCE(:currentVersionNo, current_version_no),
                       version = version + 1,
                       updated_at = :updatedAt
                 WHERE tenant_id = :tenantId
                   AND policy_id = :policyId
                   AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("policyId", policyId)
                        .addValue("lifecycleState", lifecycleState)
                        .addValue("currentVersionNo", currentVersionNo)
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("updatedAt", JdbcTime.ts(updatedAt)));
    }

    public int updateVersionRefs(
            UUID tenantId,
            UUID policyId,
            int versionNo,
            String backtestRef,
            String shadowRef,
            Instant activatedAt,
            String activatedBy
    ) {
        return jdbc.update("""
                UPDATE platform.alert_policy_version
                   SET backtest_ref = COALESCE(:backtestRef, backtest_ref),
                       shadow_ref = COALESCE(:shadowRef, shadow_ref),
                       activated_at = COALESCE(:activatedAt, activated_at),
                       activated_by = COALESCE(:activatedBy, activated_by)
                 WHERE tenant_id = :tenantId AND policy_id = :policyId AND version_no = :versionNo
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("policyId", policyId)
                        .addValue("versionNo", versionNo)
                        .addValue("backtestRef", backtestRef)
                        .addValue("shadowRef", shadowRef)
                        .addValue("activatedAt", JdbcTime.ts(activatedAt))
                        .addValue("activatedBy", activatedBy));
    }

    /** Serialize activation and evaluation using the existing policy authority row. */
    public void lockPolicy(UUID tenantId, UUID policyId) {
        jdbc.queryForList("""
                SELECT policy_id FROM platform.alert_policy
                 WHERE tenant_id = :tenantId AND policy_id = :policyId FOR UPDATE
                """, Map.of("tenantId", tenantId, "policyId", policyId), UUID.class);
    }

    /** Temporal counters and clear evidence cannot be inherited by another activated version. */
    public void invalidateEvalStates(UUID tenantId, UUID policyId, Instant activatedAt) {
        jdbc.update("""
                UPDATE platform.alert_policy_eval_state
                   SET consecutive_true_count = 0, consecutive_clear_count = 0,
                       condition_started_at = NULL, last_unknown_at = :activatedAt,
                       last_eval_result = 'UNKNOWN', last_observed_at = NULL,
                       recovery_last_observed_at = NULL,
                       last_counter_value = NULL, last_numeric_value = NULL,
                       flap_transitions = 0, flap_window_started_at = NULL, flapping = FALSE,
                       updated_at = :activatedAt
                 WHERE tenant_id = :tenantId AND policy_id = :policyId
                """, new MapSqlParameterSource().addValue("tenantId", tenantId)
                        .addValue("policyId", policyId).addValue("activatedAt", JdbcTime.ts(activatedAt)));
    }

    public Optional<AlertPolicy> findPolicy(UUID tenantId, UUID policyId) {
        return jdbc.query(
                "SELECT * FROM platform.alert_policy WHERE tenant_id = :tenantId AND policy_id = :policyId",
                Map.of("tenantId", tenantId, "policyId", policyId),
                policyMapper).stream().findFirst();
    }

    public Optional<AlertPolicy> findPolicyByName(UUID tenantId, String name) {
        return jdbc.query(
                "SELECT * FROM platform.alert_policy WHERE tenant_id = :tenantId AND name = :name",
                Map.of("tenantId", tenantId, "name", name),
                policyMapper).stream().findFirst();
    }

    public List<AlertPolicy> listPolicies(UUID tenantId, String lifecycleState, int limit, long offset) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("limit", limit)
                .addValue("offset", offset);
        String sql = "SELECT * FROM platform.alert_policy WHERE tenant_id = :tenantId";
        if (lifecycleState != null) {
            sql += " AND lifecycle_state = :lifecycleState";
            params.addValue("lifecycleState", lifecycleState);
        }
        sql += " ORDER BY updated_at DESC, policy_id DESC LIMIT :limit OFFSET :offset";
        return jdbc.query(sql, params, policyMapper);
    }

    public Optional<AlertPolicyVersion> findVersion(UUID tenantId, UUID policyId, int versionNo) {
        return jdbc.query(
                """
                SELECT * FROM platform.alert_policy_version
                 WHERE tenant_id = :tenantId AND policy_id = :policyId AND version_no = :versionNo
                """,
                Map.of("tenantId", tenantId, "policyId", policyId, "versionNo", versionNo),
                versionMapper).stream().findFirst();
    }

    public List<AlertPolicyVersion> listVersions(UUID tenantId, UUID policyId) {
        return jdbc.query(
                """
                SELECT * FROM platform.alert_policy_version
                 WHERE tenant_id = :tenantId AND policy_id = :policyId
                 ORDER BY version_no DESC
                """,
                Map.of("tenantId", tenantId, "policyId", policyId),
                versionMapper);
    }

    public EvalStateSnapshot loadEvalState(UUID tenantId, UUID policyId, UUID entityId) {
        return jdbc.query(
                """
                SELECT * FROM platform.alert_policy_eval_state
                 WHERE tenant_id = :tenantId AND policy_id = :policyId AND entity_id = :entityId
                """,
                Map.of("tenantId", tenantId, "policyId", policyId, "entityId", entityId),
                (rs, rowNum) -> new EvalStateSnapshot(
                        rs.getInt("consecutive_true_count"),
                        rs.getInt("consecutive_clear_count"),
                        JdbcTime.instant(rs.getTimestamp("condition_started_at")),
                        JdbcTime.instant(rs.getTimestamp("last_unknown_at")),
                        TriState.valueOf(rs.getString("last_eval_result")),
                        JdbcTime.instant(rs.getTimestamp("last_observed_at")),
                        rs.getString("last_counter_value"),
                        (Double) rs.getObject("last_numeric_value"),
                        rs.getInt("flap_transitions"),
                        JdbcTime.instant(rs.getTimestamp("flap_window_started_at")),
                        rs.getBoolean("flapping"),
                        JdbcTime.instant(rs.getTimestamp("recovery_last_observed_at"))
                )).stream().findFirst().orElseGet(EvalStateSnapshot::initial);
    }

    public void saveEvalState(UUID tenantId, UUID policyId, UUID entityId, EvalStateSnapshot s, Instant updatedAt) {
        jdbc.update("""
                INSERT INTO platform.alert_policy_eval_state (
                    tenant_id, policy_id, entity_id, consecutive_true_count, consecutive_clear_count,
                    condition_started_at, last_unknown_at, last_eval_result, last_observed_at,
                    last_counter_value, last_numeric_value, flap_transitions, flap_window_started_at,
                    flapping, recovery_last_observed_at, updated_at
                ) VALUES (
                    :tenantId, :policyId, :entityId, :trueCount, :clearCount,
                    :startedAt, :lastUnknownAt, :lastEvalResult, :lastObservedAt,
                    :lastCounterValue, :lastNumericValue, :flapTransitions, :flapWindowStartedAt,
                    :flapping, :recoveryLastObservedAt, :updatedAt
                )
                ON CONFLICT (tenant_id, policy_id, entity_id) DO UPDATE SET
                    consecutive_true_count = EXCLUDED.consecutive_true_count,
                    consecutive_clear_count = EXCLUDED.consecutive_clear_count,
                    condition_started_at = EXCLUDED.condition_started_at,
                    last_unknown_at = EXCLUDED.last_unknown_at,
                    last_eval_result = EXCLUDED.last_eval_result,
                    last_observed_at = EXCLUDED.last_observed_at,
                    last_counter_value = EXCLUDED.last_counter_value,
                    last_numeric_value = EXCLUDED.last_numeric_value,
                    flap_transitions = EXCLUDED.flap_transitions,
                    flap_window_started_at = EXCLUDED.flap_window_started_at,
                    flapping = EXCLUDED.flapping,
                    recovery_last_observed_at = EXCLUDED.recovery_last_observed_at,
                    updated_at = EXCLUDED.updated_at
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("policyId", policyId)
                        .addValue("entityId", entityId)
                        .addValue("trueCount", s.consecutiveTrueCount())
                        .addValue("clearCount", s.consecutiveClearCount())
                        .addValue("startedAt", JdbcTime.ts(s.conditionStartedAt()))
                        .addValue("lastUnknownAt", JdbcTime.ts(s.lastUnknownAt()))
                        .addValue("lastEvalResult", s.lastEvalResult().name())
                        .addValue("lastObservedAt", JdbcTime.ts(s.lastObservedAt()))
                        .addValue("lastCounterValue", s.lastCounterValue())
                        .addValue("lastNumericValue", s.lastNumericValue())
                        .addValue("flapTransitions", s.flapTransitions())
                        .addValue("flapWindowStartedAt", JdbcTime.ts(s.flapWindowStartedAt()))
                        .addValue("flapping", s.flapping())
                        .addValue("recoveryLastObservedAt", JdbcTime.ts(s.recoveryLastObservedAt()))
                        .addValue("updatedAt", JdbcTime.ts(updatedAt)));
    }

    public long countEvaluatedStates(UUID tenantId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM platform.alert_policy_eval_state WHERE tenant_id = :tenantId",
                Map.of("tenantId", tenantId), Long.class);
        return count == null ? 0L : count;
    }

    public Optional<Instant> latestEvalUpdatedAt(UUID tenantId) {
        return jdbc.query(
                "SELECT MAX(updated_at) AS max_ts FROM platform.alert_policy_eval_state WHERE tenant_id = :tenantId",
                Map.of("tenantId", tenantId),
                (rs, rowNum) -> JdbcTime.instant(rs.getTimestamp("max_ts"))
        ).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    public Optional<Instant> latestEvalUpdatedAtForPolicy(UUID tenantId, UUID policyId) {
        return jdbc.query(
                "SELECT MAX(updated_at) AS max_ts FROM platform.alert_policy_eval_state WHERE tenant_id = :tenantId AND policy_id = :policyId",
                Map.of("tenantId", tenantId, "policyId", policyId),
                (rs, rowNum) -> JdbcTime.instant(rs.getTimestamp("max_ts"))
        ).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    private static final EvalStateSnapshot MISSING_EVAL_UNKNOWN_SNAPSHOT = new EvalStateSnapshot(
            0, 0, null, null, TriState.UNKNOWN, null, null, null, 0, null, false);

    private record ActivePolicySelector(UUID policyId, AlertPolicyDefinitionV1 definition) {
    }

    /**
     * Loads ACTIVE policy evaluation states grouped by entity AND marks any applicable active
     * policy whose (policy, entity) pair has no evaluation state row as {@link TriState#UNKNOWN}
     * so un-evaluated required coverage never silently degrades into healthy / UP (OI-CUM-01).
     */
    public Map<UUID, List<EvalStateSnapshot>> listActivePolicyEvalStatesByEntity(
            UUID tenantId,
            Collection<UUID> entityIds
    ) {
        if (entityIds == null || entityIds.isEmpty()) {
            return Map.of();
        }
        List<UUID> distinctEntityIds = entityIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (distinctEntityIds.isEmpty()) {
            return Map.of();
        }

        List<ActivePolicySelector> activePolicies = jdbc.query("""
                SELECT p.policy_id,
                       v.definition
                  FROM platform.alert_policy p
                  LEFT JOIN platform.alert_policy_version v
                    ON v.tenant_id = p.tenant_id
                   AND v.policy_id = p.policy_id
                   AND v.version_no = p.current_version_no
                 WHERE p.tenant_id = :tenantId
                   AND p.lifecycle_state = 'ACTIVE'
                """,
                Map.of("tenantId", tenantId),
                (rs, rowNum) -> {
                    AlertPolicyDefinitionV1 def = null;
                    String defJson = rs.getString("definition");
                    if (defJson != null && !defJson.isBlank()) {
                        try {
                            def = this.mapper.readValue(defJson, AlertPolicyDefinitionV1.class);
                        } catch (Exception ignored) {
                            def = null;
                        }
                    }
                    return new ActivePolicySelector(rs.getObject("policy_id", UUID.class), def);
                });
        if (activePolicies.isEmpty()) {
            return Map.of();
        }

        Map<UUID, List<EvalStateSnapshot>> byEntity = new HashMap<>();
        Map<UUID, Set<UUID>> evaluatedPoliciesByEntity = new HashMap<>();
        jdbc.query("""
                SELECT s.*,
                       v.activated_at AS version_activated_at
                  FROM platform.alert_policy_eval_state s
                  JOIN platform.alert_policy p
                    ON p.tenant_id = s.tenant_id AND p.policy_id = s.policy_id
                  LEFT JOIN platform.alert_policy_version v
                    ON v.tenant_id = p.tenant_id
                   AND v.policy_id = p.policy_id
                   AND v.version_no = p.current_version_no
                 WHERE s.tenant_id = :tenantId
                   AND p.lifecycle_state = 'ACTIVE'
                   AND s.entity_id IN (:entityIds)
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("entityIds", distinctEntityIds),
                rs -> {
                    UUID entityId = rs.getObject("entity_id", UUID.class);
                    UUID policyId = rs.getObject("policy_id", UUID.class);
                    Instant activatedAt = JdbcTime.instant(rs.getTimestamp("version_activated_at"));
                    Instant lastObs = JdbcTime.instant(rs.getTimestamp("last_observed_at"));
                    Instant lastEvalAt = JdbcTime.instant(rs.getTimestamp("updated_at"));
                    Instant evalRef = lastEvalAt != null ? lastEvalAt : lastObs;
                    TriState evalResult = TriState.valueOf(rs.getString("last_eval_result"));
                    if (activatedAt != null && (evalRef == null || evalRef.isBefore(activatedAt))) {
                        // Pre-activation eval state belongs to a superseded policy version and cannot assert UP.
                        evalResult = TriState.UNKNOWN;
                    }
                    EvalStateSnapshot snap = new EvalStateSnapshot(
                            rs.getInt("consecutive_true_count"),
                            rs.getInt("consecutive_clear_count"),
                            JdbcTime.instant(rs.getTimestamp("condition_started_at")),
                            JdbcTime.instant(rs.getTimestamp("last_unknown_at")),
                            evalResult,
                            lastObs,
                            rs.getString("last_counter_value"),
                            (Double) rs.getObject("last_numeric_value"),
                            rs.getInt("flap_transitions"),
                            JdbcTime.instant(rs.getTimestamp("flap_window_started_at")),
                            rs.getBoolean("flapping"),
                            JdbcTime.instant(rs.getTimestamp("recovery_last_observed_at"))
                    );
                    byEntity.computeIfAbsent(entityId, k -> new ArrayList<>()).add(snap);
                    evaluatedPoliciesByEntity.computeIfAbsent(entityId, k -> new HashSet<>()).add(policyId);
                });

        boolean needsSite = false;
        boolean needsGroup = false;
        boolean needsService = false;
        for (ActivePolicySelector ap : activePolicies) {
            SubjectSelectorV1 sel = ap.definition() == null ? null : ap.definition().subjectSelector();
            String kind = sel == null ? null : sel.scopeKind();
            if ("SITE".equals(kind)) {
                needsSite = true;
            } else if ("GROUP".equals(kind)) {
                needsGroup = true;
            } else if ("SERVICE".equals(kind)) {
                needsService = true;
            }
        }

        Map<UUID, UUID> entitySites = needsSite ? loadEntitySites(tenantId, distinctEntityIds) : Map.of();
        Map<UUID, Set<UUID>> entityGroups = needsGroup ? loadEntityGroups(tenantId, distinctEntityIds) : Map.of();
        Map<UUID, Set<UUID>> entityServices = needsService ? loadEntityServices(tenantId, distinctEntityIds) : Map.of();

        for (UUID entityId : distinctEntityIds) {
            Set<UUID> evaluated = evaluatedPoliciesByEntity.getOrDefault(entityId, Set.of());
            for (ActivePolicySelector ap : activePolicies) {
                if (evaluated.contains(ap.policyId())) {
                    continue;
                }
                if (policyAppliesToEntity(ap.definition(), entityId, entitySites, entityGroups, entityServices)) {
                    byEntity.computeIfAbsent(entityId, k -> new ArrayList<>()).add(MISSING_EVAL_UNKNOWN_SNAPSHOT);
                }
            }
        }
        return byEntity;
    }

    private Map<UUID, UUID> loadEntitySites(UUID tenantId, List<UUID> entityIds) {
        Map<UUID, UUID> map = new HashMap<>();
        jdbc.query(
                "SELECT entity_id, site_id FROM platform.entity WHERE tenant_id = :tenantId AND entity_id IN (:entityIds)",
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("entityIds", entityIds),
                rs -> {
                    UUID eid = rs.getObject("entity_id", UUID.class);
                    UUID sid = rs.getObject("site_id", UUID.class);
                    if (eid != null && sid != null) {
                        map.put(eid, sid);
                    }
                });
        return map;
    }

    private Map<UUID, Set<UUID>> loadEntityGroups(UUID tenantId, List<UUID> entityIds) {
        Map<UUID, Set<UUID>> map = new HashMap<>();
        jdbc.query(
                "SELECT entity_id, group_id FROM platform.entity_group_membership WHERE tenant_id = :tenantId AND entity_id IN (:entityIds)",
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("entityIds", entityIds),
                rs -> {
                    UUID eid = rs.getObject("entity_id", UUID.class);
                    UUID gid = rs.getObject("group_id", UUID.class);
                    if (eid != null && gid != null) {
                        map.computeIfAbsent(eid, k -> new HashSet<>()).add(gid);
                    }
                });
        return map;
    }

    private Map<UUID, Set<UUID>> loadEntityServices(UUID tenantId, List<UUID> entityIds) {
        Map<UUID, Set<UUID>> map = new HashMap<>();
        jdbc.query(
                "SELECT entity_id, service_id FROM platform.service_member WHERE tenant_id = :tenantId AND entity_id IN (:entityIds)",
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("entityIds", entityIds),
                rs -> {
                    UUID eid = rs.getObject("entity_id", UUID.class);
                    UUID sid = rs.getObject("service_id", UUID.class);
                    if (eid != null && sid != null) {
                        map.computeIfAbsent(eid, k -> new HashSet<>()).add(sid);
                    }
                });
        return map;
    }

    private static boolean policyAppliesToEntity(
            AlertPolicyDefinitionV1 def,
            UUID entityId,
            Map<UUID, UUID> entitySites,
            Map<UUID, Set<UUID>> entityGroups,
            Map<UUID, Set<UUID>> entityServices
    ) {
        if (def == null || def.subjectSelector() == null) {
            return true;
        }
        SubjectSelectorV1 sel = def.subjectSelector();
        String kind = sel.scopeKind();
        if (kind == null || "TENANT".equals(kind)) {
            return true;
        }
        if (sel.scopeId() == null) {
            return false;
        }
        return switch (kind) {
            case "ENTITY" -> sel.scopeId().equals(entityId);
            case "SITE" -> sel.scopeId().equals(entitySites.get(entityId));
            case "GROUP" -> entityGroups.getOrDefault(entityId, Set.of()).contains(sel.scopeId());
            case "SERVICE" -> entityServices.getOrDefault(entityId, Set.of()).contains(sel.scopeId());
            default -> true;
        };
    }

    private String writeJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize JSON", e);
        }
    }
}
