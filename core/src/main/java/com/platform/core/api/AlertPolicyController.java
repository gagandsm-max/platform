package com.platform.core.api;

import com.platform.core.api.dto.AlertPolicyDtos.AlertPolicyCreateRequest;
import com.platform.core.api.dto.AlertPolicyDtos.AlertPolicyEvaluationRequest;
import com.platform.core.api.dto.AlertPolicyDtos.AlertPolicyLifecycleRequest;
import com.platform.core.api.dto.AlertPolicyDtos.AlertPolicySummaryDto;
import com.platform.core.api.dto.AlertPolicyDtos.AlertPolicyVersionCreateRequest;
import com.platform.core.api.dto.AlertPolicyDtos.AlertPolicyVersionDto;
import com.platform.core.api.dto.AlertPolicyDtos.PolicyEvaluationResponseDto;
import com.platform.core.api.dto.AlertPolicyDtos.TenantEvaluationResponseDto;
import com.platform.core.api.dto.AlertPolicyDtos.ValidationResultDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertGenerationService;
import com.platform.core.domain.alert.AlertPolicy;
import com.platform.core.domain.alert.AlertPolicyService;
import com.platform.core.domain.alert.AlertPolicyVersion;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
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
import java.util.UUID;

/**
 * Platform_17 OP-POLICY-* alert policy authoring, immutable versioning, validation,
 * lifecycle promotion, and policy evaluation endpoints.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class AlertPolicyController {

    private final AlertPolicyService policies;
    private final AlertGenerationService evaluator;

    public AlertPolicyController(AlertPolicyService policies, AlertGenerationService evaluator) {
        this.policies = policies;
        this.evaluator = evaluator;
    }

    @PostMapping("/alert-policies")
    public ResponseEntity<AlertPolicySummaryDto> create(
            @PathVariable UUID tenantId,
            @RequestBody AlertPolicyCreateRequest req,
            Authentication auth
    ) {
        String actor = auth == null ? "system" : auth.getName();
        var created = policies.create(tenantId, req.name(), null, req.scope(), req.definition(), actor);
        return ResponseEntity.status(201)
                .eTag("\"" + created.policy().version() + "\"")
                .body(toSummary(created.policy()));
    }

    @GetMapping("/alert-policies")
    public PageResult<AlertPolicySummaryDto> list(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String lifecycle,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer page
    ) {
        int normLimit = PageResult.normalizeLimit(limit);
        int normPage = PageResult.normalizePage(page == null ? 1 : page);
        List<AlertPolicySummaryDto> items = policies.list(tenantId, lifecycle, normLimit, normPage)
                .stream().map(AlertPolicyController::toSummary).toList();
        return new PageResult<>(items, normPage, normLimit, items.size(), items.size() == normLimit);
    }

    @GetMapping("/alert-policies/{policyId}")
    public ResponseEntity<AlertPolicySummaryDto> get(
            @PathVariable UUID tenantId,
            @PathVariable UUID policyId
    ) {
        AlertPolicy policy = policies.get(tenantId, policyId).policy();
        return ResponseEntity.ok().eTag("\"" + policy.version() + "\"").body(toSummary(policy));
    }

    @PostMapping("/alert-policies/{policyId}/versions")
    public ResponseEntity<AlertPolicyVersionDto> createVersion(
            @PathVariable UUID tenantId,
            @PathVariable UUID policyId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AlertPolicyVersionCreateRequest req
    ) {
        long expected = requireExpectedVersion(ifMatch, req.expectedVersion() == 0 ? null : req.expectedVersion());
        AlertPolicyVersion v = policies.createVersion(tenantId, policyId, expected, req.definition());
        return ResponseEntity.status(201).body(toVersionDto(v));
    }

    @GetMapping("/alert-policies/{policyId}/versions")
    public List<AlertPolicyVersionDto> listVersions(@PathVariable UUID tenantId, @PathVariable UUID policyId) {
        return policies.listVersions(tenantId, policyId).stream().map(AlertPolicyController::toVersionDto).toList();
    }

    @GetMapping("/alert-policies/{policyId}/versions/{versionNo}")
    public AlertPolicyVersionDto getVersion(
            @PathVariable UUID tenantId,
            @PathVariable UUID policyId,
            @PathVariable int versionNo
    ) {
        return toVersionDto(policies.getVersion(tenantId, policyId, versionNo));
    }

    @PostMapping("/alert-policies/{policyId}/versions/{versionNo}:validate")
    public ValidationResultDto validateVersion(
            @PathVariable UUID tenantId,
            @PathVariable UUID policyId,
            @PathVariable int versionNo
    ) {
        policies.validateVersion(tenantId, policyId, versionNo);
        return new ValidationResultDto(true, policyId.toString(), versionNo);
    }

    @PostMapping("/alert-policies/{policyId}:advance")
    public ResponseEntity<AlertPolicySummaryDto> advance(
            @PathVariable UUID tenantId,
            @PathVariable UUID policyId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AlertPolicyLifecycleRequest req,
            Authentication auth
    ) {
        long expected = requireExpectedVersion(ifMatch, req.expectedVersion() == 0 ? null : req.expectedVersion());
        String actor = auth == null ? "system" : auth.getName();
        AlertPolicy updated = policies.advanceLifecycle(
                tenantId, policyId, req.versionNo(), req.toState(), req.evidenceRef(), expected, actor);
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(toSummary(updated));
    }

    @PostMapping("/alert-policies/{policyId}:evaluate")
    public PolicyEvaluationResponseDto evaluate(
            @PathVariable UUID tenantId,
            @PathVariable UUID policyId,
            @RequestBody(required = false) AlertPolicyEvaluationRequest req,
            Authentication auth
    ) {
        Instant evaluatedAt = null;
        if (req != null && req.evaluatedAt() != null && !req.evaluatedAt().isBlank()) {
            try {
                evaluatedAt = Instant.parse(req.evaluatedAt().trim());
            } catch (RuntimeException ex) {
                throw new DomainException("VALIDATION_FAILED", "evaluatedAt must be ISO-8601");
            }
        }
        String actor = auth == null ? "system" : auth.getName();
        var res = evaluator.evaluatePolicy(tenantId, policyId, evaluatedAt, null, null, null, actor);
        return toEvalDto(res);
    }

    @PostMapping("/alert-policies:evaluate")
    public TenantEvaluationResponseDto evaluateAllActive(
            @PathVariable UUID tenantId,
            @RequestBody(required = false) AlertPolicyEvaluationRequest req,
            Authentication auth
    ) {
        Instant evaluatedAt = null;
        if (req != null && req.evaluatedAt() != null && !req.evaluatedAt().isBlank()) {
            try {
                evaluatedAt = Instant.parse(req.evaluatedAt().trim());
            } catch (RuntimeException ex) {
                throw new DomainException("VALIDATION_FAILED", "evaluatedAt must be ISO-8601");
            }
        }
        String actor = auth == null ? "system" : auth.getName();
        var res = evaluator.evaluateTenantPolicies(tenantId, evaluatedAt, actor);
        return new TenantEvaluationResponseDto(
                res.tenantId().toString(),
                res.policiesEvaluated(),
                res.alertsCreated(),
                res.alertsUpdated(),
                res.alertsResolved(),
                res.policySummaries().stream().map(AlertPolicyController::toEvalDto).toList()
        );
    }

    private static PolicyEvaluationResponseDto toEvalDto(AlertGenerationService.PolicyEvaluationSummary res) {
        return new PolicyEvaluationResponseDto(
                res.policyId().toString(),
                res.versionNo(),
                res.evaluatedEntities(),
                res.alertsCreated(),
                res.alertsUpdated(),
                res.alertsResolved(),
                res.alerts().stream().map(a -> a.alertId().toString()).toList()
        );
    }

    static long requireExpectedVersion(String ifMatch, Long bodyExpectedVersion) {
        Long headerVersion = null;
        if (ifMatch != null && !ifMatch.isBlank()) {
            String stripped = ifMatch.trim().replace("\"", "");
            if (stripped.startsWith("W/")) {
                stripped = stripped.substring(2).replace("\"", "");
            }
            if ("*".equals(stripped)) {
                throw new DomainException("VALIDATION_FAILED", "If-Match wildcard is not permitted; provide an exact version");
            }
            try {
                headerVersion = Long.parseLong(stripped);
            } catch (NumberFormatException ex) {
                throw new DomainException("VALIDATION_FAILED", "If-Match header must be a positive numeric version");
            }
            if (headerVersion <= 0) {
                throw new DomainException("VALIDATION_FAILED", "If-Match version must be positive");
            }
        }
        if (bodyExpectedVersion != null && bodyExpectedVersion <= 0) {
            throw new DomainException("VALIDATION_FAILED", "expectedVersion must be positive");
        }
        if (headerVersion != null && bodyExpectedVersion != null && !headerVersion.equals(bodyExpectedVersion)) {
            throw new DomainException("VALIDATION_FAILED", "If-Match header disagrees with expectedVersion");
        }
        if (headerVersion != null) {
            return headerVersion;
        }
        if (bodyExpectedVersion != null) {
            return bodyExpectedVersion;
        }
        throw new DomainException("VALIDATION_FAILED", "If-Match header or positive expectedVersion is required");
    }

    static long parseExpectedVersion(String ifMatch, long fallbackVersion) {
        return requireExpectedVersion(ifMatch, fallbackVersion > 0 ? fallbackVersion : null);
    }

    private static AlertPolicySummaryDto toSummary(AlertPolicy p) {
        return new AlertPolicySummaryDto(
                p.policyId().toString(),
                p.tenantId().toString(),
                p.name(),
                p.evidenceClass(),
                p.scope(),
                p.lifecycleState(),
                p.currentVersionNo(),
                p.version(),
                p.createdAt().toString(),
                p.updatedAt().toString()
        );
    }

    private static AlertPolicyVersionDto toVersionDto(AlertPolicyVersion v) {
        return new AlertPolicyVersionDto(
                v.policyId().toString(),
                v.versionNo(),
                v.definition(),
                v.evidenceContractRef(),
                v.stateAtCreation(),
                v.backtestRef(),
                v.shadowRef(),
                v.activatedAt() == null ? null : v.activatedAt().toString(),
                v.activatedBy(),
                v.createdAt().toString()
        );
    }
}
