package com.platform.core.security.http;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.platform.core.api.MeController;
import com.platform.core.api.TenantController;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.tenant.Tenant;
import com.platform.core.domain.tenant.TenantMode;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.tenant.TenantStatus;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.security.authorization.PermissionGrant;
import com.platform.core.security.authorization.PermissionGrantDirectory;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.ResourceScope;
import com.platform.core.security.authorization.ResourceType;
import com.platform.core.security.identity.DirectoryIdentityResolver;
import com.platform.core.security.identity.IdentityDirectory;
import com.platform.core.security.identity.IdentityProviderType;
import com.platform.core.security.identity.IdentityResolver;
import com.platform.core.security.identity.PlatformSubject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = BrowserSessionSecurityWebTest.TestApplication.class)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "platform.security.browser-session.enabled=true",
        "platform.security.browser-session.discovery=false",
        "platform.security.browser-session.cookie-secure=false",
        "platform.security.browser-session.client-id=platform-ui",
        "platform.security.browser-session.client-secret=synthetic-test-secret"
})
class BrowserSessionSecurityWebTest {

    private static final String ISSUER = "https://idp.platform.test/realms/platform";
    private static final String AUDIENCE = "platform-core-api";
    private static final String PROVIDER = "platform-oidc";
    private static final KeyPair KEY_PAIR = rsaKeyPair();
    private static final UUID SUBJECT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");
    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ClientRegistrationRepository registrations;

    @MockBean
    private OAuth2AuthorizedClientManager authorizedClientManager;

    @MockBean
    private TenantService tenantService;

    @BeforeEach
    void stubTenant() {
        when(tenantService.get(TENANT_A)).thenReturn(new Tenant(
                TENANT_A, "Tenant A", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC",
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z")));
        when(tenantService.get(TENANT_B)).thenThrow(
                new com.platform.core.domain.DomainException("TENANT_NOT_FOUND", "Tenant not found"));
    }

    @Test
    void loginStartUsesAuthorizationCodePkceStateAndNonce() throws Exception {
        MvcResult start = mockMvc.perform(get("/browser/login"))
                .andExpect(status().isFound())
                .andReturn();
        MvcResult authorization = mockMvc.perform(get(start.getResponse().getRedirectedUrl()))
                .andExpect(status().isFound())
                .andReturn();
        String location = authorization.getResponse().getRedirectedUrl();
        assertTrue(location.startsWith("https://idp.platform.test/protocol/openid-connect/auth?"));
        assertTrue(location.contains("response_type=code"));
        assertTrue(location.contains("code_challenge="));
        assertTrue(location.contains("code_challenge_method=S256"));
        assertTrue(location.contains("state="));
        assertTrue(location.contains("nonce="));
        assertFalse(location.contains("client_secret"));
        assertFalse(location.contains("synthetic-test-secret"));
    }

    @Test
    void anonymousBrowserMonitoringIsUnauthorizedAndBearerApiRemainsStateless() throws Exception {
        mockMvc.perform(get("/browser/api/v1/tenants/" + TENANT_A))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        mockMvc.perform(get("/browser/session"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A))
                .andExpect(status().isUnauthorized());
        String bearer = signedJwt("user-a");
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A).header("Authorization", "Bearer " + bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Tenant A"));
    }

    @Test
    void browserSessionUsesDirectoryAuthorityAndHidesOtherTenants() throws Exception {
        when(authorizedClientManager.authorize(any())).thenReturn(client(signedJwt("user-a"), "user-a"));
        mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Tenant A"));
        mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_B))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        MvcResult session = mockMvc.perform(browserGet("/browser/session"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.subjectId").value(SUBJECT_A.toString()))
                .andReturn();
        String body = session.getResponse().getContentAsString();
        assertFalse(body.contains("eyJ"));
        assertFalse(body.contains("synthetic-test-secret"));
    }

    @Test
    void browserMeReturnsSubjectAndTenantScopesWithoutSecrets() throws Exception {
        when(authorizedClientManager.authorize(any())).thenReturn(client(signedJwt("user-a"), "user-a"));
        MvcResult me = mockMvc.perform(browserGet("/browser/api/v1/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.subjectId").value(SUBJECT_A.toString()))
                .andExpect(jsonPath("$.tenantScopes[0]").value(TENANT_A.toString()))
                .andReturn();
        String body = me.getResponse().getContentAsString();
        assertFalse(body.contains("eyJ"));
        assertFalse(body.contains("synthetic-test-secret"));
        assertFalse(body.contains("permissionGrants"));
        assertFalse(body.contains("ADMIN"));
        mockMvc.perform(get("/browser/api/v1/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    @Test
    void expiredAccessTokenEndsTheBrowserSession() throws Exception {
        String expired = signedJwt("user-a", Instant.now().minusSeconds(120));
        when(authorizedClientManager.authorize(any())).thenReturn(client(expired, "user-a"));
        mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_A))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    @Test
    void tokenRoleClaimsDoNotAuthorizeTheBrowser() throws Exception {
        when(authorizedClientManager.authorize(any())).thenReturn(client(signedJwt("user-no-grants"), "user-no-grants"));
        mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_A))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void unrelatedAndMutatingBrowserPathsStayConcealed() throws Exception {
        when(authorizedClientManager.authorize(any())).thenReturn(client(signedJwt("user-a"), "user-a"));
        mockMvc.perform(browserGet("/browser/api/v1/sensor/heartbeat"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/browser/api/v1/tenants")
                        .sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME, "user-a")
                        .with(authentication(preAuthentication()))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"X\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void logoutRequiresCsrfAndDoesNotReturnTokenMaterial() throws Exception {
        mockMvc.perform(post("/browser/logout"))
                .andExpect(status().isForbidden());
        MvcResult result = mockMvc.perform(post("/browser/logout").with(csrf()))
                .andExpect(status().isNoContent())
                .andReturn();
        assertFalse(result.getResponse().getContentAsString().contains("synthetic-test-secret"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder browserGet(String path) {
        return get(path)
                .sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME, "user-a")
                .with(authentication(preAuthentication()));
    }

    private static UsernamePasswordAuthenticationToken preAuthentication() {
        return new UsernamePasswordAuthenticationToken("user-a", "", AuthorityUtils.createAuthorityList("USER"));
    }

    private OAuth2AuthorizedClient client(String jwt, String principal) {
        OAuth2AccessToken access = new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER,
                jwt,
                Instant.now().minusSeconds(30),
                Instant.now().plusSeconds(300));
        return new OAuth2AuthorizedClient(
                registrations.findByRegistrationId(BrowserOidcClients.REGISTRATION_ID),
                principal,
                access);
    }

    private static String signedJwt(String subject) throws Exception {
        return signedJwt(subject, Instant.now().plusSeconds(600));
    }

    private static String signedJwt(String subject, Instant expiresAt) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject(subject)
                .audience(AUDIENCE)
                .issueTime(Date.from(Instant.now().minusSeconds(180)))
                .notBeforeTime(Date.from(Instant.now().minusSeconds(180)))
                .expirationTime(Date.from(expiresAt))
                .claim("roles", java.util.List.of("ADMIN"))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner((RSAPrivateKey) KEY_PAIR.getPrivate()));
        return jwt.serialize();
    }

    private static KeyPair rsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            KafkaAutoConfiguration.class
    })
    @Import({
            HttpSecurityConfiguration.class,
            BrowserSessionConfiguration.class,
            BrowserSessionController.class,
            PlatformJwtAuthenticationConverter.class,
            AuthorizationRouteMapper.class,
            AuthorizationEnforcementFilter.class,
            SecurityErrorResponseWriter.class,
            SecurityAuditEmitter.class,
            ApiExceptionHandler.class,
            CorrelationIdFilter.class,
            TenantController.class,
            MeController.class,
            SecurityBeans.class
    })
    static class TestApplication {
    }

    @org.springframework.context.annotation.Configuration
    static class SecurityBeans {
        @Bean
        ClientRegistrationRepository clientRegistrationRepository() {
            ClientRegistration registration = BrowserOidcClients.configure(
                    ClientRegistration.withRegistrationId(BrowserOidcClients.REGISTRATION_ID)
                            .clientId("platform-ui")
                            .clientSecret("synthetic-test-secret")
                            .authorizationUri("https://idp.platform.test/protocol/openid-connect/auth")
                            .tokenUri("https://idp.platform.test/protocol/openid-connect/token")
                            .jwkSetUri("https://idp.platform.test/protocol/openid-connect/certs")
                            .issuerUri(ISSUER)
            ).build();
            return new InMemoryClientRegistrationRepository(registration);
        }

        @Bean
        @Primary
        OidcResourceServerProperties oidcResourceServerProperties() {
            OidcResourceServerProperties props = new OidcResourceServerProperties();
            props.setIssuerUri(ISSUER);
            props.setAudience(AUDIENCE);
            props.setProviderInstanceId(PROVIDER);
            return props;
        }

        @Bean
        @Primary
        JwtDecoder jwtDecoder() {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEY_PAIR.getPublic()).build();
            decoder.setJwtValidator(token -> {
                if (token.getExpiresAt() == null || !token.getExpiresAt().isAfter(Instant.now())
                        || !ISSUER.equals(String.valueOf(token.getIssuer()))
                        || token.getAudience() == null
                        || !token.getAudience().contains(AUDIENCE)) {
                    return org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.failure(
                            new org.springframework.security.oauth2.core.OAuth2Error("invalid_token", "rejected", null));
                }
                return org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.success();
            });
            return decoder;
        }

        @Bean
        IdentityDirectory identityDirectory() {
            return key -> {
                if (key.providerType() != IdentityProviderType.OIDC || !PROVIDER.equals(key.providerInstanceId().value())) {
                    return Optional.empty();
                }
                if ("user-a".equals(key.externalSubject().value())) {
                    return Optional.of(new IdentityDirectory.MappedIdentity(new PlatformSubject(SUBJECT_A), false));
                }
                if ("user-no-grants".equals(key.externalSubject().value())) {
                    return Optional.of(new IdentityDirectory.MappedIdentity(new PlatformSubject(UUID.randomUUID()), false));
                }
                return Optional.empty();
            };
        }

        @Bean
        IdentityResolver identityResolver(IdentityDirectory identityDirectory) {
            return new DirectoryIdentityResolver(identityDirectory);
        }

        @Bean
        PermissionGrantDirectory permissionGrantDirectory() {
            return subject -> {
                if (SUBJECT_A.equals(subject.subjectId())) {
                    return new PermissionGrantDirectory.PrincipalAuthorization(
                            Set.of(TENANT_A),
                            Set.of(new PermissionGrant(
                                    TENANT_A,
                                    PlatformPermissions.TENANT_READ,
                                    ResourceScope.tenantWide(ResourceType.TENANT))));
                }
                return new PermissionGrantDirectory.PrincipalAuthorization(Set.of(), Set.of());
            };
        }
    }
}
