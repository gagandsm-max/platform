package com.platform.core.sensorcontrol.pollgrant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.engineering.ContextHandle;
import com.platform.core.domain.licensing.engineering.EngineeringContextService;
import com.platform.core.domain.licensing.engineering.PlanBindingSpec;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Engineering-only A1b seam between the selected poll-grant classes and the #484 store.
 *
 * <p>Holds no authority state. Every call takes the handle obtained inside the caller's own
 * transaction; nothing is cached across calls, transactions or threads. Product values are passed
 * through unchanged: this class never rewrites a checksum to make the store accept it.
 */
class EngineeringGrantAssociations {
    private final EngineeringContextService contexts;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    EngineeringGrantAssociations(EngineeringContextService contexts, NamedParameterJdbcTemplate jdbc) {
        this.contexts = Objects.requireNonNull(contexts, "contexts");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    /**
     * Mutation boundary: deployment, sorted trust keys, tenant, context head. Call before the first
     * tenant or Sensor lock. Refuses a Sensor other than the one the active context approves.
     */
    ContextHandle enter(UUID tenantId, String sensorId) {
        ContextHandle context = contexts.beforeTenantLockForMutation(tenantId);
        if (!context.sensorId().equals(sensorId)) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT", "Sensor is not approved by the active context");
        }
        return context;
    }

    void issued(ContextHandle context, SensorPollGrant grant) {
        contexts.recordIssuedGrantContext(context, grant.grantId(), bindingId(context, grant), grant.entityId(),
                grant.protocol().name(), grant.profilePlanId(), grant.assignmentGeneration(), grant.profilePlanVersion());
    }

    void bound(ContextHandle context, SensorPollGrant grant, String assignmentId, String planChecksum) {
        contexts.recordBoundGrantContext(context, grant.grantId(), bindingId(context, grant), assignmentId,
                grant.assignmentGeneration(), planChecksum);
    }

    void leased(ContextHandle context, UUID leaseId, UUID grantId) {
        contexts.recordLeaseContextAssociation(context, leaseId, grantId);
    }

    /** {@code leaseId} null checks the issued grant association only. */
    void requireCurrent(ContextHandle context, UUID grantId, UUID leaseId, String sensorId) {
        contexts.requireGrantLeaseContextCurrent(context, grantId, leaseId, sensorId);
    }

    /**
     * The one approved binding for this grant's entity, Sensor, monitor and protocol. The monitor is
     * read from the binding's own pinned profile revision; zero or several matches refuse.
     */
    private String bindingId(ContextHandle context, SensorPollGrant grant) {
        List<String> matches = new ArrayList<>(1);
        for (PlanBindingSpec binding : context.planBindings()) {
            if (binding.entityId().equals(grant.entityId()) && binding.sensorId().equals(grant.sensorId())
                    && declares(context.tenantId(), binding, grant.profilePlanId(), grant.protocol().name())) {
                matches.add(binding.bindingId());
            }
        }
        if (matches.size() != 1) {
            throw new DomainException("ENG_CONTEXT_PLAN_MISMATCH",
                    "Expected exactly one approved binding for the grant, found " + matches.size());
        }
        return matches.get(0);
    }

    private boolean declares(UUID tenantId, PlanBindingSpec binding, String monitorDefinitionId, String protocol) {
        var definitions = jdbc.query("""
                SELECT definition::text FROM platform.monitoring_profile_revision
                WHERE tenant_id=:tenant AND profile_id=:profile AND version=:version AND content_sha256=:digest
                FOR SHARE
                """,
                Map.of("tenant", tenantId, "profile", binding.profileId(), "version", binding.profileVersion(),
                        "digest", binding.profileDigestSha256()),
                (rs, n) -> rs.getString(1));
        if (definitions.size() != 1) {
            throw new DomainException("ENG_CONTEXT_PLAN_MISMATCH",
                    "Pinned profile revision unavailable for binding " + binding.bindingId());
        }
        try {
            for (var monitor : json.readTree(definitions.get(0)).path("monitors")) {
                if (monitorDefinitionId.equals(monitor.path("monitorDefinitionId").asText())
                        && protocol.equals(monitor.path("protocol").asText())) {
                    return true;
                }
            }
            return false;
        } catch (java.io.IOException ex) {
            throw new DomainException("ENG_CONTEXT_PLAN_MISMATCH",
                    "Pinned profile definition unreadable for binding " + binding.bindingId());
        }
    }
}
