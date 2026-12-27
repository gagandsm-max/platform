package com.platform.core.api.dto;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class AlertLifecycleDtos {

    private AlertLifecycleDtos() {
    }

    public record AlertAckRequest(Long expectedVersion, String note) {
    }

    public record AlertAssignRequest(Long expectedVersion, String assigneeRef, String reason) {
    }

    public record AlertNoteRequest(Long expectedVersion, String note) {
    }

    public record AlertReasonRequest(Long expectedVersion, String reason) {
    }

    public record AlertMuteRequest(Long expectedVersion, String until, String reason) {
    }

    public record AlertBulkItem(UUID alertId, long expectedVersion) {
    }

    public record AlertBulkActionRequest(
            List<AlertBulkItem> items,
            String action,
            String assigneeRef,
            String reason
    ) {
    }

    public record AlertLifecycleEventDto(
            String eventId,
            long seq,
            String fromState,
            String toState,
            String actorType,
            String actorId,
            String reason,
            Map<String, Object> detail,
            String occurredAt
    ) {
    }

    public record MaintenanceCreateRequest(
            Map<String, Object> scope,
            String timezone,
            String startsAt,
            String endsAt,
            String effect,
            String reason,
            String ticketRef
    ) {
    }

    public record MaintenanceWindowDto(
            String windowId,
            String tenantId,
            Map<String, Object> scope,
            String timezone,
            String startsAt,
            String endsAt,
            String effect,
            String state,
            String reason,
            String ticketRef,
            long version
    ) {
    }

    public record MaintenanceUpdateRequest(
            Long expectedVersion,
            String startsAt,
            String endsAt,
            String effect,
            String reason,
            String ticketRef
    ) {
    }

    public record MaintenancePreviewRequest(
            Map<String, Object> scope
    ) {
    }

    public record MaintenancePreviewResponse(
            int affectedCount
    ) {
    }
}
