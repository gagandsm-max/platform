package com.platform.core.api;

import com.platform.core.api.dto.AlertLifecycleDtos.MaintenanceCreateRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.MaintenancePreviewRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.MaintenancePreviewResponse;
import com.platform.core.api.dto.AlertLifecycleDtos.MaintenanceUpdateRequest;
import com.platform.core.api.dto.AlertLifecycleDtos.MaintenanceWindowDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertLifecycleService;
import com.platform.core.domain.alert.MaintenanceWindow;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.persistence.MembershipRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Platform_17 §15.4 OP-MNT-* maintenance window endpoints.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class MaintenanceWindowController {

    private final AlertLifecycleService lifecycle;
    private final EntityService entities;
    private final MembershipRepository memberships;

    public MaintenanceWindowController(AlertLifecycleService lifecycle) {
        this(lifecycle, null, null);
    }

    @Autowired
    public MaintenanceWindowController(
            AlertLifecycleService lifecycle,
            @Nullable EntityService entities,
            @Nullable MembershipRepository memberships
    ) {
        this.lifecycle = lifecycle;
        this.entities = entities;
        this.memberships = memberships;
    }

    @PostMapping("/maintenance-windows")
    public ResponseEntity<MaintenanceWindowDto> create(
            @PathVariable UUID tenantId,
            @RequestBody MaintenanceCreateRequest req,
            Authentication auth
    ) {
        Instant startsAt;
        Instant endsAt;
        try {
            startsAt = Instant.parse(req.startsAt().trim());
            endsAt = Instant.parse(req.endsAt().trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", "startsAt and endsAt must be ISO-8601 timestamps");
        }
        String actor = auth == null ? "system" : auth.getName();
        MaintenanceWindow w = lifecycle.createMaintenanceWindow(
                tenantId, req.scope(), req.timezone(), startsAt, endsAt,
                req.effect(), req.reason(), req.ticketRef(), actor);
        return ResponseEntity.status(201).eTag("\"" + w.version() + "\"").body(toDto(w));
    }

    @GetMapping("/maintenance-windows")
    public List<MaintenanceWindowDto> list(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String state
    ) {
        return lifecycle.listMaintenanceWindows(tenantId, state).stream()
                .map(MaintenanceWindowController::toDto).toList();
    }

    @PostMapping("/maintenance-windows/{windowId}:cancel")
    public MaintenanceWindowDto cancel(
            @PathVariable UUID tenantId,
            @PathVariable UUID windowId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch
    ) {
        long expected = AlertPolicyController.parseExpectedVersion(ifMatch, 1L);
        return toDto(lifecycle.transitionMaintenanceWindow(tenantId, windowId, expected, "CANCELLED"));
    }

    @PostMapping("/maintenance-windows/{windowId}:end-early")
    public MaintenanceWindowDto endEarly(
            @PathVariable UUID tenantId,
            @PathVariable UUID windowId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch
    ) {
        long expected = AlertPolicyController.parseExpectedVersion(ifMatch, 1L);
        return toDto(lifecycle.transitionMaintenanceWindow(tenantId, windowId, expected, "ENDED"));
    }

    @PatchMapping("/maintenance-windows/{windowId}")
    public ResponseEntity<MaintenanceWindowDto> update(
            @PathVariable UUID tenantId,
            @PathVariable UUID windowId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody MaintenanceUpdateRequest req
    ) {
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        Instant startsAt = req.startsAt() == null || req.startsAt().isBlank() ? null : parseTs(req.startsAt());
        Instant endsAt = req.endsAt() == null || req.endsAt().isBlank() ? null : parseTs(req.endsAt());
        MaintenanceWindow updated = lifecycle.updateMaintenanceWindow(
                tenantId, windowId, expected, startsAt, endsAt, req.effect(), req.reason(), req.ticketRef());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toDto(updated));
    }

    @PostMapping("/maintenance-windows:preview")
    public MaintenancePreviewResponse preview(
            @PathVariable UUID tenantId,
            @RequestBody(required = false) MaintenancePreviewRequest req
    ) {
        lifecycle.listMaintenanceWindows(tenantId, null);
        if (entities == null) {
            return new MaintenancePreviewResponse(0);
        }
        var all = entities.list(tenantId, 1, PageResult.MAX_LIMIT).items();
        if (req == null || req.scope() == null || req.scope().isEmpty()) {
            return new MaintenancePreviewResponse(all.size());
        }
        Object kindObj = req.scope().get("scopeKind");
        Object idObj = req.scope().get("scopeId");
        String kind = kindObj == null ? "TENANT" : kindObj.toString().trim().toUpperCase(java.util.Locale.ROOT);
        int count = 0;
        if ("TENANT".equals(kind)) {
            count = all.size();
        } else if ("ENTITY".equals(kind) && idObj != null) {
            String target = idObj.toString().trim();
            count = (int) all.stream().filter(e -> e.entityId().toString().equals(target)).count();
        } else if ("SITE".equals(kind) && idObj != null) {
            String target = idObj.toString().trim();
            count = (int) all.stream().filter(e -> e.siteId() != null && e.siteId().toString().equals(target)).count();
        } else if ("GROUP".equals(kind) && idObj != null && memberships != null) {
            var memberIds = memberships.listEntityIdsInGroup(tenantId, UUID.fromString(idObj.toString().trim()));
            count = (int) all.stream().map(Entity::entityId).filter(memberIds::contains).count();
        }
        return new MaintenancePreviewResponse(count);
    }

    private static Instant parseTs(String raw) {
        try {
            return Instant.parse(raw.trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", "Timestamp must be ISO-8601");
        }
    }

    private static MaintenanceWindowDto toDto(MaintenanceWindow w) {
        return new MaintenanceWindowDto(
                w.windowId().toString(),
                w.tenantId().toString(),
                w.scope(),
                w.timezone(),
                w.startsAt().toString(),
                w.endsAt().toString(),
                w.effect(),
                w.state(),
                w.reason(),
                w.ticketRef(),
                w.version()
        );
    }
}
