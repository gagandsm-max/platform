package com.platform.core.security.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Browser session status and the fixed login start. Neither response carries a token.
 */
@Controller
@ConditionalOnProperty(prefix = "platform.security.browser-session", name = "enabled", havingValue = "true")
final class BrowserSessionController {

    private final BrowserAccessTokenAuthenticator authenticator;
    private final ObjectMapper objectMapper;

    BrowserSessionController(BrowserAccessTokenAuthenticator authenticator, ObjectMapper objectMapper) {
        this.authenticator = authenticator;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/browser/login")
    void login(HttpServletResponse response) throws IOException {
        response.sendRedirect("/oauth2/authorization/" + BrowserOidcClients.REGISTRATION_ID);
    }

    @GetMapping("/browser/session")
    void session(
            HttpServletRequest request,
            HttpServletResponse response,
            CsrfToken csrfToken
    ) throws IOException {
        // Force cookie materialization for SPA logout (token value is not returned in the body).
        if (csrfToken != null) {
            csrfToken.getToken();
        }
        PlatformAuthenticationToken token = authenticator.authenticate(request, response);
        if (token == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            Map<String, Object> anonymous = new LinkedHashMap<>();
            anonymous.put("code", "AUTH_REQUIRED");
            anonymous.put("message", "Authentication required");
            objectMapper.writeValue(response.getOutputStream(), anonymous);
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authenticated", true);
        body.put("subjectId", token.principalContext().subjectId());
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), body);
    }
}
