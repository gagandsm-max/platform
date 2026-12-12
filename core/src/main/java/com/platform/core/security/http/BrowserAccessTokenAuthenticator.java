package com.platform.core.security.http;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.AbstractOAuth2Token;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

import java.io.IOException;

/**
 * Revalidates the server-side access token and rebuilds Platform authority from the directory.
 * The token value is not written to the response or the log.
 */
final class BrowserAccessTokenAuthenticator {

    static final String OAUTH_PRINCIPAL_NAME = "platform.browser.oauth-principal-name";

    private final OAuth2AuthorizedClientManager authorizedClientManager;
    private final JwtDecoder jwtDecoder;
    private final PlatformJwtAuthenticationConverter authenticationConverter;
    private final SecurityErrorResponseWriter errorWriter;
    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    BrowserAccessTokenAuthenticator(
            OAuth2AuthorizedClientManager authorizedClientManager,
            JwtDecoder jwtDecoder,
            PlatformJwtAuthenticationConverter authenticationConverter,
            SecurityErrorResponseWriter errorWriter
    ) {
        this.authorizedClientManager = authorizedClientManager;
        this.jwtDecoder = jwtDecoder;
        this.authenticationConverter = authenticationConverter;
        this.errorWriter = errorWriter;
    }

    PlatformAuthenticationToken authenticate(HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object storedName = session.getAttribute(OAUTH_PRINCIPAL_NAME);
        if (!(storedName instanceof String oauthName) || oauthName.isBlank()) {
            return null;
        }
        Authentication lookup = new UsernamePasswordAuthenticationToken(oauthName, "");
        OAuth2AuthorizeRequest authorize = OAuth2AuthorizeRequest.withClientRegistrationId(BrowserOidcClients.REGISTRATION_ID)
                .principal(lookup)
                .attribute(HttpServletRequest.class.getName(), request)
                .attribute(HttpServletResponse.class.getName(), response)
                .build();
        OAuth2AuthorizedClient client;
        try {
            client = authorizedClientManager.authorize(authorize);
        } catch (RuntimeException ex) {
            return null;
        }
        if (client == null || client.getAccessToken() == null) {
            return null;
        }
        AbstractOAuth2Token accessToken = client.getAccessToken();
        try {
            Jwt jwt = jwtDecoder.decode(accessToken.getTokenValue());
            if (!(authenticationConverter.convert(jwt) instanceof PlatformAuthenticationToken platform)) {
                return null;
            }
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(platform);
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, request, response);
            return platform;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        errorWriter.writeUnauthorized(request, response, "AUTH_REQUIRED");
    }
}
