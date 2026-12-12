package com.platform.core.security.http;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AUD-CUR-019 / DEF-016-002 P2-A′ — issuer retained; optional internal JWKS/base.
 * Source-level configuration contracts only (no live IdP).
 */
class OidcInternalJwksContractTest {

    private static final String ISSUER = "https://auth.platform.test:28445/realms/platform";
    private static final String INTERNAL = "https://keycloak-proxy:8443/realms/platform";
    private static final String JWKS = INTERNAL + "/protocol/openid-connect/certs";

    @Test
    void propertiesDistinguishIssuerFromInternalJwks() {
        OidcResourceServerProperties props = configured();
        assertEquals(ISSUER, props.getIssuerUri());
        assertTrue(props.hasInternalJwks());
        assertTrue(props.hasInternalBase());
        assertFalse(props.getJwkSetUri().contains(":28445"));
        assertTrue(props.getJwkSetUri().startsWith("https://keycloak-proxy:8443/"));
    }

    @Test
    void blankInternalKeepsLegacyIssuerLocationMode() {
        OidcResourceServerProperties props = new OidcResourceServerProperties();
        props.setIssuerUri(ISSUER);
        props.setAudience("platform-core-api");
        props.setProviderInstanceId("platform-keycloak-synthetic");
        assertTrue(props.isConfigured());
        assertFalse(props.hasInternalJwks());
        assertFalse(props.hasInternalBase());
    }

    @Test
    void jwtDecoderUsesJwkSetUriWhenConfiguredWithoutMutatingIssuer() throws Exception {
        OidcResourceServerProperties props = configured();
        JwtDecoderConfiguration configuration = new JwtDecoderConfiguration();
        Method factory = JwtDecoderConfiguration.class.getDeclaredMethod(
                "jwtDecoder", OidcResourceServerProperties.class);
        factory.setAccessible(true);
        JwtDecoder decoder = (JwtDecoder) factory.invoke(configuration, props);
        assertInstanceOf(NimbusJwtDecoder.class, decoder);
        // Decoder construction must not rewrite issuer; validation target remains public issuer.
        assertEquals(ISSUER, props.getIssuerUri());
    }

    @Test
    void unconfiguredDecoderRejectsTokens() throws Exception {
        OidcResourceServerProperties props = new OidcResourceServerProperties();
        JwtDecoderConfiguration configuration = new JwtDecoderConfiguration();
        Method factory = JwtDecoderConfiguration.class.getDeclaredMethod(
                "jwtDecoder", OidcResourceServerProperties.class);
        factory.setAccessible(true);
        JwtDecoder decoder = (JwtDecoder) factory.invoke(configuration, props);
        assertThrows(JwtException.class, () -> decoder.decode("not-a-jwt"));
    }

    @Test
    void browserRegistrationUsesPublicAuthAndInternalTokenJwks() {
        OidcResourceServerProperties oidc = configured();
        BrowserSessionProperties browser = new BrowserSessionProperties();
        browser.setEnabled(true);
        browser.setClientId("platform-ui");
        browser.setClientSecret("synthetic-platform-ui-client-secret");

        BrowserSessionConfiguration configuration = new BrowserSessionConfiguration();
        ClientRegistrationRepository repo = configuration.browserClientRegistrationRepository(browser, oidc);
        ClientRegistration registration = repo.findByRegistrationId(BrowserOidcClients.REGISTRATION_ID);
        assertEquals(ISSUER, registration.getProviderDetails().getIssuerUri());
        assertEquals(ISSUER + "/protocol/openid-connect/auth",
                registration.getProviderDetails().getAuthorizationUri());
        assertEquals(INTERNAL + "/protocol/openid-connect/token",
                registration.getProviderDetails().getTokenUri());
        assertEquals(JWKS, registration.getProviderDetails().getJwkSetUri());
        assertTrue(registration.getScopes().contains("openid"));
        assertEquals(BrowserOidcClients.REDIRECT_URI, registration.getRedirectUri());
    }

    private static OidcResourceServerProperties configured() {
        OidcResourceServerProperties props = new OidcResourceServerProperties();
        props.setIssuerUri(ISSUER);
        props.setAudience("platform-core-api");
        props.setProviderInstanceId("platform-keycloak-synthetic");
        props.setJwkSetUri(JWKS);
        props.setInternalBaseUri(INTERNAL);
        return props;
    }
}
