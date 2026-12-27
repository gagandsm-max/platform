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
    private final com.platform.core.domain.onboarding.ProvisioningPreflightService provisioning;
    private final com.platform.core.domain.credential.CredentialProfileService credentials;
    public OnboardingController(OnboardingService service) {this(service,null,null);}
    @org.springframework.beans.factory.annotation.Autowired
    public OnboardingController(OnboardingService service,com.platform.core.domain.onboarding.ProvisioningPreflightService provisioning,com.platform.core.domain.credential.CredentialProfileService credentials){this.service=service;this.provisioning=provisioning;this.credentials=credentials;}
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
    @PostMapping("/{id}:activate")
    public com.platform.core.domain.onboarding.ProvisioningPreflightService.Result activate(@PathVariable UUID tenantId,@PathVariable UUID id,
            @RequestBody com.platform.core.domain.onboarding.ProvisioningPreflightService.Request input,
            @RequestHeader("Idempotency-Key") String key,@RequestHeader("If-Match") String match) {
        if(input==null||!("\""+input.expectedRevision()+"\"").equals(match))throw new DomainException("STALE_VERSION","If-Match must equal expected revision");
        var principal=PlatformSecurityContext.requirePrincipal();
        if(!new AuthorizationEvaluator().authorize(principal,new AuthorizationRequest(tenantId,PlatformPermissions.ONBOARDING_REVIEW,ResourceType.TENANT,tenantId)).allowed())
            throw new DomainException("SCOPE_NOT_AUTHORIZED","Onboarding review permission is required");
        if(!new AuthorizationEvaluator().authorize(principal,new AuthorizationRequest(tenantId,PlatformPermissions.PROFILE_ASSIGN,ResourceType.TENANT,tenantId)).allowed())
            throw new DomainException("SCOPE_NOT_AUTHORIZED","Monitoring profile assignment permission is required");
        if(provisioning==null)throw new DomainException("PROVISIONING_AUTHORITY_UNAVAILABLE","Provisioning service unavailable");
        if(input.selection()!=null&&input.selection().credentialProfileRef()!=null) {
            if(credentials==null)throw new DomainException("CREDENTIAL_ACCESS_DENIED","Credential authority unavailable");
            credentials.authorizeReferenceForUse(principal,tenantId,input.selection().credentialProfileRef());
        }
        return provisioning.activate(tenantId,id,input,key,principal.subjectId());
    }
    private static CandidateResponse response(OnboardingCandidate c) {
        return new CandidateResponse(c.candidateId(),c.tenantId(),c.sourceType(),c.sourceRef(),c.entityId(),c.lifecycleState(),
            c.identityConflictState(),c.discoveredName(),c.proposedDisplayName(),c.proposedSiteId(),c.revision(),c.firstSeenAt(),c.lastSeenAt(),c.discoveryCandidateId(),c.targetAddress(),c.dedupeKey());
    }
}
