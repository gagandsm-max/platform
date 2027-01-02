package com.platform.core.controller;

import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.UnauthorizedAccessException;
import com.platform.core.sensorcontrol.enrollment.AgentEnrollmentService;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentException;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentRateLimiter;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Administrator issuance of Agent enrollment authorities, and the enrollment route an Agent host calls.
 * The enrollment route has no client certificate or user token: the single-use authority is the proof.
 */
@RestController
public class AgentEnrollmentController {

    private static final Logger log = LoggerFactory.getLogger(AgentEnrollmentController.class);
    private static final int DEFAULT_TTL_SECONDS = 3600;

    private static final Set<String> FIELDS = Set.of("token", "csrPem", "hostId", "hostName", "osName", "osVersion");

    private final AgentEnrollmentService enrollment;
    private final SensorEnrollmentRateLimiter rateLimiter;
    private final String trustedProxyHost;

    public AgentEnrollmentController(AgentEnrollmentService enrollment, SensorEnrollmentRateLimiter rateLimiter,
                                     @Value("${platform.enrollment.trusted-proxy-host:ui}") String trustedProxyHost) {
        this.enrollment = enrollment;
        this.rateLimiter = rateLimiter;
        this.trustedProxyHost = trustedProxyHost;
    }

    public record IssueRequest(UUID siteId, String renewAgentId, Integer count, Integer ttlSeconds) {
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

    /** HTTPS, the caller's rate and the size limit are checked before the body is read as JSON. */
    @PostMapping(value = "/api/v1/agent/enrollment", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> enroll(HttpServletRequest request) {
        try {
            if (!request.isSecure()) {
                return error(400, "VALIDATION_FAILED", "HTTPS is required");
            }
            rateLimiter.check(source(request));
            JsonNode body = SensorEnrollmentController.readBody(request, FIELDS);
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(enrollment.enroll(
                    text(body, "token"), text(body, "csrPem"), text(body, "hostId"), text(body, "hostName"),
                    text(body, "osName"), text(body, "osVersion")));
        } catch (AgentEnrollmentService.Refused e) {
            log.info("Agent enrollment refused code={}", e.code());
            return error(e.httpStatus(), e.code(), e.getMessage());
        } catch (SensorEnrollmentException e) {
            return error(e.httpStatus(), e.code(), e.getMessage());
        } catch (Exception e) {
            log.warn("Agent enrollment failed");
            return error(500, "INTERNAL_ERROR", "Enrollment failed");
        }
    }

    private static String text(JsonNode body, String field) {
        return SensorEnrollmentController.text(body, field, false);
    }

    /**
     * Who is calling, for the rate limit. Through the UI proxy every caller has the proxy's address, so
     * the address the proxy saw is used, and only when the connection really comes from that proxy.
     */
    String source(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        String forwarded = request.getHeader("X-Real-IP");
        if (forwarded == null || forwarded.isBlank() || forwarded.length() > 45 || trustedProxyHost.isBlank()) {
            return peer;
        }
        try {
            for (InetAddress proxy : InetAddress.getAllByName(trustedProxyHost)) {
                if (proxy.getHostAddress().equals(peer)) {
                    return forwarded;
                }
            }
        } catch (UnknownHostException e) {
            return peer;
        }
        return peer;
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
