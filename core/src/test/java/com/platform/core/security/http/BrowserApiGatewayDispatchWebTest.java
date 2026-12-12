package com.platform.core.security.http;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.platform.core.api.MeController;
import com.platform.core.api.CredentialProfileController;
import com.platform.core.domain.credential.CredentialProfile;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.api.TenantController;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.DomainException;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GW-TEST-001: actual BrowserApiGatewayFilter dispatch through Spring Security,
 * HandlerExceptionResolver, ApiExceptionHandler and CorrelationIdFilter.
 */
@Import({CredentialProfileController.class, com.platform.core.api.AlertController.class,com.platform.core.api.SensorInventoryController.class})
@SpringBootTest(classes = BrowserApiGatewayDispatchWebTest.TestApplication.class)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "platform.security.browser-session.enabled=true",
        "platform.security.browser-session.discovery=false",
        "platform.security.browser-session.cookie-secure=false",
        "platform.security.browser-session.client-id=platform-ui",
        "platform.security.browser-session.client-secret=synthetic-test-secret"
})
class BrowserApiGatewayDispatchWebTest {

    private static final String ISSUER = "https://idp.platform.test/realms/platform";
    private static final String AUDIENCE = "platform-core-api";
    private static final String PROVIDER = "platform-oidc";
    private static final KeyPair KEY_PAIR = rsaKeyPair();
    private static final UUID SUBJECT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");
    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final String CORRELATION = "aud-cur-010-gw-dispatch-corr";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ClientRegistrationRepository registrations;

    @MockBean
    private OAuth2AuthorizedClientManager authorizedClientManager;

    @MockBean
    private TenantService tenantService;

    @MockBean
    private CredentialProfileService credentialService;

    @MockBean private com.platform.core.domain.alert.AlertQueryService alertQueryService;
    @MockBean private com.platform.core.domain.alert.AlertLifecycleService alertLifecycleService;
    @MockBean private com.platform.core.sensorcontrol.SensorControlRepository sensorRepository;

    @Test void operationalMutationRequiresCsrfAndPayloadActionPermission() throws Exception {
        String path="/browser/api/v1/tenants/"+TENANT_A+"/alerts:bulk-action";
        String body="{\"action\":\"CLOSE\",\"items\":[]}";
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME,"user-a").with(authentication(preAuthentication())).contentType("application/json").content(body)).andExpect(status().isForbidden());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME,"user-a").with(authentication(preAuthentication())).with(csrf()).contentType("application/json").content(body)).andExpect(status().isForbidden());
        org.mockito.Mockito.verifyNoInteractions(alertLifecycleService);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME,"user-a").with(authentication(preAuthentication())).with(csrf()).contentType("application/json").content("{\"action\":\"ACKNOWLEDGE\",\"items\":[]}")).andExpect(status().isAccepted());
        org.mockito.Mockito.verify(alertLifecycleService).bulkAction(org.mockito.ArgumentMatchers.eq(TENANT_A),org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.eq("ACKNOWLEDGE"),org.mockito.ArgumentMatchers.isNull(),org.mockito.ArgumentMatchers.isNull(),org.mockito.ArgumentMatchers.anyString());
    }

    @Test void inventoryTenantDenialPrecedesRepositoryAccess() throws Exception {
        mockMvc.perform(browserGet("/browser/api/v1/tenants/"+TENANT_B+"/sensors")).andExpect(status().isNotFound());
        org.mockito.Mockito.verifyNoInteractions(sensorRepository);
    }

    @BeforeEach
    void authorizeBrowser() throws Exception {
        when(authorizedClientManager.authorize(any())).thenReturn(client(signedJwt("user-a"), "user-a"));
    }

    @Test
    void unavailableSourceThroughGatewayReturnsTyped503WithCorrelation() throws Exception {
        when(tenantService.get(TENANT_A)).thenThrow(
                new DomainException("DATABASE_UNAVAILABLE", "Telemetry store temporarily unavailable"));

        MvcResult result = mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_A)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(jsonPath("$.code").value("DATABASE_UNAVAILABLE"))
                .andExpect(jsonPath("$.correlationId").value(CORRELATION))
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andReturn();
        assertFalse(result.getResponse().getContentAsString().contains("synthetic-test-secret"));
    }

    @Test
    void unexpectedApplicationFailureThroughGatewayReturnsTyped500WithCorrelation() throws Exception {
        when(tenantService.get(TENANT_A)).thenThrow(new RuntimeException("synthetic-unexpected-failure"));

        mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_A)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.correlationId").value(CORRELATION));
    }

    @Test
    void authorizationDenialRemainsOpaque404DistinctFromUnavailable() throws Exception {
        when(tenantService.get(TENANT_B)).thenReturn(new Tenant(
                TENANT_B, "Tenant B", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC",
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z")));

        mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_B)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(status().isNotFound())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void authenticatedBrowserSessionContractsRemainIntactOnHappyPath() throws Exception {
        when(tenantService.get(TENANT_A)).thenReturn(new Tenant(
                TENANT_A, "Tenant A", TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC",
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z")));

        MvcResult result = mockMvc.perform(browserGet("/browser/api/v1/tenants/" + TENANT_A)
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(status().isOk())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, CORRELATION))
                .andExpect(jsonPath("$.name").value("Tenant A"))
                .andReturn();
        assertNotNull(result.getResponse().getContentAsString());
        assertTrue(result.getResponse().isCommitted() || result.getResponse().getStatus() == 200);
    }

    private static final String CREDENTIAL_BODY = """
            {"displayName":"Router credential","allowedSensorIds":["sensor-1"],
             "material":{"version":"2c","community":"synthetic-reusable-secret","legacyAcknowledged":true}}
            """;

    @Test
    void credentialBrowserWriteUsesCsrfAndReturnsOnlyMetadata() throws Exception {
        UUID id=UUID.randomUUID();
        when(credentialService.create(any(),any(),any())).thenReturn(new CredentialProfile(id,TENANT_A,"SNMP","Router credential","ACTIVE",1,
                Set.of("sensor-1"),java.util.Map.of("version","2c"),"reviewer",Instant.now()));
        MvcResult result=mockMvc.perform(post("/browser/api/v1/tenants/"+TENANT_A+"/credential-profiles")
                .sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME,"user-a")
                .with(authentication(preAuthentication())).with(csrf())
                .contentType("application/json").content(CREDENTIAL_BODY))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.profileId").value(id.toString())).andReturn();
        assertFalse(result.getResponse().getContentAsString().contains("synthetic-reusable-secret"));
        assertFalse(result.getResponse().getContentAsString().contains("ciphertext"));
    }

    @Test
    void credentialBrowserWriteWithoutCsrfIsRejectedBeforeService() throws Exception {
        mockMvc.perform(post("/browser/api/v1/tenants/"+TENANT_A+"/credential-profiles")
                .sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME,"user-a")
                .with(authentication(preAuthentication())).contentType("application/json").content(CREDENTIAL_BODY))
                .andExpect(status().isForbidden());
        verifyNoInteractions(credentialService);
    }

    @Test
    void credentialBrowserWriteCannotCrossTenantEvenWithCsrf() throws Exception {
        mockMvc.perform(post("/browser/api/v1/tenants/"+TENANT_B+"/credential-profiles")
                .sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME,"user-a")
                .with(authentication(preAuthentication())).with(csrf()).contentType("application/json").content(CREDENTIAL_BODY))
                .andExpect(status().isNotFound());
        verifyNoInteractions(credentialService);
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
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject(subject)
                .audience(AUDIENCE)
                .issueTime(Date.from(Instant.now().minusSeconds(180)))
                .notBeforeTime(Date.from(Instant.now().minusSeconds(180)))
                .expirationTime(Date.from(Instant.now().plusSeconds(600)))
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
            com.platform.core.api.AlertController.class,
            com.platform.core.api.SensorInventoryController.class,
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
                            Set.of(new PermissionGrant(TENANT_A,PlatformPermissions.ALERTS_ACK,ResourceScope.tenantWide(ResourceType.TENANT)),new PermissionGrant(
                                    TENANT_A,
                                    PlatformPermissions.TENANT_READ,
                                    ResourceScope.tenantWide(ResourceType.TENANT)),
                                new PermissionGrant(TENANT_A,PlatformPermissions.CREDENTIAL_EDIT,ResourceScope.tenantWide(ResourceType.CREDENTIAL))));
                }
                return new PermissionGrantDirectory.PrincipalAuthorization(Set.of(), Set.of());
            };
        }
    }
}
