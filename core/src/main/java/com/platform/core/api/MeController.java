package com.platform.core.api;

import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.http.PlatformSecurityContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Authenticated self-read. Returns subject and explicit tenant scopes only—
 * never tokens, credentials, role names, or permission-grant detail.
 */
@RestController
@RequestMapping("/api/v1")
public class MeController {

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me() {
        PrincipalContext principal = PlatformSecurityContext.requirePrincipal();
        List<String> tenantScopes = principal.tenantScopes().stream()
                .sorted(Comparator.comparing(UUID::toString))
                .map(UUID::toString)
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authenticated", true);
        body.put("subjectId", principal.subjectId());
        body.put("tenantScopes", tenantScopes);
        return ResponseEntity.ok(body);
    }
}
