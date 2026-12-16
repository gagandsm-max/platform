package com.platform.core.domain.licensing.engineering;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * Engineering-only context authority, persistence, revocation, association, and immutable export contract.
 * Exposes explicit Mutation vs ReadOnly lookup modes matching R2/R3 §1.1 & §5 so no caller upgrades
 * SHARE -> UPDATE or violates the global lock order.
 */
public interface EngineeringContextService {

    ContextHandle currentContextForActiveDeploymentForMutation(UUID tenantId);

    ContextHandle currentContextForMutation(UUID deploymentId, UUID tenantId);

    ContextHandle currentContextForReadOnly(UUID deploymentId, UUID tenantId);

    default ContextHandle beforeTenantLockForMutation(UUID tenantId) {
        return currentContextForActiveDeploymentForMutation(tenantId);
    }

    void assertRevisionStillActive(ContextHandle expectedHandle, Instant now);

    ContextInstallResult installOrSupersede(
            LabApprovalContext context,
            Map<String, byte[]> trustSpkiByKid,
            Collection<String> activeProfiles,
            boolean engineeringStartupEnabled,
            boolean runtimeHotReloadAttempt,
            String externalProofKeySha256,
            Map<String, BoundedEvidenceReader.CapturedEvidence> capturedEvidence,
            ContextInstallMetadata metadata
    );

    ContextRevocationReceipt revokeContext(
            UUID deploymentId,
            UUID tenantId,
            long expectedRevision,
            String reason,
            String revokedBy
    );

    void recordIssuedGrantContext(
            ContextHandle activeContext,
            UUID grantId,
            String bindingId,
            UUID entityId,
            String protocol,
            String monitorDefinitionId,
            long assignmentGeneration,
            String planChecksum
    );

    void recordBoundGrantContext(
            ContextHandle activeContext,
            UUID grantId,
            String bindingId,
            String assignmentId,
            long assignmentGeneration,
            String planChecksum
    );

    void recordLeaseContextAssociation(
            ContextHandle activeContext,
            UUID leaseId,
            UUID grantId
    );

    void requireGrantLeaseContextCurrent(
            ContextHandle activeContext,
            UUID grantId,
            UUID leaseId,
            String sensorId
    );

    ApprovedPlanSetExport exportApprovedPlanSet(UUID deploymentId, UUID tenantId);
}
