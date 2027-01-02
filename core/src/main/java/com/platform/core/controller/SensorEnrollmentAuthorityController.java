package com.platform.core.controller;

import com.platform.core.domain.DomainException;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.UnauthorizedAccessException;
import com.platform.core.sensorcontrol.IssuedSensorEnrollmentAuthority;
import com.platform.core.sensorcontrol.SensorEnrollmentAuthorityService;
import com.platform.core.sensorcontrol.SensorRole;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated tenant-scoped issuance of single-use Sensor enrollment bootstrap authorities.
 * Protected by OIDC bearer JWT + tenant.update authorization on Core's main API connector;
 * blocked on the remote Sensor connector. Never logs the returned plaintext token.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/sensor-enrollment-authorities")
public class SensorEnrollmentAuthorityController {

    private static final String DEFAULT_DEPLOYMENT_ID = "default";
    private static final int DEFAULT_TTL_SECONDS = 3600;

    private final SensorEnrollmentAuthorityService authorities;

    public SensorEnrollmentAuthorityController(SensorEnrollmentAuthorityService authorities) {
        this.authorities = Objects.requireNonNull(authorities, "authorities");
    }

    public record IssueAuthorityRequest(
            String role,
            String deploymentId,
            UUID siteId,
            Integer ttlSeconds
    ) {
    }

    public record IssueAuthorityResponse(
            UUID authorityId,
            String token,
            UUID tenantId,
            String deploymentId,
            UUID siteId,
            String role,
            Instant issuedAt,
            Instant expiresAt
    ) {
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<IssueAuthorityResponse> issue(
            @PathVariable UUID tenantId,
            @RequestBody IssueAuthorityRequest body
    ) {
        UUID actor = requireActor();
        if (body == null) {
            throw new DomainException("VALIDATION_FAILED", "Request body is required");
        }
        SensorRole role = parseRole(body.role());
        String deploymentId = body.deploymentId() == null || body.deploymentId().isBlank()
                ? DEFAULT_DEPLOYMENT_ID
                : body.deploymentId().trim();
        int ttlSeconds = body.ttlSeconds() == null ? DEFAULT_TTL_SECONDS : body.ttlSeconds();
        if (ttlSeconds <= 0) {
            throw new DomainException("VALIDATION_FAILED", "ttlSeconds must be positive");
        }
        IssuedSensorEnrollmentAuthority issued = authorities.issueForUser(
                actor,
                tenantId,
                deploymentId,
                body.siteId(),
                role,
                Duration.ofSeconds(ttlSeconds)
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(new IssueAuthorityResponse(
                issued.authorityId(),
                issued.plaintextToken(),
                issued.tenantId(),
                issued.deploymentId(),
                issued.siteId(),
                issued.role() != null ? issued.role().name() : null,
                issued.issuedAt(),
                issued.expiresAt()
        ));
    }

    /** No authority is issued unless the audit log can name who asked for it. */
    private static UUID requireActor() {
        String subjectId = PlatformSecurityContext.requirePrincipal().subjectId();
        try {
            return UUID.fromString(subjectId);
        } catch (RuntimeException ex) {
            throw new UnauthorizedAccessException("AUTH_REQUIRED", "Authentication required");
        }
    }

    private static SensorRole parseRole(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "role is required (NETWORK or INFRASTRUCTURE)");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("NETWORK".equals(normalized)) {
            return SensorRole.NETWORK;
        }
        if ("INFRASTRUCTURE".equals(normalized)) {
            return SensorRole.INFRASTRUCTURE;
        }
        throw new DomainException("VALIDATION_FAILED", "role must be NETWORK or INFRASTRUCTURE");
    }
}
