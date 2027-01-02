package com.platform.core.controller;

import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.UnauthorizedAccessException;
import com.platform.core.sensorcontrol.enrollment.AgentEnrollmentService;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentException;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Administrator issuance of Agent enrollment authorities, and the enrollment route an Agent host calls.
 * The enrollment route has no client certificate or user token: the single-use authority is the proof.
 */
@RestController
public class AgentEnrollmentController {

    private static final Logger log = LoggerFactory.getLogger(AgentEnrollmentController.class);
    private static final int DEFAULT_TTL_SECONDS = 3600;

    private final AgentEnrollmentService enrollment;
    private final SensorEnrollmentRateLimiter rateLimiter;

    public AgentEnrollmentController(AgentEnrollmentService enrollment, SensorEnrollmentRateLimiter rateLimiter) {
        this.enrollment = enrollment;
        this.rateLimiter = rateLimiter;
    }

    public record IssueRequest(UUID siteId, String renewAgentId, Integer count, Integer ttlSeconds) {
    }

    public record EnrollRequest(String token, String csrPem, String hostId, String hostName, String osName, String osVersion) {
    }

    @PostMapping("/api/v1/tenants/{tenantId}/agent-enrollment-authorities")
    public ResponseEntity<Object> issue(@PathVariable UUID tenantId,
                                        @RequestBody(required = false) IssueRequest body) {
        UUID actor = requireActor();
        IssueRequest request = body == null ? new IssueRequest(null, null, null, null) : body;
        try {
            List<AgentEnrollmentService.IssuedAuthority> issued = enrollment.issue(
                    actor, tenantId, request.siteId(), request.renewAgentId(),
                    request.count() == null ? 1 : request.count(),
                    Duration.ofSeconds(request.ttlSeconds() == null ? DEFAULT_TTL_SECONDS : request.ttlSeconds()));
            return ResponseEntity.status(HttpStatus.CREATED)
                    .header("Cache-Control", "no-store")
                    .body(Map.of("authorities", issued));
        } catch (AgentEnrollmentService.Refused e) {
            return error(e.httpStatus(), e.code(), e.getMessage());
        }
    }

    @PostMapping("/api/v1/agent/enrollment")
    public ResponseEntity<Object> enroll(HttpServletRequest request, @RequestBody EnrollRequest body) {
        try {
            if (!request.isSecure()) {
                return error(400, "VALIDATION_FAILED", "HTTPS is required");
            }
            rateLimiter.check(request.getRemoteAddr());
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(enrollment.enroll(
                    body.token(), body.csrPem(), body.hostId(), body.hostName(), body.osName(), body.osVersion()));
        } catch (AgentEnrollmentService.Refused e) {
            log.info("Agent enrollment refused code={}", e.code());
            return error(e.httpStatus(), e.code(), e.getMessage());
        } catch (SensorEnrollmentException e) {
            return error(e.httpStatus(), e.code(), e.getMessage());
        }
    }

    private static UUID requireActor() {
        try {
            return UUID.fromString(PlatformSecurityContext.requirePrincipal().subjectId());
        } catch (IllegalArgumentException e) {
            throw new UnauthorizedAccessException("AUTH_REQUIRED", "Authentication required");
        }
    }

    private static ResponseEntity<Object> error(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ERROR");
        body.put("code", code);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
