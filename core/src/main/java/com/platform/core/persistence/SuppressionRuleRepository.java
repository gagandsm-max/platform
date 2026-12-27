package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.alert.SuppressionRule;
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
public class SuppressionRuleRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<SuppressionRule> rowMapper;

    public SuppressionRuleRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rowMapper = (rs, rowNum) -> new SuppressionRule(
                rs.getObject("rule_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("name"),
                rs.getString("type"),
                parseMap(rs.getString("scope")),
                parseMap(rs.getString("definition")),
                rs.getBoolean("enabled"),
                rs.getLong("version"),
                JdbcTime.instant(rs.getTimestamp("created_at")),
                JdbcTime.instant(rs.getTimestamp("updated_at"))
        );
    }

    public void insert(SuppressionRule rule) {
        jdbc.update("""
                INSERT INTO platform.suppression_rule (
                    rule_id, tenant_id, name, type, scope, definition, enabled, version, created_at, updated_at
                ) VALUES (
                    :ruleId, :tenantId, :name, :type, CAST(:scope AS JSONB), CAST(:definition AS JSONB),
                    :enabled, :version, :createdAt, :updatedAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("ruleId", rule.ruleId())
                        .addValue("tenantId", rule.tenantId())
                        .addValue("name", rule.name())
                        .addValue("type", rule.type())
                        .addValue("scope", writeJson(rule.scope()))
                        .addValue("definition", writeJson(rule.definition()))
                        .addValue("enabled", rule.enabled())
                        .addValue("version", rule.version())
                        .addValue("createdAt", JdbcTime.ts(rule.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(rule.updatedAt())));
    }

    public List<SuppressionRule> listByTenant(UUID tenantId) {
        return jdbc.query(
                "SELECT * FROM platform.suppression_rule WHERE tenant_id = :tenantId ORDER BY updated_at DESC",
                Map.of("tenantId", tenantId), rowMapper);
    }

    public Optional<SuppressionRule> findByTenantAndId(UUID tenantId, UUID ruleId) {
        return jdbc.query(
                "SELECT * FROM platform.suppression_rule WHERE tenant_id = :tenantId AND rule_id = :ruleId",
                Map.of("tenantId", tenantId, "ruleId", ruleId), rowMapper).stream().findFirst();
    }

    public int setEnabled(UUID tenantId, UUID ruleId, boolean enabled, long expectedVersion, Instant now) {
        return jdbc.update("""
                UPDATE platform.suppression_rule
                   SET enabled = :enabled, version = version + 1, updated_at = :now
                 WHERE tenant_id = :tenantId AND rule_id = :ruleId AND version = :expectedVersion
                """,
                Map.of("tenantId", tenantId, "ruleId", ruleId, "enabled", enabled,
                        "expectedVersion", expectedVersion, "now", JdbcTime.ts(now)));
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj == null ? Map.of() : obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
