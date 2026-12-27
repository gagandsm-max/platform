package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.util.Objects;
import java.util.UUID;

/** Immutable single monitor binding exported inside {@link ApprovedPlanSetExport}. */
public record ExportedBinding(
        String bindingId,
        String assignmentId,
        AssignmentKey assignmentKey,
        UUID profileId,
        long profileVersion,
        String profileSha256,
        String planSha256,
        String desiredControlChecksum,
        String desiredRecurringChecksum,
        String schedulingClass,
        String executionClass,
        long cadenceMs,
        long freshnessMs,
        int phaseVersion,
        long executionTimeoutMs,
        String credentialProfileRef,
        SnmpParamsExport snmp,
        IcmpParamsExport icmp,
        int multiplicity,
        String exclusivityGroup,
        String coexistenceGroup
) {
    public ExportedBinding {
        if (bindingId == null || bindingId.isBlank() || bindingId.length() > 128) {
            throw new DomainException("ENG_EXPORT_INVALID", "bindingId required");
        }
        if (assignmentId != null && (assignmentId.isBlank() || assignmentId.length() > 128)) {
            throw new DomainException("ENG_EXPORT_INVALID", "assignmentId when present must be non-blank <= 128");
        }
        Objects.requireNonNull(assignmentKey, "assignmentKey required");
        Objects.requireNonNull(profileId, "profileId required");
        if (profileVersion < 1) {
            throw new DomainException("ENG_EXPORT_INVALID", "profileVersion must be positive int64");
        }
        requireHex64(profileSha256, "profileSha256");
        requireHex64(planSha256, "planSha256");
        requireHex64(desiredControlChecksum, "desiredControlChecksum");
        requireHex64(desiredRecurringChecksum, "desiredRecurringChecksum");
        if (schedulingClass == null || schedulingClass.isBlank()) {
            throw new DomainException("ENG_EXPORT_INVALID", "schedulingClass required");
        }
        if (!"NETWORK_POLL".equals(executionClass)) {
            throw new DomainException("ENG_EXPORT_INVALID", "executionClass must be NETWORK_POLL");
        }
        if (cadenceMs <= 0 || freshnessMs <= 0 || phaseVersion < 1 || executionTimeoutMs <= 0) {
            throw new DomainException("ENG_EXPORT_INVALID", "cadence/freshness/phaseVersion/executionTimeout must be positive");
        }
        if (credentialProfileRef == null || credentialProfileRef.length() > 256) {
            throw new DomainException("ENG_EXPORT_INVALID", "credentialProfileRef required (empty for ICMP)");
        }
        if ("SNMP".equals(assignmentKey.protocol())) {
            if (snmp == null || icmp != null) {
                throw new DomainException("ENG_EXPORT_INVALID", "SNMP binding requires non-null snmp and null icmp");
            }
            if (snmp.timeoutMs() > executionTimeoutMs) {
                throw new DomainException("ENG_EXPORT_INVALID", "snmp.timeout_ms must be <= execution_timeout_ms");
            }
        } else {
            if (icmp == null || snmp != null || !credentialProfileRef.isEmpty()) {
                throw new DomainException("ENG_EXPORT_INVALID", "ICMP binding requires non-null icmp, null snmp, and empty credential_profile_ref");
            }
            if (icmp.timeoutMs() > executionTimeoutMs) {
                throw new DomainException("ENG_EXPORT_INVALID", "icmp.timeout_ms must be <= execution_timeout_ms");
            }
        }
        if (multiplicity != 1) {
            throw new DomainException("ENG_EXPORT_INVALID", "multiplicity must be exactly 1");
        }
        if (exclusivityGroup == null || exclusivityGroup.isBlank() || coexistenceGroup == null || coexistenceGroup.isBlank()) {
            throw new DomainException("ENG_EXPORT_INVALID", "exclusivityGroup and coexistenceGroup required");
        }
    }

    private static void requireHex64(String v, String name) {
        if (v == null || !v.matches("^[0-9a-f]{64}$")) {
            throw new DomainException("ENG_EXPORT_INVALID", name + " must be 64-hex lowercase");
        }
    }
}
