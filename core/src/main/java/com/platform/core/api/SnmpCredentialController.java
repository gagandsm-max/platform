package com.platform.core.api;

import com.platform.core.domain.polling.SnmpCredentialProfileService;
import com.platform.core.domain.polling.SnmpCredentialProfileService.SnmpCredentialMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Tenant-authorized write-only SNMP credential profile API. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/snmp-credentials")
public class SnmpCredentialController {

    private final SnmpCredentialProfileService credentials;

    public SnmpCredentialController(SnmpCredentialProfileService credentials) {
        this.credentials = credentials;
    }

    public record CreateSnmpCredentialRequest(
            String displayName,
            String profileType,
            String authKind,
            String username,
            String authProtocol,
            String privProtocol,
            String secret,
            String privSecret
    ) {
        @Override
        public String toString() {
            return "CreateSnmpCredentialRequest{displayName='" + displayName
                    + "', profileType='" + profileType
                    + "', authKind='" + authKind
                    + "', secret=[REDACTED], privSecret=[REDACTED]}";
        }
    }

    @GetMapping
    public ResponseEntity<List<SnmpCredentialMetadata>> list(@PathVariable UUID tenantId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(credentials.list(tenantId));
    }

    @PostMapping
    public ResponseEntity<SnmpCredentialMetadata> create(
            @PathVariable UUID tenantId,
            @RequestBody CreateSnmpCredentialRequest request
    ) {
        SnmpCredentialMetadata created = credentials.create(
                tenantId,
                request.displayName(),
                request.profileType(),
                request.authKind(),
                request.username(),
                request.authProtocol(),
                request.privProtocol(),
                request.secret(),
                request.privSecret());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @DeleteMapping("/{profileId}")
    public ResponseEntity<Void> delete(@PathVariable UUID tenantId, @PathVariable UUID profileId) {
        credentials.delete(tenantId, profileId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
