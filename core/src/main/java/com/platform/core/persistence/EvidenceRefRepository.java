package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.alert.EvidenceRefRecord;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class EvidenceRefRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<EvidenceRefRecord> rowMapper;

    public EvidenceRefRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rowMapper = (rs, rowNum) -> {
            String summaryJson = rs.getString("summary");
            Map<String, Object> summary = Map.of();
            if (summaryJson != null && !summaryJson.isBlank()) {
                try {
                    summary = this.mapper.readValue(summaryJson, new TypeReference<>() {});
                } catch (Exception ignored) {
                    summary = Map.of();
                }
            }
            return new EvidenceRefRecord(
                    rs.getObject("evidence_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("kind"),
                    rs.getString("source_system"),
                    rs.getString("source_ref"),
                    rs.getObject("entity_id", UUID.class),
                    JdbcTime.instant(rs.getTimestamp("observed_from")),
                    JdbcTime.instant(rs.getTimestamp("observed_to")),
                    rs.getString("quality"),
                    rs.getBytes("content_hash"),
                    rs.getString("retention_class"),
                    summary,
                    JdbcTime.instant(rs.getTimestamp("created_at"))
            );
        };
    }

    public void insert(EvidenceRefRecord record) {
        String summaryJson;
        try {
            summaryJson = mapper.writeValueAsString(record.summary() == null ? Map.of() : record.summary());
        } catch (Exception e) {
            summaryJson = "{}";
        }
        jdbc.update("""
                INSERT INTO platform.evidence_ref (
                    evidence_id, tenant_id, kind, source_system, source_ref, entity_id,
                    observed_from, observed_to, quality, content_hash, retention_class, summary, created_at
                ) VALUES (
                    :evidenceId, :tenantId, :kind, :sourceSystem, :sourceRef, :entityId,
                    :observedFrom, :observedTo, :quality, :contentHash, :retentionClass, CAST(:summary AS JSONB), :createdAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("evidenceId", record.evidenceId())
                        .addValue("tenantId", record.tenantId())
                        .addValue("kind", record.kind())
                        .addValue("sourceSystem", record.sourceSystem())
                        .addValue("sourceRef", record.sourceRef())
                        .addValue("entityId", record.entityId())
                        .addValue("observedFrom", JdbcTime.ts(record.observedFrom()))
                        .addValue("observedTo", JdbcTime.ts(record.observedTo()))
                        .addValue("quality", record.quality())
                        .addValue("contentHash", record.contentHash())
                        .addValue("retentionClass", record.retentionClass())
                        .addValue("summary", summaryJson)
                        .addValue("createdAt", JdbcTime.ts(record.createdAt())));
    }

    public Optional<EvidenceRefRecord> findByTenantAndId(UUID tenantId, UUID evidenceId) {
        List<EvidenceRefRecord> rows = jdbc.query("""
                SELECT * FROM platform.evidence_ref
                 WHERE tenant_id = :tenantId AND evidence_id = :evidenceId
                """,
                Map.of("tenantId", tenantId, "evidenceId", evidenceId),
                rowMapper);
        return rows.stream().findFirst();
    }
}
