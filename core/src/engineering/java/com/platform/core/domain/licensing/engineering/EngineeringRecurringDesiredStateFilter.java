package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import com.platform.core.domain.recurring.SensorRecurringDesiredState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Recurring desired state as the engineering build delivers it: wholly approved, or withheld.
 *
 * <p>Withheld is the never-mutated snapshot (generation 0, no definitions). A Sensor that has applied a
 * later generation rejects it as stale and keeps what it has, so no invented checksum can block a later
 * approval; the claim guard refuses that older work. Nothing is added or deleted here. A snapshot with
 * no definitions adds no work and is delivered as it is.
 */
@Component
public class EngineeringRecurringDesiredStateFilter {
    private static final Logger log = LoggerFactory.getLogger(EngineeringRecurringDesiredStateFilter.class);

    private final EngineeringContextService contexts;
    private final SensorRecurringAssignmentService assignments;
    private final TransactionTemplate transaction;

    public EngineeringRecurringDesiredStateFilter(
            EngineeringContextService contexts,
            SensorRecurringAssignmentService assignments,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
        this.contexts = Objects.requireNonNull(contexts, "contexts");
        this.assignments = Objects.requireNonNull(assignments, "assignments");
        this.transaction = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    public SensorRecurringDesiredState desiredState(UUID tenantId, String sensorId) {
        try {
            return transaction.execute(status -> {
                // Lock order: deployment, trust, tenant and context head before the Sensor's rows.
                ContextHandle handle = contexts.beforeTenantLockForMutation(tenantId);
                ApprovedPlanSetExport plan = ApprovedPlanSetConsumer.readCanonical(
                        contexts.exportApprovedPlanSet(handle.deploymentId(), tenantId).canonicalBytes());
                SensorRecurringDesiredState current = assignments.getDesiredState(tenantId, sensorId);
                if (current.definitions().isEmpty()) {
                    return current;
                }
                Optional<String> refused = ApprovedPlanSetConsumer.refusal(
                        plan, handle, sensorId, current.checksum(), current.definitions());
                if (refused.isPresent()) {
                    return withheld(sensorId, refused.get());
                }
                contexts.assertRevisionStillActive(handle, null);
                return current;
            });
        } catch (DomainException denial) {
            if (!denial.getCode().startsWith("ENG_") && !denial.getCode().startsWith("LICENCE_")) {
                throw denial;
            }
            // The refused transaction rolled back. Existing scope cleanup still has to commit.
            SensorRecurringDesiredState current = assignments.getDesiredState(tenantId, sensorId);
            return current.definitions().isEmpty() ? current : withheld(sensorId, denial.getCode());
        }
    }

    private static SensorRecurringDesiredState withheld(String sensorId, String reason) {
        log.warn("Recurring desired state withheld for sensor={} reason={}", sensorId, reason);
        return SensorRecurringDesiredState.empty();
    }
}
