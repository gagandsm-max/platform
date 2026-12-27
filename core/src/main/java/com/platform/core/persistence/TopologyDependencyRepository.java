package com.platform.core.persistence;

import com.platform.core.domain.incident.EntityDependencyEdge;
import com.platform.core.domain.incident.ServiceDefinition;
import com.platform.core.domain.incident.ServiceMember;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TopologyDependencyRepository {

    private static final RowMapper<EntityDependencyEdge> EDGE_MAPPER = (rs, rowNum) -> new EntityDependencyEdge(
            rs.getObject("edge_id", UUID.class),
            rs.getObject("tenant_id", UUID.class),
            rs.getObject("src_entity_id", UUID.class),
            rs.getObject("dst_entity_id", UUID.class),
            rs.getString("relationship"),
            rs.getString("provenance"),
            rs.getString("confidence"),
            JdbcTime.instant(rs.getTimestamp("observed_at")),
            rs.getInt("freshness_ttl_seconds"),
            rs.getBoolean("active"),
            rs.getLong("version"),
            JdbcTime.instant(rs.getTimestamp("created_at")),
            JdbcTime.instant(rs.getTimestamp("updated_at"))
    );

    private static final RowMapper<ServiceDefinition> SVC_MAPPER = (rs, rowNum) -> new ServiceDefinition(
            rs.getObject("service_id", UUID.class),
            rs.getObject("tenant_id", UUID.class),
            rs.getString("name"),
            rs.getString("criticality"),
            rs.getInt("min_healthy_members"),
            rs.getLong("version"),
            JdbcTime.instant(rs.getTimestamp("created_at")),
            JdbcTime.instant(rs.getTimestamp("updated_at"))
    );

    private static final RowMapper<ServiceMember> MEMBER_MAPPER = (rs, rowNum) -> new ServiceMember(
            rs.getObject("service_id", UUID.class),
            rs.getObject("tenant_id", UUID.class),
            rs.getObject("entity_id", UUID.class),
            rs.getString("role"),
            rs.getInt("weight"),
            JdbcTime.instant(rs.getTimestamp("created_at"))
    );

    private final NamedParameterJdbcTemplate jdbc;

    public TopologyDependencyRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsertEdge(EntityDependencyEdge e) {
        jdbc.update("""
                INSERT INTO platform.entity_dependency_edge (
                    edge_id, tenant_id, src_entity_id, dst_entity_id, relationship,
                    provenance, confidence, observed_at, freshness_ttl_seconds,
                    active, version, created_at, updated_at
                ) VALUES (
                    :edgeId, :tenantId, :srcEntityId, :dstEntityId, :relationship,
                    :provenance, :confidence, :observedAt, :ttl,
                    :active, :version, :createdAt, :updatedAt
                )
                ON CONFLICT (tenant_id, src_entity_id, dst_entity_id, relationship) DO UPDATE SET
                    provenance = EXCLUDED.provenance,
                    confidence = EXCLUDED.confidence,
                    observed_at = EXCLUDED.observed_at,
                    freshness_ttl_seconds = EXCLUDED.freshness_ttl_seconds,
                    active = EXCLUDED.active,
                    version = platform.entity_dependency_edge.version + 1,
                    updated_at = EXCLUDED.updated_at
                """,
                new MapSqlParameterSource()
                        .addValue("edgeId", e.edgeId())
                        .addValue("tenantId", e.tenantId())
                        .addValue("srcEntityId", e.srcEntityId())
                        .addValue("dstEntityId", e.dstEntityId())
                        .addValue("relationship", e.relationship())
                        .addValue("provenance", e.provenance())
                        .addValue("confidence", e.confidence())
                        .addValue("observedAt", JdbcTime.ts(e.observedAt()))
                        .addValue("ttl", e.freshnessTtlSeconds())
                        .addValue("active", e.active())
                        .addValue("version", e.version())
                        .addValue("createdAt", JdbcTime.ts(e.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(e.updatedAt())));
    }

    public List<EntityDependencyEdge> listActiveEdges(UUID tenantId) {
        return jdbc.query("""
                SELECT * FROM platform.entity_dependency_edge
                 WHERE tenant_id = :tenantId AND active = TRUE
                 ORDER BY edge_id ASC
                """,
                Map.of("tenantId", tenantId), EDGE_MAPPER);
    }

    /** OI7-02: Bounded entity-scoped edge query avoiding tenant-wide topology materialization. */
    public List<EntityDependencyEdge> listActiveEdgesForEntities(
            UUID tenantId,
            Collection<UUID> entityIds,
            int limit
    ) {
        if (entityIds == null || entityIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT * FROM platform.entity_dependency_edge
                 WHERE tenant_id = :tenantId
                   AND active = TRUE
                   AND (src_entity_id IN (:entityIds) OR dst_entity_id IN (:entityIds))
                 ORDER BY edge_id ASC
                 LIMIT :limit
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("entityIds", entityIds)
                        .addValue("limit", Math.max(1, Math.min(limit, 5000))),
                EDGE_MAPPER);
    }

    public Optional<EntityDependencyEdge> findEdgeById(UUID tenantId, UUID edgeId) {
        return jdbc.query("""
                SELECT * FROM platform.entity_dependency_edge
                 WHERE tenant_id = :tenantId AND edge_id = :edgeId
                """,
                Map.of("tenantId", tenantId, "edgeId", edgeId), EDGE_MAPPER).stream().findFirst();
    }

    public int deactivateEdgeWithVersionCheck(UUID tenantId, UUID edgeId, long expectedVersion, Instant updatedAt) {
        return jdbc.update("""
                UPDATE platform.entity_dependency_edge
                   SET active = FALSE,
                       version = version + 1,
                       updated_at = :updatedAt
                 WHERE tenant_id = :tenantId AND edge_id = :edgeId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("edgeId", edgeId)
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("updatedAt", JdbcTime.ts(updatedAt)));
    }

    public void insertService(ServiceDefinition def) {
        jdbc.update("""
                INSERT INTO platform.service_definition (
                    service_id, tenant_id, name, criticality, min_healthy_members, version, created_at, updated_at
                ) VALUES (
                    :serviceId, :tenantId, :name, :criticality, :minHealthy, :version, :createdAt, :updatedAt
                )
                """,
                new MapSqlParameterSource()
                        .addValue("serviceId", def.serviceId())
                        .addValue("tenantId", def.tenantId())
                        .addValue("name", def.name())
                        .addValue("criticality", def.criticality())
                        .addValue("minHealthy", def.minHealthyMembers())
                        .addValue("version", def.version())
                        .addValue("createdAt", JdbcTime.ts(def.createdAt()))
                        .addValue("updatedAt", JdbcTime.ts(def.updatedAt())));
    }

    public void addServiceMember(ServiceMember member) {
        jdbc.update("""
                INSERT INTO platform.service_member (
                    service_id, tenant_id, entity_id, role, weight, created_at
                ) VALUES (
                    :serviceId, :tenantId, :entityId, :role, :weight, :createdAt
                )
                ON CONFLICT (service_id, entity_id) DO UPDATE SET
                    role = EXCLUDED.role,
                    weight = EXCLUDED.weight
                """,
                Map.of("serviceId", member.serviceId(), "tenantId", member.tenantId(),
                        "entityId", member.entityId(), "role", member.role(),
                        "weight", member.weight(), "createdAt", JdbcTime.ts(member.createdAt())));
    }

    public List<ServiceDefinition> listServices(UUID tenantId) {
        return jdbc.query("""
                SELECT * FROM platform.service_definition
                 WHERE tenant_id = :tenantId
                 ORDER BY name ASC
                """,
                Map.of("tenantId", tenantId), SVC_MAPPER);
    }

    public List<ServiceDefinition> listServicesBounded(UUID tenantId, int limit) {
        return jdbc.query("""
                SELECT * FROM platform.service_definition
                 WHERE tenant_id = :tenantId
                 ORDER BY name ASC
                 LIMIT :limit
                """,
                Map.of("tenantId", tenantId, "limit", Math.max(1, limit)), SVC_MAPPER);
    }

    public List<ServiceDefinition> listServicesForEntitiesBounded(
            UUID tenantId,
            Collection<UUID> entityIds,
            int limit
    ) {
        if (entityIds == null || entityIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT s.*
                  FROM platform.service_definition s
                 WHERE s.tenant_id = :tenantId
                   AND EXISTS (
                       SELECT 1 FROM platform.service_member m
                        WHERE m.tenant_id = s.tenant_id
                          AND m.service_id = s.service_id
                          AND m.entity_id IN (:entityIds)
                   )
                 ORDER BY s.name ASC
                 LIMIT :limit
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("entityIds", entityIds)
                        .addValue("limit", Math.max(1, limit)),
                SVC_MAPPER);
    }

    public Optional<ServiceDefinition> findService(UUID tenantId, UUID serviceId) {
        return jdbc.query("""
                SELECT * FROM platform.service_definition
                 WHERE tenant_id = :tenantId AND service_id = :serviceId
                """,
                Map.of("tenantId", tenantId, "serviceId", serviceId), SVC_MAPPER).stream().findFirst();
    }

    public List<ServiceMember> listServiceMembers(UUID tenantId, UUID serviceId) {
        return jdbc.query("""
                SELECT * FROM platform.service_member
                 WHERE tenant_id = :tenantId AND service_id = :serviceId
                 ORDER BY entity_id ASC
                """,
                Map.of("tenantId", tenantId, "serviceId", serviceId), MEMBER_MAPPER);
    }

    public List<ServiceMember> listServiceMembersBounded(UUID tenantId, UUID serviceId, int limit) {
        return jdbc.query("""
                SELECT * FROM platform.service_member
                 WHERE tenant_id = :tenantId AND service_id = :serviceId
                 ORDER BY entity_id ASC
                 LIMIT :limit
                """,
                Map.of("tenantId", tenantId, "serviceId", serviceId, "limit", Math.max(1, limit)), MEMBER_MAPPER);
    }
}
