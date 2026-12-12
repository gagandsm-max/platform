package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.incident.RcaFeedback;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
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
public class RcaRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<RcaInvestigation> invMapper;
    private final RowMapper<RcaRevision> revMapper;
    private final RowMapper<RcaFeedback> fbMapper;

    public RcaRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.invMapper = (rs, rowNum) -> new RcaInvestigation(
                rs.getObject("rca_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("incident_id", UUID.class),
                rs.getString("state"),
                (Integer) rs.getObject("current_revision_no"),
                rs.getLong("version"),
                JdbcTime.instant(rs.getTimestamp("created_at")),
                JdbcTime.instant(rs.getTimestamp("updated_at"))
        );
        this.revMapper = (rs, rowNum) -> new RcaRevision(
                rs.getObject("rca_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getInt("revision_no"),
                rs.getString("outcome"),
                parseMap(rs.getString("likely_cause")),
                rs.getString("confidence"),
                parseListMap(rs.getString("hypotheses")),
                parseListString(rs.getString("supporting_refs")),
                parseListString(rs.getString("contradicting_refs")),
                parseListString(rs.getString("missing_refs")),
                parseListMap(rs.getString("impacted_service_refs")),
                rs.getString("engine_version"),
                rs.getString("rule_set_version"),
                rs.getBytes("evidence_set_hash"),
                JdbcTime.instant(rs.getTimestamp("created_at"))
        );
        this.fbMapper = (rs, rowNum) -> new RcaFeedback(
                rs.getObject("feedback_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("rca_id", UUID.class),
                rs.getInt("revision_no"),
                rs.getString("verdict"),
                rs.getString("reason_code"),
                rs.getString("note"),
                rs.getString("actor_id"),
                JdbcTime.instant(rs.getTimestamp("created_at"))
        );
    }

    public void insertInvestigation(RcaInvestigation inv) {
        jdbc.update("""
                INSERT INTO platform.rca_investigation (
                    rca_id, tenant_id, incident_id, state, current_revision_no, version, created_at, updated_at
                ) VALUES (
                    :rcaId, :tenantId, :incidentId, :state, :revNo, :version, :createdAt, :updatedAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("rcaId", inv.rcaId())
                        .addValue("tenantId", inv.tenantId())
                        .addValue("incidentId", inv.incidentId())
                        .addValue("state", inv.state())
                        .addValue("revNo", inv.currentRevisionNo())
                        .addValue("version", inv.version())
                        .addValue("createdAt", JdbcTime.ts(inv.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(inv.updatedAt())));
    }

    public void updateInvestigation(UUID tenantId, UUID rcaId, String state, int revNo, Instant updatedAt) {
        jdbc.update("""
                UPDATE platform.rca_investigation
                   SET state = :state, current_revision_no = :revNo, version = version + 1, updated_at = :updatedAt
                 WHERE tenant_id = :tenantId AND rca_id = :rcaId
                """,
                Map.of("tenantId", tenantId, "rcaId", rcaId, "state", state,
                        "revNo", revNo, "updatedAt", JdbcTime.ts(updatedAt)));
    }

    public void insertRevision(RcaRevision rev) {
        jdbc.update("""
                INSERT INTO platform.rca_revision (
                    rca_id, tenant_id, revision_no, outcome, likely_cause, confidence, hypotheses,
                    supporting_refs, contradicting_refs, missing_refs, impacted_service_refs,
                    engine_version, rule_set_version, evidence_set_hash, created_at
                ) VALUES (
                    :rcaId, :tenantId, :revNo, :outcome, CAST(:likelyCause AS JSONB), :confidence, CAST(:hypotheses AS JSONB),
                    CAST(:supportingRefs AS JSONB), CAST(:contradictingRefs AS JSONB), CAST(:missingRefs AS JSONB),
                    CAST(:impactedServices AS JSONB), :engineVer, :ruleSetVer, :hash, :createdAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("rcaId", rev.rcaId())
                        .addValue("tenantId", rev.tenantId())
                        .addValue("revNo", rev.revisionNo())
                        .addValue("outcome", rev.outcome())
                        .addValue("likelyCause", writeJson(rev.likelyCause()))
                        .addValue("confidence", rev.confidence())
                        .addValue("hypotheses", writeJson(rev.hypotheses()))
                        .addValue("supportingRefs", writeJson(rev.supportingRefs()))
                        .addValue("contradictingRefs", writeJson(rev.contradictingRefs()))
                        .addValue("missingRefs", writeJson(rev.missingRefs()))
                        .addValue("impactedServices", writeJson(rev.impactedServiceRefs()))
                        .addValue("engineVer", rev.engineVersion())
                        .addValue("ruleSetVer", rev.ruleSetVersion())
                        .addValue("hash", rev.evidenceSetHash())
                        .addValue("createdAt", JdbcTime.ts(rev.createdAt())));
    }

    public Optional<RcaInvestigation> findByTenantAndIncident(UUID tenantId, UUID incidentId) {
        return jdbc.query(
                "SELECT * FROM platform.rca_investigation WHERE tenant_id = :tenantId AND incident_id = :incidentId",
                Map.of("tenantId", tenantId, "incidentId", incidentId), invMapper).stream().findFirst();
    }

    public Optional<RcaInvestigation> findByTenantAndId(UUID tenantId, UUID rcaId) {
        return jdbc.query(
                "SELECT * FROM platform.rca_investigation WHERE tenant_id = :tenantId AND rca_id = :rcaId",
                Map.of("tenantId", tenantId, "rcaId", rcaId), invMapper).stream().findFirst();
    }

    public List<RcaInvestigation> listInvestigations(UUID tenantId, int limit) {
        return jdbc.query(
                "SELECT * FROM platform.rca_investigation WHERE tenant_id = :tenantId ORDER BY updated_at DESC LIMIT :limit",
                Map.of("tenantId", tenantId, "limit", Math.max(1, Math.min(limit, 500))), invMapper);
    }

    public List<RcaRevision> listRevisions(UUID tenantId, UUID rcaId) {
        return jdbc.query(
                "SELECT * FROM platform.rca_revision WHERE tenant_id = :tenantId AND rca_id = :rcaId ORDER BY revision_no DESC",
                Map.of("tenantId", tenantId, "rcaId", rcaId), revMapper);
    }

    public List<RcaRevision> listRevisionsBounded(UUID tenantId, UUID rcaId, int limit) {
        return jdbc.query(
                "SELECT * FROM platform.rca_revision WHERE tenant_id = :tenantId AND rca_id = :rcaId ORDER BY revision_no DESC LIMIT :limit",
                Map.of("tenantId", tenantId, "rcaId", rcaId, "limit", Math.max(1, limit)), revMapper);
    }

    public Optional<RcaRevision> findRevision(UUID tenantId, UUID rcaId, int revisionNo) {
        return jdbc.query("""
                SELECT * FROM platform.rca_revision
                 WHERE tenant_id = :tenantId AND rca_id = :rcaId AND revision_no = :revNo
                """,
                Map.of("tenantId", tenantId, "rcaId", rcaId, "revNo", revisionNo), revMapper).stream().findFirst();
    }

    public void saveFeedback(RcaFeedback fb) {
        jdbc.update("""
                INSERT INTO platform.rca_feedback (
                    feedback_id, tenant_id, rca_id, revision_no, verdict, reason_code, note, actor_id, created_at
                ) VALUES (
                    :feedbackId, :tenantId, :rcaId, :revNo, :verdict, :reasonCode, :note, :actorId, :createdAt
                )
                ON CONFLICT (rca_id, revision_no, actor_id) DO UPDATE SET
                    verdict = EXCLUDED.verdict,
                    reason_code = EXCLUDED.reason_code,
                    note = EXCLUDED.note
                """,
                new MapSqlParameterSource()
                        .addValue("feedbackId", fb.feedbackId())
                        .addValue("tenantId", fb.tenantId())
                        .addValue("rcaId", fb.rcaId())
                        .addValue("revNo", fb.revisionNo())
                        .addValue("verdict", fb.verdict())
                        .addValue("reasonCode", fb.reasonCode())
                        .addValue("note", fb.note())
                        .addValue("actorId", fb.actorId())
                        .addValue("createdAt", JdbcTime.ts(fb.createdAt())));
    }

    public List<RcaFeedback> listFeedback(UUID tenantId, UUID rcaId) {
        return jdbc.query("""
                SELECT * FROM platform.rca_feedback
                 WHERE tenant_id = :tenantId AND rca_id = :rcaId
                 ORDER BY created_at DESC
                """,
                Map.of("tenantId", tenantId, "rcaId", rcaId), fbMapper);
    }

    public List<RcaFeedback> listFeedbackBounded(UUID tenantId, UUID rcaId, int limit) {
        return jdbc.query("""
                SELECT * FROM platform.rca_feedback
                 WHERE tenant_id = :tenantId AND rca_id = :rcaId
                 ORDER BY created_at DESC
                 LIMIT :limit
                """,
                Map.of("tenantId", tenantId, "rcaId", rcaId, "limit", Math.max(1, limit)), fbMapper);
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private List<Map<String, Object>> parseListMap(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<String> parseListString(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "null";
        }
    }
}
