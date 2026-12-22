package com.platform.core.api;

import com.platform.core.api.dto.AlertQueryDtos.AlertCurrentDto;
import com.platform.core.api.dto.AlertQueryDtos.AlertListPage;
import com.platform.core.domain.alert.AlertQueryService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Platform_17 OP-ALERT-LIST / OP-ALERT-GET under the tenant API base.
 * Mutations and incident correlation remain out of scope until BUILD-081/084 writers land.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/alerts")
public class AlertController {

    private final AlertQueryService alerts;

    public AlertController(AlertQueryService alerts) {
        this.alerts = alerts;
    }

    @GetMapping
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
        String lifecycle = lifecycleState != null && !lifecycleState.isBlank() ? lifecycleState : state;
        AlertListPage page = alerts.list(
                tenantId,
                lifecycle,
                severity,
                confidence,
                entity,
                policy,
                assignee,
                overlay,
                cursor,
                limit
        );
        return ResponseEntity.ok()
                .eTag("W/\"" + page.collectionRevision() + "\"")
                .body(page);
    }

    @GetMapping("/{alertId}")
    public ResponseEntity<AlertCurrentDto> get(@PathVariable UUID tenantId, @PathVariable UUID alertId) {
        AlertCurrentDto dto = alerts.get(tenantId, alertId);
        return ResponseEntity.ok()
                .eTag("\"" + dto.version() + "\"")
                .body(dto);
    }
}
