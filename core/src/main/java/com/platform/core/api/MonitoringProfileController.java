package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.provisioningprofile.MonitoringProfileService;
import com.platform.core.security.http.PlatformSecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/monitoring-profiles/{profileId}/versions")
public class MonitoringProfileController {
    public record Publish(MonitoringProfileService.ProfileDefinition definition,String reason) {}
    private final MonitoringProfileService profiles;
    public MonitoringProfileController(MonitoringProfileService profiles){this.profiles=profiles;}
    @GetMapping("/{version}") @Transactional("transactionManager")
    public ResponseEntity<MonitoringProfileService.ProfileSnapshot> get(@PathVariable UUID tenantId,@PathVariable UUID profileId,@PathVariable long version){
        var profile=profiles.lockedProfile(tenantId,profileId,version);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(profile.digest()).body(profile);
    }
    @PutMapping("/{version}") @Transactional("transactionManager")
    public ResponseEntity<MonitoringProfileService.ProfileSnapshot> publish(@PathVariable UUID tenantId,@PathVariable UUID profileId,
            @PathVariable long version,@RequestBody Publish input,@RequestHeader("If-None-Match") String immutable){
        if(!"*".equals(immutable)||input==null)throw new DomainException("VALIDATION_FAILED","Immutable version publication requires If-None-Match star and a definition");
        var profile=profiles.publish(tenantId,profileId,version,input.definition(),PlatformSecurityContext.requirePrincipal().subjectId(),input.reason());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(profile.digest()).body(profile);
    }
}
