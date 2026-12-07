package com.platform.core.api;

import com.platform.core.api.dto.AlertLifecycleDtos.AlertAckRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.AlertAssignRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.AlertBulkActionRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.AlertLifecycleEventDto;
import com.platform.core.api.dto.AlertLifecycleDtos.AlertMuteRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.AlertNoteRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.AlertReasonRequest;
import com.platform.core.api.dto.AlertQueryDtos.AlertCurrentDto;
import com.platform.core.api.dto.AlertQueryDtos.AlertListPage;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleService;
import com.platform.core.domain.alert.AlertLifecycleService.BulkActionTarget;
import com.platform.core.domain.alert.AlertLifecycleService.BulkItemResult;
import com.platform.core.domain.alert.AlertQueryService;
import com.platform.core.security.authorization.AuthorizationDecision;
import com.platform.core.security.authorization.AuthorizationEvaluator;
import com.platform.core.security.authorization.AuthorizationRequest;
import com.platform.core.security.authorization.Permission;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceType;
import com.platform.core.security.http.PlatformAuthenticationToken;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Platform_17 §15.4 OP-ALERT-* read & lifecycle workflow endpoints under tenant API base.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class AlertController {

    private static final AuthorizationEvaluator AUTHORIZATION_EVALUATOR = new AuthorizationEvaluator();

    private final AlertQueryService alerts;
    private final AlertLifecycleService lifecycle;

    public AlertController(AlertQueryService alerts) {
        this(alerts, null);
    }

    @Autowired
    public AlertController(AlertQueryService alerts, @Nullable AlertLifecycleService lifecycle) {
        this.alerts = alerts;
        this.lifecycle = lifecycle;
    }

    @GetMapping("/alerts")
    public ResponseEntity<AlertListPage> list(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String lifecycleState,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String confidence,
            @RequestParam(required = false) String entity,
            @RequestParam(required = false) String policy,
            @RequestParam(required = false) String assignee,
            @RequestParam(required = false) String overlay,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        String effectiveLifecycle = lifecycleState != null && !lifecycleState.isBlank() ? lifecycleState : state;
        AlertListPage page = alerts.list(
                tenantId, effectiveLifecycle, severity, confidence, entity, policy, assignee, overlay, cursor, limit);
        return ResponseEntity.ok()
                .eTag("W/\"" + page.collectionRevision() + "\"")
                .body(page);
    }

    @GetMapping("/alerts/{alertId}")
    public ResponseEntity<AlertCurrentDto> get(@PathVariable UUID tenantId, @PathVariable UUID alertId) {
        AlertCurrentDto dto = alerts.get(tenantId, alertId);
        return ResponseEntity.ok()
                .eTag("\"" + dto.version() + "\"")
                .body(dto);
    }

    @GetMapping("/alerts/{alertId}/events")
    public List<AlertLifecycleEventDto> events(@PathVariable UUID tenantId, @PathVariable UUID alertId) {
        requireLifecycle();
        return lifecycle.listEvents(tenantId, alertId).stream()
                .map(e -> new AlertLifecycleEventDto(
                        e.eventId().toString(), e.seq(), e.fromState(), e.toState(),
                        e.actorType(), e.actorId(), e.reason(), e.detail(), e.occurredAt().toString()))
                .toList();
    }

    @PostMapping("/alerts/{alertId}:acknowledge")
    public ResponseEntity<AlertCurrentDto> acknowledge(
            @PathVariable UUID tenantId,
            @PathVariable UUID alertId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) AlertAckRequest req,
            Authentication auth
    ) {
        requireLifecycle();
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req == null || req.expectedVersion() == null ? 1L : req.expectedVersion());
        AlertCurrent updated = lifecycle.acknowledge(
                tenantId, alertId, expected, actor(auth), req == null ? null : req.note());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @PostMapping("/alerts/{alertId}:assign")
    public ResponseEntity<AlertCurrentDto> assign(
            @PathVariable UUID tenantId,
            @PathVariable UUID alertId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AlertAssignRequest req,
            Authentication auth
    ) {
        requireLifecycle();
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        AlertCurrent updated = lifecycle.assign(
                tenantId, alertId, expected, actor(auth), req.assigneeRef(), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @PostMapping("/alerts/{alertId}:note")
    public ResponseEntity<AlertCurrentDto> note(
            @PathVariable UUID tenantId,
            @PathVariable UUID alertId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AlertNoteRequest req,
            Authentication auth
    ) {
        requireLifecycle();
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        AlertCurrent updated = lifecycle.note(tenantId, alertId, expected, actor(auth), req.note());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @PostMapping("/alerts/{alertId}:resolve")
    public ResponseEntity<AlertCurrentDto> resolve(
            @PathVariable UUID tenantId,
            @PathVariable UUID alertId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AlertReasonRequest req,
            Authentication auth
    ) {
        requireLifecycle();
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        AlertCurrent updated = lifecycle.resolve(tenantId, alertId, expected, actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @PostMapping("/alerts/{alertId}:close")
    public ResponseEntity<AlertCurrentDto> close(
            @PathVariable UUID tenantId,
            @PathVariable UUID alertId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AlertReasonRequest req,
            Authentication auth
    ) {
        requireLifecycle();
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        AlertCurrent updated = lifecycle.close(tenantId, alertId, expected, actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @PostMapping("/alerts/{alertId}:mute")
    public ResponseEntity<AlertCurrentDto> mute(
            @PathVariable UUID tenantId,
            @PathVariable UUID alertId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AlertMuteRequest req,
            Authentication auth
    ) {
        requireLifecycle();
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        Instant until;
        try {
            until = Instant.parse(req.until().trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", "until must be an ISO-8601 timestamp");
        }
        AlertCurrent updated = lifecycle.muteAlert(tenantId, alertId, expected, actor(auth), until, req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @DeleteMapping("/alerts/{alertId}/mute")
    public ResponseEntity<AlertCurrentDto> unmute(
            @PathVariable UUID tenantId,
            @PathVariable UUID alertId,
            @RequestParam(required = false) String reason,
            Authentication auth
    ) {
        requireLifecycle();
        AlertCurrent updated = lifecycle.unmuteAlert(tenantId, alertId, actor(auth), reason);
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @PostMapping("/alerts:bulk-action")
    public ResponseEntity<List<BulkItemResult>> bulkAction(
            @PathVariable UUID tenantId,
            @RequestBody AlertBulkActionRequest req,
            Authentication auth
    ) {
        requireLifecycle();
        Permission required = requiredPermissionForBulkAction(req.action());
        if (!(auth instanceof PlatformAuthenticationToken token)) {
            throw new DomainException("SCOPE_NOT_AUTHORIZED",
                    "Authenticated Platform principal required for bulk action " + req.action());
        }
        PrincipalContext principal = token.principalContext();
        AuthorizationDecision decision = AUTHORIZATION_EVALUATOR.authorize(
                principal, new AuthorizationRequest(tenantId, required, ResourceType.TENANT, tenantId));
        if (!decision.allowed()) {
            throw new DomainException("SCOPE_NOT_AUTHORIZED",
                    "Missing permission " + required.value() + " for bulk action " + req.action());
        }
        List<BulkActionTarget> targets = req.items() == null ? List.of() : req.items().stream()
                .map(i -> new BulkActionTarget(i.alertId(), i.expectedVersion()))
                .toList();
        return ResponseEntity.accepted()
                .body(lifecycle.bulkAction(tenantId, targets, req.action(), req.assigneeRef(), req.reason(), actor(auth)));
    }

    static Permission requiredPermissionForBulkAction(String action) {
        String norm = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "ACKNOWLEDGE" -> PlatformPermissions.ALERTS_ACK;
            case "ASSIGN" -> PlatformPermissions.ALERTS_ASSIGN;
            case "NOTE" -> PlatformPermissions.ALERTS_NOTE;
            case "RESOLVE", "CLOSE" -> PlatformPermissions.ALERTS_CLOSE;
            case "MUTE", "UNMUTE" -> PlatformPermissions.ALERTS_MUTE;
            default -> throw new DomainException("VALIDATION_FAILED", "Unsupported bulk action: " + action);
        };
    }

    private void requireLifecycle() {
        if (lifecycle == null) {
            throw new DomainException("ALERT_STORE_UNAVAILABLE", "Alert lifecycle service is not configured");
        }
    }

    private static String actor(Authentication auth) {
        return auth == null ? "system" : auth.getName();
    }

    private static AlertCurrentDto toDto(AlertCurrent alert) {
        return new AlertCurrentDto(
                alert.alertId().toString(),
                alert.alertKey(),
                alert.entityId().toString(),
                alert.policyId().toString(),
                alert.policyVersionNo(),
                alert.semanticState(),
                alert.severity(),
                alert.confidence(),
                alert.lifecycleState(),
                alert.assigneeRef(),
                alert.overlayFlags() == null ? List.of() : List.copyOf(alert.overlayFlags()),
                alert.occurrenceCount(),
                alert.firstFiredAt() == null ? null : alert.firstFiredAt().toString(),
                alert.lastEvaluatedAt() == null ? null : alert.lastEvaluatedAt().toString(),
                alert.evidenceRef(),
                alert.incidentId() == null ? null : alert.incidentId().toString(),
                AlertQueryService.SOURCE_KIND_ALERT_CURRENT,
                alert.version()
        );
    }
}
