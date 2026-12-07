package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.SuppressionRule;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.SuppressionRuleRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Suppression rules (DEPENDENCY, DEDUP, FLAP) used during alert policy evaluation.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/suppression-rules")
public class SuppressionRuleController {

    private static final Set<String> VALID_TYPES = Set.of("DEPENDENCY", "DEDUP", "FLAP");

    private final TenantService tenants;
    private final SuppressionRuleRepository repo;

    public SuppressionRuleController(TenantService tenants, SuppressionRuleRepository repo) {
        this.tenants = tenants;
        this.repo = repo;
    }

    @PostMapping
    public ResponseEntity<SuppressionRule> create(
            @PathVariable UUID tenantId,
            @RequestBody SuppressionRuleCreateReq req
    ) {
        tenants.requireExists(tenantId);
        if (req.name() == null || req.name().isBlank() || req.name().trim().length() > 160) {
            throw new DomainException("VALIDATION_FAILED", "name must be 1..160 characters");
        }
        String type = req.type() == null ? "" : req.type().trim().toUpperCase(Locale.ROOT);
        if (!VALID_TYPES.contains(type)) {
            throw new DomainException("VALIDATION_FAILED", "type must be DEPENDENCY, DEDUP, or FLAP");
        }
        Instant now = Instant.now();
        SuppressionRule rule = new SuppressionRule(
                UuidV7.generate(),
                tenantId,
                req.name().trim(),
                type,
                req.scope() == null ? Map.of() : Map.copyOf(req.scope()),
                req.definition() == null ? Map.of() : Map.copyOf(req.definition()),
                req.enabled() == null || req.enabled(),
                1L,
                now,
                now
        );
        repo.insert(rule);
        return ResponseEntity.status(201).eTag("\"" + rule.version() + "\"").body(rule);
    }

    @GetMapping
    public List<SuppressionRule> list(@PathVariable UUID tenantId) {
        tenants.requireExists(tenantId);
        return repo.listByTenant(tenantId);
    }

    @PostMapping("/{ruleId}:enable")
    public ResponseEntity<SuppressionRule> enable(
            @PathVariable UUID tenantId,
            @PathVariable UUID ruleId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch
    ) {
        return toggle(tenantId, ruleId, true, ifMatch);
    }

    @PostMapping("/{ruleId}:disable")
    public ResponseEntity<SuppressionRule> disable(
            @PathVariable UUID tenantId,
            @PathVariable UUID ruleId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch
    ) {
        return toggle(tenantId, ruleId, false, ifMatch);
    }

    private ResponseEntity<SuppressionRule> toggle(UUID tenantId, UUID ruleId, boolean enabled, String ifMatch) {
        tenants.requireExists(tenantId);
        SuppressionRule existing = repo.findByTenantAndId(tenantId, ruleId)
                .orElseThrow(() -> new DomainException("SUPPRESSION_RULE_NOT_FOUND", "Suppression rule not found"));
        long expected = AlertPolicyController.parseExpectedVersion(ifMatch, existing.version());
        int updated = repo.setEnabled(tenantId, ruleId, enabled, expected, Instant.now());
        if (updated == 0) {
            throw new DomainException("STALE_VERSION", "Suppression rule version mismatch");
        }
        SuppressionRule after = repo.findByTenantAndId(tenantId, ruleId).orElseThrow();
        return ResponseEntity.ok().eTag("\"" + after.version() + "\"").body(after);
    }

    public record SuppressionRuleCreateReq(
            String name,
            String type,
            Map<String, Object> scope,
            Map<String, Object> definition,
            Boolean enabled
    ) {
    }
}
