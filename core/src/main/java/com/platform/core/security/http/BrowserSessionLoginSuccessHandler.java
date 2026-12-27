package com.platform.core.security.http;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;

import java.io.IOException;

/**
 * After Spring Security validates state, nonce and PKCE, exchange the access token
 * through the existing JWT decoder and directory-backed converter.
 */
final class BrowserSessionLoginSuccessHandler implements AuthenticationSuccessHandler {

    private final OAuth2AuthorizedClientRepository authorizedClientRepository;
    private final JwtDecoder jwtDecoder;
    private final PlatformJwtAuthenticationConverter authenticationConverter;
    private final BrowserAccessTokenAuthenticator authenticator;
    private final SecurityAuditEmitter auditEmitter;
    private final String postLoginPath;

    BrowserSessionLoginSuccessHandler(
            OAuth2AuthorizedClientRepository authorizedClientRepository,
            JwtDecoder jwtDecoder,
            PlatformJwtAuthenticationConverter authenticationConverter,
            BrowserAccessTokenAuthenticator authenticator,
            SecurityAuditEmitter auditEmitter,
            String postLoginPath
    ) {
        this.authorizedClientRepository = authorizedClientRepository;
        this.jwtDecoder = jwtDecoder;
        this.authenticationConverter = authenticationConverter;
        this.authenticator = authenticator;
        this.auditEmitter = auditEmitter;
        this.postLoginPath = BrowserOidcClients.safePostLoginPath(postLoginPath);
    }

    @Override
    public void onAuthenticationSuccess(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication
    ) throws IOException {
        if (!(authentication instanceof OAuth2AuthenticationToken oauth)) {
            fail(request, response);
            return;
        }
        OAuth2AuthorizedClient client = authorizedClientRepository.loadAuthorizedClient(
                oauth.getAuthorizedClientRegistrationId(), authentication, request);
        if (client == null || client.getAccessToken() == null) {
            fail(request, response);
            return;
        }
        try {
            Jwt jwt = jwtDecoder.decode(client.getAccessToken().getTokenValue());
            if (!(authenticationConverter.convert(jwt) instanceof PlatformAuthenticationToken)) {
                fail(request, response);
                return;
            }
        } catch (RuntimeException ex) {
            fail(request, response);
            return;
        }
        request.getSession(true).setAttribute(
                BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME, authentication.getName());
        if (authenticator.authenticate(request, response) == null) {
            fail(request, response);
            return;
        }
        response.sendRedirect(postLoginPath);
    }

    private void fail(HttpServletRequest request, HttpServletResponse response) throws IOException {
        auditEmitter.authenticationFailure("AUTH_REQUIRED");
        authenticator.reject(request, response);
    }
}
