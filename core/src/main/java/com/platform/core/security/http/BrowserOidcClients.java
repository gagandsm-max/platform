package com.platform.core.security.http;

import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.security.oauth2.client.registration.ClientRegistration.Builder;

/**
 * Confidential authorization-code client. PKCE, state and the fixed redirect URI are mandatory.
 * The caller supplies discovery endpoints; this class does not invent an identity provider.
 */
public final class BrowserOidcClients {

    public static final String REGISTRATION_ID = "platform";
    public static final String REDIRECT_URI = "{baseUrl}/login/oauth2/code/{registrationId}";

    private BrowserOidcClients() {
    }

    public static Builder configure(Builder builder) {
        return builder
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(REDIRECT_URI)
                .scope(OidcScopes.OPENID);
    }

    /**
     * Spring Security 6.3 applies PKCE automatically only for public clients.
     * This resolver forces PKCE for the confidential browser client as well.
     * Nonce remains the resolver's built-in OpenID behaviour.
     */
    public static OAuth2AuthorizationRequestResolver authorizationRequestResolver(
            ClientRegistrationRepository registrations
    ) {
        DefaultOAuth2AuthorizationRequestResolver resolver = new DefaultOAuth2AuthorizationRequestResolver(
                registrations, "/oauth2/authorization");
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        return resolver;
    }

    public static String safePostLoginPath(String configured) {
        if (configured == null) {
            return "/";
        }
        String path = configured.trim();
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("\\") || path.contains("://")
                || path.contains("\r") || path.contains("\n") || path.contains("%")) {
            return "/";
        }
        return path;
    }
}
