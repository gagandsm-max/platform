package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.incident.EntityDependencyEdge;
import com.platform.core.domain.incident.ServiceDefinition;
import com.platform.core.domain.incident.ServiceImpactService;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Operational topology dependency edges (OP-DAF-TOP-*) and service-impact evaluation endpoints.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class TopologyDependencyController {

    private static final Set<String> VALID_RELATIONSHIPS = Set.of(
            "DEPENDS_ON", "UPSTREAM_OF", "HOSTED_ON", "MEMBER_OF", "SERVES");
    private static final Set<String> VALID_PROVENANCE = Set.of(
            "DECLARED", "LLDP", "CDP", "ROUTING", "PATH", "FLOW");
    private static final Set<String> VALID_CONFIDENCE = Set.of("HIGH", "MEDIUM", "LOW");
    private static final Set<String> VALID_MEMBER_ROLES = Set.of("PRIMARY", "REDUNDANT", "DEPENDENCY");

    private final TenantService tenants;
    private final TopologyDependencyRepository repo;
    private final ServiceImpactService impactService;
    private final Clock clock;

    @Autowired
    public TopologyDependencyController(
            TenantService tenants,
            TopologyDependencyRepository repo,
            ServiceImpactService impactService
    ) {
        this(tenants, repo, impactService, Clock.systemUTC());
    }

    TopologyDependencyController(
            TenantService tenants,
            TopologyDependencyRepository repo,
            ServiceImpactService impactService,
            Clock clock
    ) {
        this.tenants = tenants;
        this.repo = repo;
        this.impactService = impactService;
        this.clock = clock;
    }

    @GetMapping("/query/topology:graph")
    public Map<String, Object> graph(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) UUID entity_id,
            @RequestParam(required = false) String as_of
    ) {
        tenants.requireExists(tenantId);
        Instant checkAt = parseAsOf(as_of, Instant.now(clock));
        List<EntityDependencyEdge> edges = repo.listActiveEdges(tenantId).stream()
                .filter(e -> entity_id == null
                        || entity_id.equals(e.srcEntityId())
                        || entity_id.equals(e.dstEntityId()))
                .filter(e -> e.isFreshAt(checkAt))
                .toList();
        return Map.of("edges", edges, "asOf", checkAt.toString());
    }

    @PostMapping("/topology/edges")
    public EntityDependencyEdge upsertEdge(
            @PathVariable UUID tenantId,
            @RequestBody EdgeUpsertReq req
    ) {
        tenants.requireExists(tenantId);
        if (req == null || req.srcEntityId() == null || req.dstEntityId() == null
                || req.srcEntityId().equals(req.dstEntityId())) {
            throw new DomainException("VALIDATION_FAILED", "Distinct srcEntityId and dstEntityId are required");
        }
        String relationship = normalizeAllowed(req.relationship(), VALID_RELATIONSHIPS, "relationship");
        String provenance = normalizeAllowed(req.provenance(), VALID_PROVENANCE, "provenance");
        String confidence = normalizeAllowed(req.confidence(), VALID_CONFIDENCE, "confidence");
        int ttlSeconds = req.freshnessTtlSeconds() == null ? 3600 : req.freshnessTtlSeconds();
        if (ttlSeconds <= 0) {
            throw new DomainException("VALIDATION_FAILED", "freshnessTtlSeconds must be positive");
        }
        Instant now = Instant.now(clock);
        EntityDependencyEdge edge = new EntityDependencyEdge(
                UuidV7.generate(), tenantId, req.srcEntityId(), req.dstEntityId(),
                relationship, provenance, confidence, now, ttlSeconds, true, 1L, now, now);
        repo.upsertEdge(edge);
        return edge;
    }

    @PostMapping("/services")
    public ServiceDefinition createService(@PathVariable UUID tenantId, @RequestBody ServiceCreateReq req) {
        tenants.requireExists(tenantId);
        if (req == null || req.name() == null || req.name().isBlank() || req.name().trim().length() > 160) {
            throw new DomainException("VALIDATION_FAILED", "Service name must be 1..160 characters");
        }
        int minHealthy = req.minHealthyMembers() == null ? 1 : req.minHealthyMembers();
        if (minHealthy < 1) {
            throw new DomainException("VALIDATION_FAILED", "minHealthyMembers must be >= 1");
        }
        String criticality = (req.criticality() == null || req.criticality().isBlank())
                ? "HIGH"
                : req.criticality().trim().toUpperCase(Locale.ROOT);
        if (req.members() != null) {
            for (ServiceMemberReq m : req.members()) {
                if (m.entityId() == null) {
                    throw new DomainException("VALIDATION_FAILED", "Service member entityId is required");
                }
                if (m.role() != null && !m.role().isBlank()) {
                    normalizeAllowed(m.role(), VALID_MEMBER_ROLES, "member role");
                }
                if (m.weight() != null && m.weight() < 1) {
                    throw new DomainException("VALIDATION_FAILED", "Service member weight must be >= 1");
                }
            }
        }
        Instant now = Instant.now(clock);
        ServiceDefinition def = new ServiceDefinition(
                UuidV7.generate(), tenantId, req.name().trim(),
                criticality, minHealthy, 1L, now, now);
        repo.insertService(def);
        if (req.members() != null) {
            for (ServiceMemberReq m : req.members()) {
                String role = (m.role() == null || m.role().isBlank())
                        ? "PRIMARY"
                        : normalizeAllowed(m.role(), VALID_MEMBER_ROLES, "member role");
                repo.addServiceMember(new ServiceMember(
                        def.serviceId(), tenantId, m.entityId(), role,
                        m.weight() == null ? 1 : m.weight(), now));
            }
        }
        return def;
    }

    private static Instant parseAsOf(String asOf, Instant fallback) {
        if (asOf == null || asOf.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(asOf.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainException("VALIDATION_FAILED", "as_of must be an ISO-8601 instant");
        }
    }

    private static String normalizeAllowed(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", field + " is required");
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new DomainException("VALIDATION_FAILED", "Unsupported " + field + ": " + raw);
        }
        return norm;
    }

    @PostMapping("/topology/edges/{edgeId}:deactivate")
    public ResponseEntity<EntityDependencyEdge> deactivateEdge(
            @PathVariable UUID tenantId,
            @PathVariable UUID edgeId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) EdgeDeactivateReq req
    ) {
        tenants.requireExists(tenantId);
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req == null ? null : req.expectedVersion());
        EntityDependencyEdge existing = repo.findEdgeById(tenantId, edgeId)
                .orElseThrow(() -> new DomainException("TOPOLOGY_EDGE_NOT_FOUND", "Topology edge not found"));
        if (existing.version() != ver) {
            throw new DomainException("STALE_VERSION", "Topology edge version conflict");
        }
        Instant now = Instant.now(clock);
        int updated = repo.deactivateEdgeWithVersionCheck(tenantId, edgeId, ver, now);
        if (updated == 0) {
            throw new DomainException("STALE_VERSION", "Topology edge version conflict");
        }
        EntityDependencyEdge reloaded = repo.findEdgeById(tenantId, edgeId).orElseThrow();
        return ResponseEntity.ok().eTag("\"" + reloaded.version() + "\"").body(reloaded);
    }

    @GetMapping("/services")
    public List<ServiceDefinition> listServices(@PathVariable UUID tenantId) {
        tenants.requireExists(tenantId);
        return repo.listServices(tenantId);
    }

    @GetMapping("/services/{serviceId}")
    public Map<String, Object> getService(@PathVariable UUID tenantId, @PathVariable UUID serviceId) {
        tenants.requireExists(tenantId);
        ServiceDefinition def = repo.findService(tenantId, serviceId)
                .orElseThrow(() -> new DomainException("SERVICE_NOT_FOUND", "Service not found"));
        List<ServiceMember> members = repo.listServiceMembers(tenantId, serviceId);
        return Map.of("service", def, "members", members);
    }

    @GetMapping("/services/{serviceId}/impact")
    public List<Map<String, Object>> serviceImpact(@PathVariable UUID tenantId, @PathVariable UUID serviceId) {
        tenants.requireExists(tenantId);
        List<ServiceMember> members = repo.listServiceMembers(tenantId, serviceId);
        Set<UUID> ids = members.stream().map(ServiceMember::entityId).collect(java.util.stream.Collectors.toSet());
        return impactService.assessImpactedServices(tenantId, ids);
    }

    public record EdgeDeactivateReq(Long expectedVersion) {
    }

    public record EdgeUpsertReq(
            UUID srcEntityId, UUID dstEntityId, String relationship, String provenance,
            String confidence, Integer freshnessTtlSeconds
    ) {
    }

    public record ServiceMemberReq(UUID entityId, String role, Integer weight) {
    }

    public record ServiceCreateReq(String name, String criticality, Integer minHealthyMembers, List<ServiceMemberReq> members) {
    }
}
