package com.platform.core.api.dto;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ReportDtos {

    private ReportDtos() {
    }

    public record ReportDefinitionCreateRequest(
            String name,
            String type,
            Map<String, Object> scope,
            Map<String, Object> periodSpec,
            String format,
            String brandingRef
    ) {
    }

    public record ReportDefinitionUpdateRequest(
            Long expectedVersion,
            String name,
            Map<String, Object> scope,
            Map<String, Object> periodSpec,
            String format,
            String brandingRef
    ) {
    }

    public record ReportDefinitionDto(
            String reportDefId,
            String tenantId,
            String name,
            String type,
            Map<String, Object> scope,
            Map<String, Object> periodSpec,
            String format,
            String brandingRef,
            int currentVersionNo,
            long version,
            String createdAt,
            String updatedAt
    ) {
    }

    public record ReportRunCreateRequest(
            UUID definitionId,
            Integer version,
            String from,
            String to,
            String siteId,
            String groupId,
            String domain
    ) {
    }

    public record ReportRunCancelRequest(
            Long expectedVersion,
            String reason
    ) {
    }

    public record ReportArtifactSummaryDto(
            String artifactId,
            String format,
            String sha256,
            long sizeBytes,
            String state,
            String expiresAt
    ) {
    }

    public record ReportRunDto(
            String runId,
            String tenantId,
            String reportDefId,
            int definitionVersionNo,
            String obligationId,
            String plannedAt,
            String requestedBy,
            String state,
            Map<String, Object> quality,
            String failureCode,
            long version,
            String createdAt,
            String updatedAt,
            ReportArtifactSummaryDto artifact
    ) {
    }

    public record ReportObligationCreateRequest(
            UUID reportDefId,
            String rrule,
            String timezone,
            List<String> recipients,
            String delivery
    ) {
    }

    public record ReportObligationUpdateRequest(
            Long expectedVersion,
            String rrule,
            String timezone,
            List<String> recipients,
            String delivery
    ) {
    }

    public record ReportObligationDto(
            String obligationId,
            String tenantId,
            String reportDefId,
            String rrule,
            String timezone,
            List<String> recipients,
            String delivery,
            String state,
            String ownerPrincipal,
            long version,
            String createdAt,
            String updatedAt
    ) {
    }
}
