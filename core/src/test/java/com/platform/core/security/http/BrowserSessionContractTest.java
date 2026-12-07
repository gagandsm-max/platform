package com.platform.core.security.http;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowserSessionContractTest {

    @Test
    void allowlistAcceptsMonitoringReadsOnly() {
        assertEquals("/api/v1/me", BrowserApiPaths.target("GET", "/browser/api/v1/me", null));
        String tenant = "018f0e0a-0000-7000-8000-0000000000a1";
        assertEquals(
                "/api/v1/tenants/" + tenant + "/query/health:summary",
                BrowserApiPaths.target("GET", "/browser/api/v1/tenants/" + tenant + "/query/health:summary", null));
        assertEquals(
                "/api/v1/tenants/" + tenant + "/query/health:grid?domain=network&limit=50",
                BrowserApiPaths.target(
                        "GET",
                        "/browser/api/v1/tenants/" + tenant + "/query/health:grid",
                        "domain=network&limit=50"));
        assertEquals("/api/v1/tenants", BrowserApiPaths.target("GET", "/browser/api/v1/tenants", null));
        assertEquals(
                "/api/v1/tenants?page=1&limit=50",
                BrowserApiPaths.target("GET", "/browser/api/v1/tenants", "page=1&limit=50"));
        String entityTenant = "018f0e0a-0000-7000-8000-0000000000a1";
        String entity = "018f0e0a-0000-7000-8000-0000000000e1";
        assertEquals(
                "/api/v1/tenants/" + entityTenant + "/entities/" + entity + "/metric-observations?metricId=system.cpu.utilization",
                BrowserApiPaths.target(
                        "GET",
                        "/browser/api/v1/tenants/" + entityTenant + "/entities/" + entity + "/metric-observations",
                        "metricId=system.cpu.utilization"));
        String alert = "018f0e0a-0000-7000-8000-0000000000c1";
        assertEquals(
                "/api/v1/tenants/" + tenant + "/alerts?state=NEW&severity=CRITICAL&limit=50",
                BrowserApiPaths.target(
                        "GET",
                        "/browser/api/v1/tenants/" + tenant + "/alerts",
                        "state=NEW&severity=CRITICAL&limit=50"));
        assertEquals(
                "/api/v1/tenants/" + tenant + "/alerts/" + alert,
                BrowserApiPaths.target("GET", "/browser/api/v1/tenants/" + tenant + "/alerts/" + alert, null));
        assertNotNull(BrowserApiPaths.target(
                "POST", "/browser/api/v1/tenants/" + tenant + "/alerts/" + alert + ":acknowledge", null));
    }

    @Test
    void allowlistRejectsMutationsTraversalAndUnrelatedApis() {
        assertNull(BrowserApiPaths.target("POST", "/browser/api/v1/tenants", null));
        assertNull(BrowserApiPaths.target("GET", "/browser/api/v1/tenants/../version", null));
        assertNull(BrowserApiPaths.target("GET", "/browser/api/v1/sensor/heartbeat", null));
        assertNull(BrowserApiPaths.target("GET", "/browser/api/v1/telemetry", null));
        assertNull(BrowserApiPaths.target("GET", "/browser/api/v1/tenants/%2e%2e/version", null));
        assertNull(BrowserApiPaths.target("GET", "/api/v1/tenants", null));
        assertNull(BrowserApiPaths.target("GET", "/browser/api/v1/tenants", "q=<script>"));
        assertTrue(BrowserApiPaths.coreRead("GET", "/api/v1/tenants", null));
        assertFalse(BrowserApiPaths.coreRead("POST", "/api/v1/tenants", null));
        assertFalse(BrowserApiPaths.coreRead("GET", "/browser/api/v1/tenants", null));
    }

    @Test
    void oidcClientRequiresPkceAndFixedRedirect() {
        var registration = BrowserOidcClients.configure(
                org.springframework.security.oauth2.client.registration.ClientRegistration.withRegistrationId("platform")
                        .clientId("platform-ui")
                        .clientSecret("synthetic-test-secret")
                        .authorizationUri("https://idp.platform.test/protocol/openid-connect/auth")
                        .tokenUri("https://idp.platform.test/protocol/openid-connect/token")
                        .jwkSetUri("https://idp.platform.test/protocol/openid-connect/certs")
                        .issuerUri("https://idp.platform.test/realms/platform")
        ).build();
        assertEquals(BrowserOidcClients.REDIRECT_URI, registration.getRedirectUri());
        assertTrue(registration.getScopes().contains("openid"));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/oauth2/authorization/platform");
        request.setServletPath("/oauth2/authorization/platform");
        var authorization = BrowserOidcClients.authorizationRequestResolver(
                new InMemoryClientRegistrationRepository(registration)).resolve(request);
        assertNotNull(authorization);
        String redirect = authorization.getAuthorizationRequestUri();
        assertTrue(redirect.contains("code_challenge="));
        assertTrue(redirect.contains("code_challenge_method=S256"));
        assertTrue(redirect.contains("nonce="));
        assertTrue(redirect.contains("state="));
        assertEquals("/", BrowserOidcClients.safePostLoginPath("https://evil.example"));
        assertEquals("/", BrowserOidcClients.safePostLoginPath("//evil.example"));
        assertEquals("/network-device-detail", BrowserOidcClients.safePostLoginPath("/network-device-detail"));
    }
}
