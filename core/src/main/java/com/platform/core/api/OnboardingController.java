package com.platform.core.api;

import com.platform.core.api.dto.OnboardingDtos.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.onboarding.OnboardingCandidate;
import com.platform.core.domain.onboarding.OnboardingService;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.authorization.AuthorizationEvaluator;
import com.platform.core.security.authorization.AuthorizationRequest;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.ResourceType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/onboarding/candidates")
public class OnboardingController {
    private final OnboardingService service;
    public OnboardingController(OnboardingService service) {this.service=service;}
    @GetMapping
    public PageResult<CandidateResponse> list(@PathVariable UUID tenantId,@RequestParam(required=false) String state,
            @RequestParam(defaultValue="1") int page,@RequestParam(required=false) Integer limit) {
        var result=service.list(tenantId,state,page,limit);
        return new PageResult<>(result.items().stream().map(OnboardingController::response).toList(),
            result.page(),result.limit(),result.total(),result.hasMore());
    }
    @GetMapping("/{id}")
    public ResponseEntity<CandidateResponse> get(@PathVariable UUID tenantId,@PathVariable UUID id) {
        var candidate=service.get(tenantId,id);
        return ResponseEntity.ok().eTag(Long.toString(candidate.revision())).body(response(candidate));
    }
    @PostMapping("/{id}:decide")
    public DecisionResult decide(@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody DecideRequest request,
            @RequestHeader("Idempotency-Key") String key,@RequestHeader("If-Match") String match) {
        if (request==null || !("\""+request.expectedRevision()+"\"").equals(match))
            throw new DomainException("STALE_VERSION","If-Match must equal the quoted expected revision");
        var principal=PlatformSecurityContext.requirePrincipal();
        if ("REOPEN".equals(request.decision()) && !new AuthorizationEvaluator().authorize(principal,
                new AuthorizationRequest(tenantId,PlatformPermissions.EXCLUSION_REOPEN,ResourceType.TENANT,tenantId)).allowed())
            throw new DomainException("SCOPE_NOT_AUTHORIZED","Administrative exclusion reversal permission is required");
        return service.decide(tenantId,id,request,key,principal.subjectId());
    }
    private static CandidateResponse response(OnboardingCandidate c) {
        return new CandidateResponse(c.candidateId(),c.tenantId(),c.sourceType(),c.sourceRef(),c.entityId(),c.lifecycleState(),
            c.identityConflictState(),c.discoveredName(),c.proposedDisplayName(),c.proposedSiteId(),c.revision(),c.firstSeenAt(),c.lastSeenAt());
    }
}
