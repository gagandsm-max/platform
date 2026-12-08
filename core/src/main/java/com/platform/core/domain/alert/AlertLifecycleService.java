package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertMuteRepository;
import com.platform.core.persistence.MaintenanceWindowRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * OP-ALERT-ACK / ASSIGN / NOTE / RESOLVE / CLOSE / MUTE / BULK & Maintenance Window service.
 * Enforces separate ack vs assign semantics, optimistic concurrency, CLOSED immutability,
 * and append-only {@code alert_lifecycle_event} audit records (Platform_17 §15.4, Platform_22 §4.2).
 */
@Service
public class AlertLifecycleService {

    private static final int MAX_BULK_IDS = 100;
    private static final Set<String> VALID_EFFECTS = Set.of(
            "SUPPRESS_NOTIFICATIONS", "SUPPRESS_ALERTING", "EXPECTED_STATE");

    private final TenantService tenants;
    private final AlertCurrentRepository alertRepo;
    private final AlertLifecycleEventRepository eventRepo;
    private final AlertMuteRepository muteRepo;
    private final MaintenanceWindowRepository maintenanceRepo;
    private final Clock clock;
    private final TransactionTemplate itemTxTemplate;

    @Autowired
    public AlertLifecycleService(
            TenantService tenants,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            AlertMuteRepository muteRepo,
            MaintenanceWindowRepository maintenanceRepo,
            @Autowired(required = false) @Qualifier("transactionManager") @Nullable PlatformTransactionManager txManager
    ) {
        this(tenants, alertRepo, eventRepo, muteRepo, maintenanceRepo, Clock.systemUTC(), txManager);
    }

    public AlertLifecycleService(
            TenantService tenants,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            AlertMuteRepository muteRepo,
            MaintenanceWindowRepository maintenanceRepo
    ) {
        this(tenants, alertRepo, eventRepo, muteRepo, maintenanceRepo, Clock.systemUTC(), null);
    }

    AlertLifecycleService(
            TenantService tenants,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            AlertMuteRepository muteRepo,
            MaintenanceWindowRepository maintenanceRepo,
            Clock clock
    ) {
        this(tenants, alertRepo, eventRepo, muteRepo, maintenanceRepo, clock, null);
    }

    AlertLifecycleService(
            TenantService tenants,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            AlertMuteRepository muteRepo,
            MaintenanceWindowRepository maintenanceRepo,
            Clock clock,
            @Nullable PlatformTransactionManager txManager
    ) {
        this.tenants = tenants;
        this.alertRepo = alertRepo;
        this.eventRepo = eventRepo;
        this.muteRepo = muteRepo;
        this.maintenanceRepo = maintenanceRepo;
        this.clock = clock;
        if (txManager != null) {
            TransactionTemplate tpl = new TransactionTemplate(txManager);
            tpl.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.itemTxTemplate = tpl;
        } else {
            this.itemTxTemplate = null;
        }
    }

    @Transactional("transactionManager")
    public AlertCurrent acknowledge(
            UUID tenantId,
            UUID alertId,
            long expectedVersion,
            String actorId,
            String note
    ) {
        tenants.requireExists(tenantId);
        AlertCurrent current = requireForUpdate(tenantId, alertId, expectedVersion);
        if ("CLOSED".equals(current.lifecycleState())) {
            throw new DomainException("ALERT_CLOSED", "Closed alerts cannot be acknowledged");
        }
        // Platform_17: ALREADY_ACKNOWLEDGED(200 no-op)
        if ("ACKNOWLEDGED".equals(current.lifecycleState())
                || "INVESTIGATING".equals(current.lifecycleState())
                || "MONITORING_RECOVERY".equals(current.lifecycleState())
                || "RESOLVED".equals(current.lifecycleState())) {
            return current;
        }
        Instant now = Instant.now(clock);
        AlertCurrent updated = new AlertCurrent(
                current.alertId(),
                tenantId,
                current.alertKey(),
                current.entityId(),
                current.policyId(),
                current.policyVersionNo(),
                current.semanticState(),
                current.severity(),
                current.confidence(),
                "ACKNOWLEDGED",
                current.assigneeRef(),
                actorId,
                now,
                current.overlayFlags(),
                current.occurrenceCount(),
                current.firstFiredAt(),
                current.lastEvaluatedAt(),
                current.evidenceRef(),
                current.incidentId(),
                current.version() + 1L,
                current.createdAt(),
                now
        );
        persistUpdate(updated, expectedVersion);
        appendEvent(tenantId, alertId, current.lifecycleState(), "ACKNOWLEDGED", actorId,
                note == null || note.isBlank() ? "Acknowledged by operator" : note.trim(), now);
        return updated;
    }

    @Transactional
    public AlertCurrent assign(
            UUID tenantId,
            UUID alertId,
            long expectedVersion,
            String actorId,
            String assigneeRef,
            String reason
    ) {
        tenants.requireExists(tenantId);
        if (assigneeRef == null || assigneeRef.isBlank() || assigneeRef.trim().length() > 256) {
            throw new DomainException("VALIDATION_FAILED", "assigneeRef must be 1..256 characters");
        }
        AlertCurrent current = requireForUpdate(tenantId, alertId, expectedVersion);
        if ("CLOSED".equals(current.lifecycleState())) {
            throw new DomainException("ALERT_CLOSED", "Closed alerts cannot be assigned");
        }
        Instant now = Instant.now(clock);
        // Platform_22 §4.2: assignment does not drop ACKNOWLEDGED or overwrite ackedBy.
        String nextLifecycle = "NEW".equals(current.lifecycleState()) ? "ASSIGNED" : current.lifecycleState();
        AlertCurrent updated = new AlertCurrent(
                current.alertId(),
                tenantId,
                current.alertKey(),
                current.entityId(),
                current.policyId(),
                current.policyVersionNo(),
                current.semanticState(),
                current.severity(),
                current.confidence(),
                nextLifecycle,
                assigneeRef.trim(),
                current.ackedBy(),
                current.ackedAt(),
                current.overlayFlags(),
                current.occurrenceCount(),
                current.firstFiredAt(),
                current.lastEvaluatedAt(),
                current.evidenceRef(),
                current.incidentId(),
                current.version() + 1L,
                current.createdAt(),
                now
        );
        persistUpdate(updated, expectedVersion);
        appendEvent(tenantId, alertId, current.lifecycleState(), nextLifecycle, actorId,
                reason == null || reason.isBlank() ? "Assigned to " + assigneeRef.trim() : reason.trim(), now);
        return updated;
    }

    @Transactional
    public AlertCurrent note(
            UUID tenantId,
            UUID alertId,
            long expectedVersion,
            String actorId,
            String note
    ) {
        tenants.requireExists(tenantId);
        if (note == null || note.isBlank() || note.trim().length() > 4000) {
            throw new DomainException("VALIDATION_FAILED", "note must be 1..4000 characters");
        }
        AlertCurrent current = requireForUpdate(tenantId, alertId, expectedVersion);
        if ("CLOSED".equals(current.lifecycleState())) {
            throw new DomainException("ALERT_CLOSED", "Closed alerts cannot accept notes");
        }
        Instant now = Instant.now(clock);
        AlertCurrent updated = new AlertCurrent(
                current.alertId(), tenantId, current.alertKey(), current.entityId(), current.policyId(),
                current.policyVersionNo(), current.semanticState(), current.severity(), current.confidence(),
                current.lifecycleState(), current.assigneeRef(), current.ackedBy(), current.ackedAt(),
                current.overlayFlags(), current.occurrenceCount(), current.firstFiredAt(),
                current.lastEvaluatedAt(), current.evidenceRef(), current.incidentId(),
                current.version() + 1L, current.createdAt(), now
        );
        persistUpdate(updated, expectedVersion);
        appendEvent(tenantId, alertId, current.lifecycleState(), current.lifecycleState(), actorId, note.trim(), now);
        return updated;
    }

    @Transactional
    public AlertCurrent resolve(
            UUID tenantId,
            UUID alertId,
            long expectedVersion,
            String actorId,
            String reason
    ) {
        return transitionTerminal(tenantId, alertId, expectedVersion, actorId, "RESOLVED", reason);
    }

    @Transactional
    public AlertCurrent close(
            UUID tenantId,
            UUID alertId,
            long expectedVersion,
            String actorId,
            String reason
    ) {
        return transitionTerminal(tenantId, alertId, expectedVersion, actorId, "CLOSED", reason);
    }

    private AlertCurrent transitionTerminal(
            UUID tenantId,
            UUID alertId,
            long expectedVersion,
            String actorId,
            String targetState,
            String reason
    ) {
        tenants.requireExists(tenantId);
        if (reason == null || reason.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "reason is required");
        }
        AlertCurrent current = requireForUpdate(tenantId, alertId, expectedVersion);
        if ("CLOSED".equals(current.lifecycleState())) {
            throw new DomainException("ALERT_CLOSED", "Alert is already CLOSED");
        }
        if (targetState.equals(current.lifecycleState())) {
            return current;
        }
        Instant now = Instant.now(clock);
        AlertCurrent updated = new AlertCurrent(
                current.alertId(), tenantId, current.alertKey(), current.entityId(), current.policyId(),
                current.policyVersionNo(), current.semanticState(), current.severity(), current.confidence(),
                targetState, current.assigneeRef(), current.ackedBy(), current.ackedAt(),
                current.overlayFlags(), current.occurrenceCount(), current.firstFiredAt(),
                current.lastEvaluatedAt(), current.evidenceRef(), current.incidentId(),
                current.version() + 1L, current.createdAt(), now
        );
        persistUpdate(updated, expectedVersion);
        appendEvent(tenantId, alertId, current.lifecycleState(), targetState, actorId, reason.trim(), now);
        return updated;
    }

    @Transactional
    public AlertCurrent muteAlert(
            UUID tenantId,
            UUID alertId,
            long expectedVersion,
            String actorId,
            Instant mutedUntil,
            String reason
    ) {
        tenants.requireExists(tenantId);
        Instant now = Instant.now(clock);
        if (mutedUntil == null || !mutedUntil.isAfter(now)) {
            throw new DomainException("VALIDATION_FAILED", "mutedUntil must be in the future");
        }
        if (reason == null || reason.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "reason is required for mute");
        }
        AlertCurrent current = requireForUpdate(tenantId, alertId, expectedVersion);
        if ("CLOSED".equals(current.lifecycleState())) {
            throw new DomainException("ALERT_CLOSED", "Closed alerts cannot be muted");
        }

        AlertMute mute = new AlertMute(
                UuidV7.generate(),
                tenantId,
                actorId,
                null,
                "ALERT",
                alertId.toString(),
                mutedUntil,
                reason.trim(),
                true,
                1L,
                now,
                now
        );
        muteRepo.insert(mute);

        Set<String> flags = new LinkedHashSet<>(current.overlayFlags() == null ? List.of() : current.overlayFlags());
        flags.add("MUTED");
        AlertCurrent updated = new AlertCurrent(
                current.alertId(), tenantId, current.alertKey(), current.entityId(), current.policyId(),
                current.policyVersionNo(), current.semanticState(), current.severity(), current.confidence(),
                current.lifecycleState(), current.assigneeRef(), current.ackedBy(), current.ackedAt(),
                List.copyOf(flags), current.occurrenceCount(), current.firstFiredAt(),
                current.lastEvaluatedAt(), current.evidenceRef(), current.incidentId(),
                current.version() + 1L, current.createdAt(), now
        );
        persistUpdate(updated, expectedVersion);
        appendEvent(tenantId, alertId, current.lifecycleState(), current.lifecycleState(), actorId,
                "Muted until " + mutedUntil + ": " + reason.trim(), now);
        return updated;
    }

    @Transactional
    public AlertCurrent unmuteAlert(UUID tenantId, UUID alertId, String actorId, String reason) {
        tenants.requireExists(tenantId);
        AlertCurrent current = alertRepo.findByTenantAndIdForUpdate(tenantId, alertId)
                .orElseThrow(() -> new DomainException("ALERT_NOT_FOUND", "Alert not found"));
        Instant now = Instant.now(clock);
        muteRepo.deactivateForAlert(tenantId, alertId.toString(), now);

        List<String> flags = (current.overlayFlags() == null ? List.<String>of() : current.overlayFlags()).stream()
                .filter(f -> !"MUTED".equals(f))
                .toList();
        AlertCurrent updated = new AlertCurrent(
                current.alertId(), tenantId, current.alertKey(), current.entityId(), current.policyId(),
                current.policyVersionNo(), current.semanticState(), current.severity(), current.confidence(),
                current.lifecycleState(), current.assigneeRef(), current.ackedBy(), current.ackedAt(),
                flags, current.occurrenceCount(), current.firstFiredAt(),
                current.lastEvaluatedAt(), current.evidenceRef(), current.incidentId(),
                current.version() + 1L, current.createdAt(), now
        );
        persistUpdate(updated, current.version());
        appendEvent(tenantId, alertId, current.lifecycleState(), current.lifecycleState(), actorId,
                reason == null || reason.isBlank() ? "Unmuted" : reason.trim(), now);
        return updated;
    }

    public List<BulkItemResult> bulkAction(
            UUID tenantId,
            List<BulkActionTarget> targets,
            String action,
            String assigneeRef,
            String reasonOrNote,
            String actorId
    ) {
        tenants.requireExists(tenantId);
        if (targets == null || targets.isEmpty() || targets.size() > MAX_BULK_IDS) {
            throw new DomainException("VALIDATION_FAILED", "targets must contain 1.." + MAX_BULK_IDS + " items");
        }
        String normalizedAction = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ACKNOWLEDGE", "ASSIGN", "NOTE", "RESOLVE", "CLOSE", "UNMUTE").contains(normalizedAction)) {
            throw new DomainException("VALIDATION_FAILED", "Unsupported bulk action: " + action);
        }
        List<BulkItemResult> results = new ArrayList<>(targets.size());
        for (BulkActionTarget item : targets) {
            if (item == null || item.alertId() == null) {
                throw new DomainException("VALIDATION_FAILED", "Each bulk action item requires a non-null alertId");
            }
            try {
                AlertCurrent updated = executeBulkItem(
                        tenantId, item, normalizedAction, assigneeRef, reasonOrNote, actorId);
                results.add(new BulkItemResult(item.alertId().toString(), "APPLIED", null, updated.version()));
            } catch (DomainException ex) {
                results.add(new BulkItemResult(item.alertId().toString(), "FAILED", ex.getCode(), null));
            }
        }
        return results;
    }

    private AlertCurrent executeBulkItem(
            UUID tenantId,
            BulkActionTarget item,
            String normalizedAction,
            String assigneeRef,
            String reasonOrNote,
            String actorId
    ) {
        if (itemTxTemplate != null) {
            return itemTxTemplate.execute(status -> dispatchBulkItem(
                    tenantId, item, normalizedAction, assigneeRef, reasonOrNote, actorId));
        }
        return dispatchBulkItem(tenantId, item, normalizedAction, assigneeRef, reasonOrNote, actorId);
    }

    private AlertCurrent dispatchBulkItem(
            UUID tenantId,
            BulkActionTarget item,
            String normalizedAction,
            String assigneeRef,
            String reasonOrNote,
            String actorId
    ) {
        return switch (normalizedAction) {
            case "ACKNOWLEDGE" -> acknowledge(tenantId, item.alertId(), item.expectedVersion(), actorId, reasonOrNote);
            case "ASSIGN" -> assign(tenantId, item.alertId(), item.expectedVersion(), actorId, assigneeRef, reasonOrNote);
            case "NOTE" -> note(tenantId, item.alertId(), item.expectedVersion(), actorId, reasonOrNote);
            case "RESOLVE" -> resolve(tenantId, item.alertId(), item.expectedVersion(), actorId, reasonOrNote);
            case "CLOSE" -> close(tenantId, item.alertId(), item.expectedVersion(), actorId, reasonOrNote);
            case "UNMUTE" -> unmuteAlert(tenantId, item.alertId(), actorId, reasonOrNote);
            default -> throw new DomainException("VALIDATION_FAILED", "Unsupported bulk action: " + normalizedAction);
        };
    }

    public List<AlertLifecycleEvent> listEvents(UUID tenantId, UUID alertId) {
        tenants.requireExists(tenantId);
        alertRepo.findByTenantAndId(tenantId, alertId)
                .orElseThrow(() -> new DomainException("ALERT_NOT_FOUND", "Alert not found"));
        return eventRepo.listForAlert(tenantId, alertId);
    }

    @Transactional
    public MaintenanceWindow createMaintenanceWindow(
            UUID tenantId,
            Map<String, Object> scope,
            String timezone,
            Instant startsAt,
            Instant endsAt,
            String effect,
            String reason,
            String ticketRef,
            String actorId
    ) {
        tenants.requireExists(tenantId);
        if (startsAt == null || endsAt == null || !endsAt.isAfter(startsAt)) {
            throw new DomainException("VALIDATION_FAILED", "endsAt must be after startsAt");
        }
        if (reason == null || reason.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "reason is required");
        }
        String eff = effect == null ? "" : effect.trim().toUpperCase(Locale.ROOT);
        if (!VALID_EFFECTS.contains(eff)) {
            throw new DomainException("VALIDATION_FAILED", "Unsupported maintenance effect");
        }
        Instant now = Instant.now(clock);
        String state = (!now.isBefore(startsAt) && now.isBefore(endsAt)) ? "ACTIVE"
                : (now.isAfter(endsAt) ? "ENDED" : "SCHEDULED");
        MaintenanceWindow window = new MaintenanceWindow(
                UuidV7.generate(),
                tenantId,
                scope == null ? Map.of() : Map.copyOf(scope),
                timezone == null || timezone.isBlank() ? "UTC" : timezone.trim(),
                null,
                startsAt,
                endsAt,
                eff,
                state,
                reason.trim(),
                ticketRef,
                null,
                1L,
                now,
                now,
                actorId
        );
        maintenanceRepo.insert(window);
        return window;
    }

    @Transactional
    public MaintenanceWindow transitionMaintenanceWindow(
            UUID tenantId,
            UUID windowId,
            long expectedVersion,
            String targetState
    ) {
        tenants.requireExists(tenantId);
        MaintenanceWindow existing = maintenanceRepo.findByTenantAndId(tenantId, windowId)
                .orElseThrow(() -> new DomainException("MAINTENANCE_WINDOW_NOT_FOUND", "Maintenance window not found"));
        if (existing.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Maintenance window version mismatch");
        }
        if ("CANCELLED".equals(existing.state()) || "ENDED".equals(existing.state())) {
            throw new DomainException("INVALID_TRANSITION",
                    "Maintenance window in terminal state " + existing.state() + " cannot transition to " + targetState);
        }
        Instant now = Instant.now(clock);
        Instant endedEarlyAt = "ENDED".equals(targetState) ? now : null;
        int rows = maintenanceRepo.updateState(tenantId, windowId, targetState, endedEarlyAt, expectedVersion, now);
        if (rows == 0) {
            throw new DomainException("STALE_VERSION", "Maintenance window updated concurrently");
        }
        return maintenanceRepo.findByTenantAndId(tenantId, windowId).orElseThrow();
    }

    public List<MaintenanceWindow> listMaintenanceWindows(UUID tenantId, String state) {
        tenants.requireExists(tenantId);
        return maintenanceRepo.listByTenant(tenantId, state);
    }

    @Transactional("transactionManager")
    public MaintenanceWindow updateMaintenanceWindow(
            UUID tenantId,
            UUID windowId,
            long expectedVersion,
            Instant startsAt,
            Instant endsAt,
            String effect,
            String reason,
            String ticketRef
    ) {
        tenants.requireExists(tenantId);
        MaintenanceWindow existing = maintenanceRepo.findByTenantAndId(tenantId, windowId)
                .orElseThrow(() -> new DomainException("MAINTENANCE_WINDOW_NOT_FOUND", "Maintenance window not found"));
        if (existing.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Maintenance window version mismatch");
        }
        if ("CANCELLED".equals(existing.state()) || "ENDED".equals(existing.state()) || "EXPIRED".equals(existing.state())) {
            throw new DomainException("INVALID_TRANSITION", "Cannot update maintenance window in state " + existing.state());
        }
        Instant effectiveStart = startsAt != null ? startsAt : existing.startsAt();
        Instant effectiveEnd = endsAt != null ? endsAt : existing.endsAt();
        if (!effectiveEnd.isAfter(effectiveStart)) {
            throw new DomainException("VALIDATION_FAILED", "endsAt must be after startsAt");
        }
        String eff = null;
        if (effect != null && !effect.isBlank()) {
            eff = effect.trim().toUpperCase(Locale.ROOT);
            if (!VALID_EFFECTS.contains(eff)) {
                throw new DomainException("VALIDATION_FAILED", "Unsupported maintenance effect");
            }
        }
        Instant now = Instant.now(clock);
        int rows = maintenanceRepo.updateWindow(
                tenantId, windowId, startsAt, endsAt, eff,
                reason == null || reason.isBlank() ? null : reason.trim(),
                ticketRef, expectedVersion, now);
        if (rows == 0) {
            throw new DomainException("STALE_VERSION", "Maintenance window updated concurrently");
        }
        return maintenanceRepo.findByTenantAndId(tenantId, windowId).orElseThrow();
    }

    private AlertCurrent requireForUpdate(UUID tenantId, UUID alertId, long expectedVersion) {
        AlertCurrent current = alertRepo.findByTenantAndIdForUpdate(tenantId, alertId)
                .orElseThrow(() -> new DomainException("ALERT_NOT_FOUND", "Alert not found"));
        if (current.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Alert version conflict (expected=" + expectedVersion
                    + ", actual=" + current.version() + ")");
        }
        return current;
    }

    private void persistUpdate(AlertCurrent updated, long expectedVersion) {
        int count = alertRepo.updateAlertWithExpectedVersion(updated, expectedVersion);
        if (count == 0) {
            throw new DomainException("STALE_VERSION", "Alert modified concurrently");
        }
    }

    private void appendEvent(
            UUID tenantId,
            UUID alertId,
            String fromState,
            String toState,
            String actorId,
            String reason,
            Instant occurredAt
    ) {
        long seq = eventRepo.nextSeqForAlert(tenantId, alertId);
        eventRepo.append(new AlertLifecycleEvent(
                UuidV7.generate(),
                tenantId,
                alertId,
                seq,
                fromState,
                toState,
                "USER",
                actorId == null ? "system" : actorId,
                reason,
                Map.of(),
                occurredAt
        ));
    }

    public record BulkActionTarget(UUID alertId, long expectedVersion) {
    }

    public record BulkItemResult(String alertId, String result, String errorCode, Long version) {
    }
}
