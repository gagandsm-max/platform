package com.platform.core.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.alert.AlertPolicyDefinitionV1;
import com.platform.core.domain.alert.ComparisonV1;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.EvaluationCadenceV1;
import com.platform.core.domain.alert.SeverityMappingV1;
import com.platform.core.domain.alert.SubjectSelectorV1;
import com.platform.core.domain.alert.ThresholdExprV1;
import com.platform.core.domain.alert.TriState;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit selector-resolution verification for OI-CUM-01 in {@link AlertPolicyRepository#listActivePolicyEvalStatesByEntity}.
 */
class AlertPolicyRepositorySelectorTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID E1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000101");
    private static final UUID E2 = UUID.fromString("018f0e0a-0000-7000-8000-000000000102");
    private static final UUID SITE_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000201");
    private static final UUID GROUP_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000301");
    private static final UUID SVC_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000401");
    private static final UUID P_TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000501");
    private static final UUID P_SITE = UUID.fromString("018f0e0a-0000-7000-8000-000000000502");
    private static final UUID P_GROUP = UUID.fromString("018f0e0a-0000-7000-8000-000000000503");
    private static final UUID P_SVC = UUID.fromString("018f0e0a-0000-7000-8000-000000000504");
    private static final UUID P_OTHER_ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-000000000505");
    private static final Instant NOW = Instant.parse("2026-12-10T05:00:00Z");

    @Test
    @SuppressWarnings("unchecked")
    void marksMissingApplicablePoliciesAsUnknownAcrossAllSelectorKinds() throws Exception {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        AlertPolicyRepository repo = new AlertPolicyRepository(jdbc, mapper);

        String defTenant = mapper.writeValueAsString(def("TENANT", null));
        String defSite = mapper.writeValueAsString(def("SITE", SITE_1));
        String defGroup = mapper.writeValueAsString(def("GROUP", GROUP_1));
        String defSvc = mapper.writeValueAsString(def("SERVICE", SVC_1));
        String defOtherEntity = mapper.writeValueAsString(def("ENTITY", E2));

        when(jdbc.query(anyString(), anyMap(), any(RowMapper.class))).thenAnswer(inv -> {
            RowMapper<Object> rm = inv.getArgument(2);
            return List.of(
                    rm.mapRow(policyRow(P_TENANT, defTenant), 0),
                    rm.mapRow(policyRow(P_SITE, defSite), 1),
                    rm.mapRow(policyRow(P_GROUP, defGroup), 2),
                    rm.mapRow(policyRow(P_SVC, defSvc), 3),
                    rm.mapRow(policyRow(P_OTHER_ENTITY, defOtherEntity), 4));
        });

        doAnswer(inv -> {
            String sql = inv.getArgument(0);
            RowCallbackHandler rch = inv.getArgument(2);
            if (sql.contains("alert_policy_eval_state")) {
                // Only P_TENANT has a persisted FALSE row for E1; SITE/GROUP/SERVICE are un-evaluated for E1.
                ResultSet rs = mock(ResultSet.class);
                when(rs.getObject("entity_id", UUID.class)).thenReturn(E1);
                when(rs.getObject("policy_id", UUID.class)).thenReturn(P_TENANT);
                when(rs.getObject("active_version_no", Integer.class)).thenReturn(2);
                when(rs.getTimestamp("version_activated_at")).thenReturn(Timestamp.from(NOW.minusSeconds(120)));
                when(rs.getTimestamp("last_observed_at")).thenReturn(Timestamp.from(NOW.minusSeconds(5)));
                when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(NOW.minusSeconds(5)));
                when(rs.getString("last_eval_result")).thenReturn("FALSE");
                when(rs.getInt("consecutive_true_count")).thenReturn(0);
                when(rs.getInt("consecutive_clear_count")).thenReturn(2);
                when(rs.getTimestamp("condition_started_at")).thenReturn(null);
                when(rs.getTimestamp("last_unknown_at")).thenReturn(null);
                when(rs.getString("last_counter_value")).thenReturn(null);
                when(rs.getObject("last_numeric_value")).thenReturn(15.0);
                when(rs.getInt("flap_transitions")).thenReturn(0);
                when(rs.getTimestamp("flap_window_started_at")).thenReturn(null);
                when(rs.getBoolean("flapping")).thenReturn(false);
                rch.processRow(rs);
            } else if (sql.contains("FROM platform.entity ")) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getObject("entity_id", UUID.class)).thenReturn(E1);
                when(rs.getObject("site_id", UUID.class)).thenReturn(SITE_1);
                rch.processRow(rs);
            } else if (sql.contains("entity_group_membership")) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getObject("entity_id", UUID.class)).thenReturn(E1);
                when(rs.getObject("group_id", UUID.class)).thenReturn(GROUP_1);
                rch.processRow(rs);
            } else if (sql.contains("service_member")) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getObject("entity_id", UUID.class)).thenReturn(E1);
                when(rs.getObject("service_id", UUID.class)).thenReturn(SVC_1);
                rch.processRow(rs);
            }
            return null;
        }).when(jdbc).query(anyString(), any(SqlParameterSource.class), any(RowCallbackHandler.class));

        Map<UUID, List<EvalStateSnapshot>> result = repo.listActivePolicyEvalStatesByEntity(TENANT, List.of(E1));
        List<EvalStateSnapshot> e1States = result.get(E1);
        // 1 persisted FALSE row (P_TENANT) + 3 missing applicable policies (P_SITE, P_GROUP, P_SVC); P_OTHER_ENTITY excluded.
        assertEquals(4, e1States.size());
        assertEquals(1, e1States.stream().filter(s -> s.lastEvalResult() == TriState.FALSE).count());
        assertEquals(3, e1States.stream().filter(s -> s.lastEvalResult() == TriState.UNKNOWN).count());
        assertFalse(e1States.stream().allMatch(s -> s.lastEvalResult() == TriState.FALSE));

        var keyed = repo.listActivePolicyEvalEvidenceByEntity(TENANT, List.of(E1)).get(E1);
        var persisted = keyed.stream().filter(row -> P_TENANT.equals(row.policyId())).findFirst().orElseThrow();
        assertEquals(Integer.valueOf(2), persisted.activeVersionNo());
        assertEquals(TriState.FALSE, persisted.state().lastEvalResult());
        var missing = keyed.stream().filter(row -> P_SITE.equals(row.policyId())).findFirst().orElseThrow();
        assertEquals(Integer.valueOf(1), missing.activeVersionNo());
        assertEquals(TriState.UNKNOWN, missing.state().lastEvalResult());
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsEmptyWhenNoActivePoliciesExist() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        AlertPolicyRepository repo = new AlertPolicyRepository(jdbc, mapper);

        when(jdbc.query(anyString(), anyMap(), any(RowMapper.class))).thenReturn(List.of());

        Map<UUID, List<EvalStateSnapshot>> result = repo.listActivePolicyEvalStatesByEntity(TENANT, List.of(E1));
        assertTrue(result.isEmpty());
    }

    private static ResultSet policyRow(UUID policyId, String defJson) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("policy_id", UUID.class)).thenReturn(policyId);
        when(rs.getObject("active_version_no", Integer.class)).thenReturn(1);
        when(rs.getString("definition")).thenReturn(defJson);
        return rs;
    }

    private static AlertPolicyDefinitionV1 def(String scopeKind, UUID scopeId) {
        return new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1(scopeKind, scopeId, "cpu.utilization", null, false),
                "CPU",
                ThresholdExprV1.staticExpr("cpu-hi", "cpu.utilization",
                        ComparisonV1.simple("GT", 90.0, "%"),
                        ComparisonV1.simple("LE", 80.0, "%")),
                null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-v1",
                Map.of());
    }
}
