package com.platform.core.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.reporting.ReportArtifact;
import com.platform.core.domain.reporting.ReportDefinition;
import com.platform.core.domain.reporting.ReportObligation;
import com.platform.core.domain.reporting.ReportRun;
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
public class ReportRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<ReportDefinition> defMapper;
    private final RowMapper<ReportObligation> obligationMapper;
    private final RowMapper<ReportRun> runMapper;
    private final RowMapper<ReportArtifact> artifactMapper;

    public ReportRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.defMapper = (rs, rowNum) -> new ReportDefinition(
                rs.getObject("report_def_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("name"),
                rs.getString("type"),
                parseMap(rs.getString("scope")),
                parseMap(rs.getString("period_spec")),
                rs.getString("format"),
                rs.getString("branding_ref"),
                rs.getInt("current_version_no"),
                rs.getLong("version"),
                JdbcTime.instant(rs.getTimestamp("created_at")),
                JdbcTime.instant(rs.getTimestamp("updated_at"))
        );
        this.obligationMapper = (rs, rowNum) -> new ReportObligation(
                rs.getObject("obligation_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("report_def_id", UUID.class),
                rs.getString("rrule"),
                rs.getString("timezone"),
                parseStringList(rs.getString("recipients")),
                rs.getString("delivery"),
                rs.getString("state"),
                rs.getString("owner_principal"),
                rs.getLong("version"),
                JdbcTime.instant(rs.getTimestamp("created_at")),
                JdbcTime.instant(rs.getTimestamp("updated_at"))
        );
        this.runMapper = (rs, rowNum) -> new ReportRun(
                rs.getObject("run_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("report_def_id", UUID.class),
                rs.getInt("definition_version_no"),
                rs.getObject("obligation_id", UUID.class),
                JdbcTime.instant(rs.getTimestamp("planned_at")),
                rs.getString("requested_by"),
                rs.getString("state"),
                parseMap(rs.getString("quality")),
                rs.getString("failure_code"),
                JdbcTime.instant(rs.getTimestamp("lease_expires_at")),
                rs.getLong("version"),
                JdbcTime.instant(rs.getTimestamp("created_at")),
                JdbcTime.instant(rs.getTimestamp("updated_at"))
        );
        this.artifactMapper = (rs, rowNum) -> new ReportArtifact(
                rs.getObject("artifact_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("run_id", UUID.class),
                rs.getString("format"),
                rs.getBytes("checksum"),
                rs.getLong("size_bytes"),
                rs.getString("storage_ref"),
                rs.getBytes("payload_bytes"),
                rs.getString("branding_ref"),
                rs.getString("state"),
                JdbcTime.instant(rs.getTimestamp("expires_at")),
                JdbcTime.instant(rs.getTimestamp("created_at"))
        );
    }

    public void insertDefinition(ReportDefinition def, Map<String, Object> versionSnapshot, byte[] contentHash) {
        jdbc.update("""
                INSERT INTO platform.report_definition (
                    report_def_id, tenant_id, name, type, scope, period_spec, format,
                    branding_ref, current_version_no, version, created_at, updated_at
                ) VALUES (
                    :defId, :tenantId, :name, :type, CAST(:scope AS JSONB), CAST(:periodSpec AS JSONB), :format,
                    :brandingRef, :versionNo, :version, :createdAt, :updatedAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("defId", def.reportDefId())
                        .addValue("tenantId", def.tenantId())
                        .addValue("name", def.name())
                        .addValue("type", def.type())
                        .addValue("scope", writeJson(def.scope()))
                        .addValue("periodSpec", writeJson(def.periodSpec()))
                        .addValue("format", def.format())
                        .addValue("brandingRef", def.brandingRef())
                        .addValue("versionNo", def.currentVersionNo())
                        .addValue("version", def.version())
                        .addValue("createdAt", JdbcTime.ts(def.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(def.updatedAt())));

        insertDefinitionVersion(def.reportDefId(), def.tenantId(), def.currentVersionNo(),
                versionSnapshot, contentHash, def.createdAt());
    }

    public void insertDefinitionVersion(
            UUID reportDefId, UUID tenantId, int versionNo, Map<String, Object> snapshot, byte[] contentHash, Instant createdAt
    ) {
        jdbc.update("""
                INSERT INTO platform.report_definition_version (
                    report_def_id, tenant_id, version_no, definition, content_hash, created_at
                ) VALUES (
                    :defId, :tenantId, :versionNo, CAST(:definition AS JSONB), :contentHash, :createdAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("defId", reportDefId)
                        .addValue("tenantId", tenantId)
                        .addValue("versionNo", versionNo)
                        .addValue("definition", writeJson(snapshot))
                        .addValue("contentHash", contentHash)
                        .addValue("createdAt", JdbcTime.ts(createdAt)));
    }

    public int updateDefinitionWithVersionCheck(
            UUID tenantId,
            UUID reportDefId,
            String name,
            Map<String, Object> scope,
            Map<String, Object> periodSpec,
            String format,
            String brandingRef,
            int nextVersionNo,
            long expectedVersion,
            Instant updatedAt
    ) {
        return jdbc.update("""
                UPDATE platform.report_definition
                   SET name = COALESCE(:name, name),
                       scope = COALESCE(CAST(:scope AS JSONB), scope),
                       period_spec = COALESCE(CAST(:periodSpec AS JSONB), period_spec),
                       format = COALESCE(:format, format),
                       branding_ref = COALESCE(:brandingRef, branding_ref),
                       current_version_no = :nextVersionNo,
                       version = version + 1,
                       updated_at = :updatedAt
                 WHERE tenant_id = :tenantId AND report_def_id = :defId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("defId", reportDefId)
                        .addValue("name", name)
                        .addValue("scope", scope == null ? null : writeJson(scope))
                        .addValue("periodSpec", periodSpec == null ? null : writeJson(periodSpec))
                        .addValue("format", format)
                        .addValue("brandingRef", brandingRef)
                        .addValue("nextVersionNo", nextVersionNo)
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("updatedAt", JdbcTime.ts(updatedAt)));
    }

    public Optional<ReportDefinition> findDefinition(UUID tenantId, UUID reportDefId) {
        return jdbc.query(
                "SELECT * FROM platform.report_definition WHERE tenant_id = :tenantId AND report_def_id = :defId",
                Map.of("tenantId", tenantId, "defId", reportDefId),
                defMapper).stream().findFirst();
    }

    public List<ReportDefinition> listDefinitions(UUID tenantId, int limit, long offset) {
        return jdbc.query("""
                SELECT * FROM platform.report_definition
                 WHERE tenant_id = :tenantId
                 ORDER BY updated_at DESC, report_def_id DESC
                 LIMIT :limit OFFSET :offset
                """,
                Map.of("tenantId", tenantId, "limit", limit, "offset", offset),
                defMapper);
    }

    public void insertObligation(ReportObligation ob) {
        jdbc.update("""
                INSERT INTO platform.report_obligation (
                    obligation_id, tenant_id, report_def_id, rrule, timezone, recipients,
                    delivery, state, owner_principal, version, created_at, updated_at
                ) VALUES (
                    :obId, :tenantId, :defId, :rrule, :timezone, CAST(:recipients AS JSONB),
                    :delivery, :state, :ownerPrincipal, :version, :createdAt, :updatedAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("obId", ob.obligationId())
                        .addValue("tenantId", ob.tenantId())
                        .addValue("defId", ob.reportDefId())
                        .addValue("rrule", ob.rrule())
                        .addValue("timezone", ob.timezone())
                        .addValue("recipients", writeJson(ob.recipients()))
                        .addValue("delivery", ob.delivery())
                        .addValue("state", ob.state())
                        .addValue("ownerPrincipal", ob.ownerPrincipal())
                        .addValue("version", ob.version())
                        .addValue("createdAt", JdbcTime.ts(ob.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(ob.updatedAt())));
    }

    public Optional<ReportObligation> findObligation(UUID tenantId, UUID obligationId) {
        return jdbc.query(
                "SELECT * FROM platform.report_obligation WHERE tenant_id = :tenantId AND obligation_id = :obId",
                Map.of("tenantId", tenantId, "obId", obligationId),
                obligationMapper).stream().findFirst();
    }

    public List<ReportObligation> listObligations(UUID tenantId, int limit, long offset) {
        return jdbc.query("""
                SELECT * FROM platform.report_obligation
                 WHERE tenant_id = :tenantId
                 ORDER BY updated_at DESC
                 LIMIT :limit OFFSET :offset
                """,
                Map.of("tenantId", tenantId, "limit", limit, "offset", offset),
                obligationMapper);
    }

    public int updateObligation(
            UUID tenantId, UUID obligationId, String rrule, String timezone, List<String> recipients,
            String delivery, String state, long expectedVersion, Instant updatedAt
    ) {
        return jdbc.update("""
                UPDATE platform.report_obligation
                   SET rrule = COALESCE(:rrule, rrule),
                       timezone = COALESCE(:timezone, timezone),
                       recipients = COALESCE(CAST(:recipients AS JSONB), recipients),
                       delivery = COALESCE(:delivery, delivery),
                       state = COALESCE(:state, state),
                       version = version + 1,
                       updated_at = :updatedAt
                 WHERE tenant_id = :tenantId AND obligation_id = :obId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("obId", obligationId)
                        .addValue("rrule", rrule)
                        .addValue("timezone", timezone)
                        .addValue("recipients", recipients == null ? null : writeJson(recipients))
                        .addValue("delivery", delivery)
                        .addValue("state", state)
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("updatedAt", JdbcTime.ts(updatedAt)));
    }

    public void insertRun(ReportRun run) {
        jdbc.update("""
                INSERT INTO platform.report_run (
                    run_id, tenant_id, report_def_id, definition_version_no, obligation_id,
                    planned_at, requested_by, state, quality, failure_code, lease_expires_at,
                    version, created_at, updated_at
                ) VALUES (
                    :runId, :tenantId, :defId, :verNo, :obId,
                    :plannedAt, :requestedBy, :state, CAST(:quality AS JSONB), :failureCode, :leaseExpiresAt,
                    :version, :createdAt, :updatedAt
                )
                """, runParams(run));
    }

    public boolean insertRunIfAbsent(ReportRun run) {
        int rows = jdbc.update("""
                INSERT INTO platform.report_run (
                    run_id, tenant_id, report_def_id, definition_version_no, obligation_id,
                    planned_at, requested_by, state, quality, failure_code, lease_expires_at,
                    version, created_at, updated_at
                ) VALUES (
                    :runId, :tenantId, :defId, :verNo, :obId,
                    :plannedAt, :requestedBy, :state, CAST(:quality AS JSONB), :failureCode, :leaseExpiresAt,
                    :version, :createdAt, :updatedAt
                )
                ON CONFLICT (tenant_id, obligation_id, planned_at) DO NOTHING
                """, runParams(run));
        return rows > 0;
    }

    private MapSqlParameterSource runParams(ReportRun run) {
        return new MapSqlParameterSource()
                .addValue("runId", run.runId())
                .addValue("tenantId", run.tenantId())
                .addValue("defId", run.reportDefId())
                .addValue("verNo", run.definitionVersionNo())
                .addValue("obId", run.obligationId())
                .addValue("plannedAt", JdbcTime.ts(run.plannedAt()))
                .addValue("requestedBy", run.requestedBy())
                .addValue("state", run.state())
                .addValue("quality", writeJson(run.quality()))
                .addValue("failureCode", run.failureCode())
                .addValue("leaseExpiresAt", JdbcTime.ts(run.leaseExpiresAt()))
                .addValue("version", run.version())
                .addValue("createdAt", JdbcTime.ts(run.createdAt()))
                .addValue("updatedAt", JdbcTime.ts(run.updatedAt()));
    }

    public int updateRunStateWithVersionCheck(
            UUID tenantId, UUID runId, String state, Map<String, Object> quality, String failureCode,
            long expectedVersion, Instant updatedAt
    ) {
        return jdbc.update("""
                UPDATE platform.report_run
                   SET state = :state,
                       quality = COALESCE(CAST(:quality AS JSONB), quality),
                       failure_code = COALESCE(:failureCode, failure_code),
                       version = version + 1,
                       updated_at = :updatedAt
                 WHERE tenant_id = :tenantId AND run_id = :runId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("runId", runId)
                        .addValue("state", state)
                        .addValue("quality", quality == null ? null : writeJson(quality))
                        .addValue("failureCode", failureCode)
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("updatedAt", JdbcTime.ts(updatedAt)));
    }

    public Optional<ReportRun> findRun(UUID tenantId, UUID runId) {
        return jdbc.query(
                "SELECT * FROM platform.report_run WHERE tenant_id = :tenantId AND run_id = :runId",
                Map.of("tenantId", tenantId, "runId", runId),
                runMapper).stream().findFirst();
    }

    public List<ReportRun> listRuns(
            UUID tenantId, UUID definitionId, UUID obligationId, String state,
            Instant from, Instant to, int limit, long offset
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("tenantId", tenantId)
                .addValue("limit", limit)
                .addValue("offset", offset);
        StringBuilder sql = new StringBuilder("SELECT * FROM platform.report_run WHERE tenant_id = :tenantId");
        if (definitionId != null) {
            sql.append(" AND report_def_id = :defId");
            params.addValue("defId", definitionId);
        }
        if (obligationId != null) {
            sql.append(" AND obligation_id = :obId");
            params.addValue("obId", obligationId);
        }
        if (state != null) {
            sql.append(" AND state = :state");
            params.addValue("state", state);
        }
        if (from != null) {
            sql.append(" AND created_at >= :fromTs");
            params.addValue("fromTs", JdbcTime.ts(from));
        }
        if (to != null) {
            sql.append(" AND created_at <= :toTs");
            params.addValue("toTs", JdbcTime.ts(to));
        }
        sql.append(" ORDER BY created_at DESC, run_id DESC LIMIT :limit OFFSET :offset");
        return jdbc.query(sql.toString(), params, runMapper);
    }

    public void insertArtifact(ReportArtifact art) {
        jdbc.update("""
                INSERT INTO platform.report_artifact (
                    artifact_id, tenant_id, run_id, format, checksum, size_bytes,
                    storage_ref, payload_bytes, branding_ref, state, expires_at, created_at
                ) VALUES (
                    :artId, :tenantId, :runId, :format, :checksum, :sizeBytes,
                    :storageRef, :payloadBytes, :brandingRef, :state, :expiresAt, :createdAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("artId", art.artifactId())
                        .addValue("tenantId", art.tenantId())
                        .addValue("runId", art.runId())
                        .addValue("format", art.format())
                        .addValue("checksum", art.checksum())
                        .addValue("sizeBytes", art.sizeBytes())
                        .addValue("storageRef", art.storageRef())
                        .addValue("payloadBytes", art.payloadBytes())
                        .addValue("brandingRef", art.brandingRef())
                        .addValue("state", art.state())
                        .addValue("expiresAt", JdbcTime.ts(art.expiresAt()))
                        .addValue("createdAt", JdbcTime.ts(art.createdAt())));
    }

    public Optional<ReportArtifact> findArtifactByRun(UUID tenantId, UUID runId) {
        return jdbc.query(
                "SELECT * FROM platform.report_artifact WHERE tenant_id = :tenantId AND run_id = :runId",
                Map.of("tenantId", tenantId, "runId", runId),
                artifactMapper).stream().findFirst();
    }

    public int updateArtifactState(UUID tenantId, UUID runId, String state) {
        return jdbc.update("""
                UPDATE platform.report_artifact
                   SET state = :state
                 WHERE tenant_id = :tenantId AND run_id = :runId
                """,
                Map.of("tenantId", tenantId, "runId", runId, "state", state));
    }

    public Optional<ReportRun> findRunByObligationAndPlannedAt(UUID tenantId, UUID obligationId, Instant plannedAt) {
        return jdbc.query("""
                SELECT * FROM platform.report_run
                 WHERE tenant_id = :tenantId AND obligation_id = :obId AND planned_at = :plannedAt
                """,
                Map.of("tenantId", tenantId, "obId", obligationId, "plannedAt", JdbcTime.ts(plannedAt)),
                runMapper).stream().findFirst();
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

    private List<String> parseStringList(String json) {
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
            return mapper.writeValueAsString(obj == null ? Map.of() : obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
