package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.recurring.DesiredRecurringDefinition;
import com.platform.core.domain.recurring.IcmpParams;
import com.platform.core.domain.recurring.SnmpParams;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Consumer of the approved plan set (API-R2-04). It trusts only canonical bytes, and approves a
 * desired-state snapshot only when every delivered definition is one binding of that set.
 */
public final class ApprovedPlanSetConsumer {
    private ApprovedPlanSetConsumer() {}

    /** Accepts only bytes that are exactly the canonical form of what they parse to. */
    public static ApprovedPlanSetExport readCanonical(byte[] bytes) {
        ApprovedPlanSetExport plan = ApprovedPlanSetCanonicalCodec.fromCanonicalUtf8Bytes(bytes);
        if (!Arrays.equals(plan.canonicalBytes(), bytes)) {
            throw new DomainException("ENG_EXPORT_INVALID", "Export bytes are not in canonical form");
        }
        return plan;
    }

    /**
     * Empty when the persisted snapshot is wholly approved, otherwise the reason it must be withheld.
     * The approval pins one checksum over the Sensor's whole desired state, so a partial list could
     * never be claimed: the answer is for the snapshot, not for each row.
     */
    public static Optional<String> refusal(ApprovedPlanSetExport plan, ContextHandle handle, String sensorId,
                                           String desiredChecksum, List<DesiredRecurringDefinition> definitions) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(handle, "handle");
        if (!plan.tenantId().equals(handle.tenantId()) || !plan.deploymentId().equals(handle.deploymentId())
                || plan.contextRevision() != handle.contextRevision()
                || !plan.contextSha256().equals(handle.contextSha256())
                || !plan.approvalId().equals(handle.approvalId())) {
            return Optional.of("ENG_PLAN_SET_NOT_CURRENT");
        }
        if (!plan.sensorId().equals(sensorId) || !handle.sensorId().equals(sensorId)) {
            return Optional.of("ENG_PLAN_SET_OTHER_SENSOR");
        }
        Set<String> usedBindings = new HashSet<>();
        Set<String> usedExclusiveGroups = new HashSet<>();
        for (DesiredRecurringDefinition row : definitions) {
            ExportedBinding match = find(plan, row, desiredChecksum, usedBindings, true)
                    .or(() -> find(plan, row, desiredChecksum, usedBindings, false))
                    .orElse(null);
            if (match == null) {
                return Optional.of("ENG_PLAN_SET_UNAPPROVED_ASSIGNMENT");
            }
            usedBindings.add(match.bindingId());
            if (!"NONE".equals(match.exclusivityGroup()) && !usedExclusiveGroups.add(match.exclusivityGroup())) {
                return Optional.of("ENG_PLAN_SET_EXCLUSIVE_ALTERNATIVES");
            }
        }
        return Optional.empty();
    }

    /** Bindings pinned to this assignment id are tried before unpinned ones. */
    private static Optional<ExportedBinding> find(ApprovedPlanSetExport plan, DesiredRecurringDefinition row,
                                                  String desiredChecksum, Set<String> used, boolean pinned) {
        return plan.bindings().stream()
                .filter(b -> !used.contains(b.bindingId()))
                .filter(b -> pinned ? row.assignmentId().equals(b.assignmentId()) : b.assignmentId() == null)
                .filter(b -> matches(b, row, desiredChecksum))
                .findFirst();
    }

    private static boolean matches(ExportedBinding b, DesiredRecurringDefinition row, String desiredChecksum) {
        return b.desiredRecurringChecksum().equals(desiredChecksum)
                && b.assignmentKey().entityId().toString().equals(row.entityId())
                && b.assignmentKey().monitorDefinitionId().equals(row.monitorDefinitionId())
                && b.assignmentKey().protocol().equals(row.protocol())
                && b.schedulingClass().equals(row.schedulingClass())
                && b.executionClass().equals(row.executionClass())
                && b.cadenceMs() == row.cadenceMs()
                && b.freshnessMs() == row.freshnessMs()
                && b.phaseVersion() == row.phaseVersion()
                && b.executionTimeoutMs() == row.executionTimeoutMs()
                && b.credentialProfileRef().equals(row.credentialProfileRef())
                && matches(b.snmp(), row.snmp())
                && matches(b.icmp(), row.icmp());
    }

    private static boolean matches(SnmpParamsExport approved, SnmpParams row) {
        if (approved == null || row == null) {
            return approved == null && row == null;
        }
        SnmpLimitsExport limits = approved.limits();
        return approved.target().equals(row.target())
                && approved.port() == row.port()
                && approved.version().equals(row.version())
                && approved.operation().equals(row.operation())
                && approved.oids().equals(row.oids())
                && approved.timeoutMs() == row.timeoutMs()
                && limits.maxOids() == row.limits().maxOids()
                && limits.maxWalkEntries() == row.limits().maxWalkEntries()
                && limits.maxBulkRepetitions() == row.limits().maxBulkRepetitions()
                && limits.maxResults() == row.limits().maxResults()
                && limits.maxResultBytes() == row.limits().maxResultBytes();
    }

    private static boolean matches(IcmpParamsExport approved, IcmpParams row) {
        if (approved == null || row == null) {
            return approved == null && row == null;
        }
        return approved.target().equals(row.target())
                && approved.ipVersion() == row.ipVersion()
                && approved.samples() == row.samples()
                && approved.timeoutMs() == row.timeoutMs();
    }
}
