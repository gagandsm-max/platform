package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.onboarding.AsyncBulkOnboardingService;
import com.platform.core.domain.onboarding.AsyncBulkOnboardingService.*;
import com.platform.core.security.http.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class AsyncBulkOnboardingController {
    private final AsyncBulkOnboardingService service;
    public AsyncBulkOnboardingController(AsyncBulkOnboardingService service){this.service=service;}
    @PostMapping("/onboarding/candidates:bulk-decide")
    public ResponseEntity<Status> submit(@PathVariable UUID tenantId,@RequestBody Request input,@RequestHeader("Idempotency-Key") String key){
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(!(auth instanceof PlatformAuthenticationToken token))throw new DomainException("SCOPE_NOT_AUTHORIZED","Resolved Platform authentication is required");
        Status result=service.submit(tenantId,input,key,token);
        return ResponseEntity.accepted().location(URI.create(result.statusUrl())).eTag(Long.toString(result.revision())).body(result);
    }
    @GetMapping({"/operations/{operationId}","/onboarding/bulk-decisions/{operationId}"})
    public ResponseEntity<Status> get(@PathVariable UUID tenantId,@PathVariable UUID operationId){
        Status result=service.get(tenantId,operationId,PlatformSecurityContext.requirePrincipal());
        return ResponseEntity.ok().eTag(Long.toString(result.revision())).body(result);
    }
    @PostMapping({"/operations/{operationId}:cancel","/onboarding/bulk-decisions/{operationId}:cancel"})
    public ResponseEntity<Status> cancel(@PathVariable UUID tenantId,@PathVariable UUID operationId,@RequestBody Cancel input,
        @RequestHeader("Idempotency-Key") String key,@RequestHeader("If-Match") String match){
        if(match==null||!match.matches("\"[1-9][0-9]{0,17}\""))throw new DomainException("STALE_VERSION","Quoted revision required");
        long revision=Long.parseLong(match.substring(1,match.length()-1));
        Status result=service.cancel(tenantId,operationId,revision,key,input,PlatformSecurityContext.requirePrincipal());
        return ResponseEntity.accepted().eTag(Long.toString(result.revision())).body(result);
    }
}
