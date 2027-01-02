package com.platform.core.domain.topology;

import com.platform.core.domain.DomainException;
import com.platform.core.id.UuidV7;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Which device each device is reached through. The links form a graph without cycles, at most
 * {@value #MAX_DEPTH} deep, with at most {@value #MAX_UPSTREAMS} upstreams per device.
 */
@Service
public class DependencyService {

    static final int MAX_UPSTREAMS = 2;
    static final int MAX_DEPTH = 16;

    public record Link(UUID entityId, UUID upstreamEntityId) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final SecurityAuditEmitter audit;

    public DependencyService(NamedParameterJdbcTemplate jdbc, SecurityAuditEmitter audit) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** All current links of the tenant. */
    @Transactional(value = "transactionManager", readOnly = true)
    public List<Link> links(UUID tenantId) {
        return jdbc.query("SELECT entity_id, upstream_entity_id FROM platform.entity_dependency "
                        + "WHERE tenant_id = :tenant AND valid_to IS NULL ORDER BY entity_id, upstream_entity_id",
                new MapSqlParameterSource("tenant", tenantId),
                (rs, n) -> new Link(rs.getObject("entity_id", UUID.class),
                        rs.getObject("upstream_entity_id", UUID.class)));
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<UUID> upstreams(UUID tenantId, UUID entityId) {
        requireEntity(tenantId, entityId);
        return links(tenantId).stream().filter(link -> link.entityId().equals(entityId))
                .map(Link::upstreamEntityId).toList();
    }

    /** Replaces the device's upstreams. An empty list removes them. */
    @Transactional("transactionManager")
    public List<UUID> replace(UUID tenantId, UUID entityId, List<UUID> upstreams, String actor) {
        require(upstreams != null && upstreams.stream().allMatch(Objects::nonNull), "upstreamEntityIds is required");
        Set<UUID> wanted = new HashSet<>(upstreams);
        require(wanted.size() <= MAX_UPSTREAMS, "A device has at most " + MAX_UPSTREAMS + " upstream devices");
        require(!wanted.contains(entityId), "A device cannot depend on itself");
        // One change at a time per tenant, so two changes cannot close a loop between them.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('entity_dependency:' || :tenant, 0))",
                new MapSqlParameterSource("tenant", tenantId.toString()), rs -> { });
        requireEntity(tenantId, entityId);
        wanted.forEach(upstream -> requireEntity(tenantId, upstream));

        Map<UUID, Set<UUID>> up = new HashMap<>();
        Map<UUID, Set<UUID>> down = new HashMap<>();
        Set<UUID> current = new HashSet<>();
        for (Link link : links(tenantId)) {
            if (link.entityId().equals(entityId)) {
                current.add(link.upstreamEntityId());
                continue;
            }
            up.computeIfAbsent(link.entityId(), key -> new HashSet<>()).add(link.upstreamEntityId());
            down.computeIfAbsent(link.upstreamEntityId(), key -> new HashSet<>()).add(link.entityId());
        }
        int below = depth(entityId, down, entityId, wanted, new HashMap<>());
        int above = 0;
        for (UUID upstream : wanted) {
            above = Math.max(above, 1 + depth(upstream, up, entityId, Set.of(), new HashMap<>()));
        }
        require(above + below <= MAX_DEPTH, "The chain of devices would be deeper than " + MAX_DEPTH);

        Timestamp now = Timestamp.from(Instant.now());
        for (UUID removed : current) {
            if (!wanted.contains(removed)) {
                jdbc.update("UPDATE platform.entity_dependency SET valid_to = :now WHERE tenant_id = :tenant "
                                + "AND entity_id = :entity AND upstream_entity_id = :upstream AND valid_to IS NULL",
                        key(tenantId, entityId).addValue("upstream", removed).addValue("now", now));
            }
        }
        for (UUID added : wanted) {
            if (!current.contains(added)) {
                jdbc.update("INSERT INTO platform.entity_dependency (dependency_id, tenant_id, entity_id, "
                                + "upstream_entity_id, valid_from, created_by) "
                                + "VALUES (:id, :tenant, :entity, :upstream, :now, :actor)",
                        key(tenantId, entityId).addValue("id", UuidV7.generate()).addValue("upstream", added)
                                .addValue("now", now).addValue("actor", actor));
            }
        }
        if (!current.equals(wanted)) {
            audit(tenantId, actor, Map.of("entity_id", entityId.toString(),
                    "upstream_entity_ids", wanted.stream().map(UUID::toString).sorted().toList().toString()));
        }
        return wanted.stream().sorted().toList();
    }

    /**
     * Longest path from a device along the given edges. Meeting a forbidden device means the new link
     * would close a loop. The existing graph has none, so the walk ends.
     */
    private static int depth(UUID from, Map<UUID, Set<UUID>> edges, UUID changed, Set<UUID> forbidden,
                             Map<UUID, Integer> seen) {
        if (!forbidden.isEmpty() && forbidden.contains(from)) {
            throw new DomainException("VALIDATION_FAILED", "These devices would depend on each other in a loop");
        }
        Integer known = seen.get(from);
        if (known != null) {
            return known;
        }
        int deepest = 0;
        for (UUID next : edges.getOrDefault(from, Set.of())) {
            deepest = Math.max(deepest, 1 + depth(next, edges, changed, forbidden, seen));
        }
        seen.put(from, deepest);
        return deepest;
    }

    private void requireEntity(UUID tenantId, UUID entityId) {
        Integer found = jdbc.queryForObject("SELECT COUNT(*) FROM platform.entity "
                + "WHERE tenant_id = :tenant AND entity_id = :entity", key(tenantId, entityId), Integer.class);
        if (found == null || found == 0) {
            throw new DomainException("ENTITY_NOT_FOUND", "Entity not found");
        }
    }

    private void audit(UUID tenantId, String actor, Map<String, String> metadata) {
        UUID subject;
        try {
            subject = UUID.fromString(actor);
        } catch (IllegalArgumentException ex) {
            audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.ENTITY_DEPENDENCY_CHANGE,
                    AuditOutcome.SUCCESS, tenantId, "ENTITY_DEPENDENCY_CHANGED", metadata);
            return;
        }
        audit.emitUserEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.ENTITY_DEPENDENCY_CHANGE,
                AuditOutcome.SUCCESS, subject, tenantId, "ENTITY_DEPENDENCY_CHANGED", metadata);
    }

    private static MapSqlParameterSource key(UUID tenantId, UUID entityId) {
        return new MapSqlParameterSource("tenant", tenantId).addValue("entity", entityId);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new DomainException("VALIDATION_FAILED", message);
        }
    }
}
