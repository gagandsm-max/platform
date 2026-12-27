package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.*;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.PlatformSecurityContext;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class LicenceController {
    public record Load(String artifact) {}
    public record Reconcile(UUID entityId,String reason) {}
    private final LicenceLifecycleService lifecycle;
    public LicenceController(LicenceLifecycleService lifecycle){this.lifecycle=lifecycle;}
    @GetMapping("/licence") public ResponseEntity<EntitlementAdmissionService.LicenceView> get(@PathVariable UUID tenantId){
        require(tenantId,PlatformPermissions.LICENCE_READ);return response(lifecycle.get(tenantId));
    }
    @PostMapping("/licence") public ResponseEntity<EntitlementAdmissionService.LicenceView> load(@PathVariable UUID tenantId,
            @RequestBody Load input,@RequestHeader("If-Match") String match){
        require(tenantId,PlatformPermissions.LICENCE_MANAGE);
        if(input==null)throw new DomainException("VALIDATION_FAILED","Signed artifact required");
        return response(lifecycle.load(tenantId,input.artifact(),version(match),PlatformSecurityContext.requirePrincipal().subjectId()));
    }
    @PostMapping("/licence:reconcile") public ResponseEntity<EntitlementAdmissionService.LicenceView> reconcile(@PathVariable UUID tenantId,
            @RequestBody Reconcile input,@RequestHeader("If-Match") String match,@RequestHeader("Idempotency-Key") String key){
        require(tenantId,PlatformPermissions.LICENCE_MANAGE);require(tenantId,PlatformPermissions.PROFILE_ASSIGN);
        if(input==null)throw new DomainException("VALIDATION_FAILED","Explicit existing assignment identity required");
        return response(lifecycle.reconcile(tenantId,input.entityId(),version(match),key,PlatformSecurityContext.requirePrincipal().subjectId(),input.reason()));
    }
    private static String version(String match){
        if(match==null||!match.matches("\"[0-9a-f]{64}\""))throw new DomainException("STALE_VERSION","Exact quoted licence version required");
        return match.substring(1,match.length()-1);
    }
    private static void require(UUID tenant,Permission permission){
        if(!new AuthorizationEvaluator().authorize(PlatformSecurityContext.requirePrincipal(),new AuthorizationRequest(tenant,permission,ResourceType.TENANT,tenant)).allowed())
            throw new DomainException("SCOPE_NOT_AUTHORIZED","Licence operation not authorized");
    }
    private static ResponseEntity<EntitlementAdmissionService.LicenceView> response(EntitlementAdmissionService.LicenceView value){
        return ResponseEntity.ok().eTag(value.version()).cacheControl(CacheControl.noStore()).body(value);
    }
}
