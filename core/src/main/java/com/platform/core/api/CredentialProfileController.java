package com.platform.core.api;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.*;
import com.platform.core.security.http.PlatformSecurityContext;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/credential-profiles")
public class CredentialProfileController {
    private final CredentialProfileService service;
    public CredentialProfileController(CredentialProfileService service){this.service=service;}
    @GetMapping public ResponseEntity<List<CredentialProfile>> list(@PathVariable UUID tenantId,
            @RequestParam(defaultValue="50") int limit,@RequestParam(defaultValue="0") int offset) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(PlatformSecurityContext.requirePrincipal(),tenantId,limit,offset));
    }
    @GetMapping("/{profileId}") public ResponseEntity<CredentialProfile> get(@PathVariable UUID tenantId,@PathVariable UUID profileId) {
        return response(service.get(PlatformSecurityContext.requirePrincipal(),tenantId,profileId));
    }
    @PostMapping public ResponseEntity<CredentialProfile> create(@PathVariable UUID tenantId,@RequestBody CredentialProfileService.Write input) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(service.create(PlatformSecurityContext.requirePrincipal(),tenantId,input));
    }
    @PostMapping("/{profileId}:rotate") public ResponseEntity<CredentialProfile> rotate(@PathVariable UUID tenantId,@PathVariable UUID profileId,
            @RequestHeader("If-Match") String revision,@RequestBody CredentialProfileService.Write input) {
        return response(service.rotate(PlatformSecurityContext.requirePrincipal(),tenantId,profileId,revision(revision),input));
    }
    @PostMapping("/{profileId}:revoke") public ResponseEntity<CredentialProfile> revoke(@PathVariable UUID tenantId,@PathVariable UUID profileId,@RequestHeader("If-Match") String revision) {
        return response(service.revoke(PlatformSecurityContext.requirePrincipal(),tenantId,profileId,revision(revision)));
    }
    private static ResponseEntity<CredentialProfile> response(CredentialProfile p){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(Long.toString(p.revision())).body(p);}
    static long revision(String value){
        if(value==null||!value.matches("\"[1-9][0-9]{0,17}\"")) throw new DomainException("VALIDATION_FAILED","If-Match must contain a quoted positive revision");
        return Long.parseLong(value.substring(1,value.length()-1));
    }
}
