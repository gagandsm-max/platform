package com.platform.core.security.http;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.platform.core.api.HealthQueryController;
import com.platform.core.api.dto.HealthQueryDtos.HealthDataQuality;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.health.HealthQueryService;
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
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = HealthQueryHttpSecurityWebTest.TestApplication.class)
@AutoConfigureMockMvc
class HealthQueryHttpSecurityWebTest {

    private static final String ISSUER = "https://idp.platform.test/realms/platform";
    private static final String AUDIENCE = "platform-core-api";
    private static final String PROVIDER = "platform-oidc";
    private static final KeyPair KEY_PAIR = rsaKeyPair();
    private static final UUID SUBJECT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");
    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private HealthQueryService healthQueryService;

    @Test
    void healthSummaryRequiresAuthAndHealthRead() throws Exception {
        when(healthQueryService.summary(eq(TENANT_A), isNull(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(new HealthSummaryDto(
                        TENANT_A.toString(),
                        HealthQueryService.SEMANTIC_NO_DATA,
                        Map.of(),
                        List.of(),
                        new HealthDataQuality("NONE", "ALERT_EVIDENCE_UNAVAILABLE", Instant.now().toString(), null, "MISSING")
                ));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/query/health:summary"))
                .andExpect(status().isUnauthorized());
        String token = signedJwt("user-a");
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/query/health:summary")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.semanticState").value("NO_DATA"))
                .andExpect(jsonPath("$.countsByState").isEmpty());
    }

    @Test
    void healthGridReturnsNoDataRowsWithoutFabricatedAlertCounts() throws Exception {
        when(healthQueryService.grid(eq(TENANT_A), isNull(), isNull(), isNull(), isNull(), eq("network"),
                isNull(), any(), isNull()))
                .thenReturn(new HealthGridPage(
                        List.of(),
                        null,
                        50,
                        false,
                        new HealthDataQuality("NONE", "ALERT_EVIDENCE_UNAVAILABLE", Instant.now().toString(), null, "MISSING")
                ));
        String token = signedJwt("user-a");
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/query/health:grid")
                        .param("domain", "network")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.dataQuality.coverage").value("NONE"));
    }

    private static String signedJwt(String subject) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject(subject)
                .issueTime(Date.from(now.minusSeconds(30)))
                .notBeforeTime(Date.from(now.minusSeconds(30)))
                .expirationTime(Date.from(now.plusSeconds(600)))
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
            PlatformJwtAuthenticationConverter.class,
            AuthorizationRouteMapper.class,
            AuthorizationEnforcementFilter.class,
            SecurityErrorResponseWriter.class,
            SecurityAuditEmitter.class,
            ApiExceptionHandler.class,
            CorrelationIdFilter.class,
            HealthQueryController.class,
            TestSecurityBeans.class
    })
    static class TestApplication {
    }

    @Configuration
    static class TestSecurityBeans {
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
                            Set.of(new PermissionGrant(
                                    TENANT_A,
                                    PlatformPermissions.HEALTH_READ,
                                    ResourceScope.tenantWide(ResourceType.TENANT))));
                }
                return new PermissionGrantDirectory.PrincipalAuthorization(Set.of(), Set.of());
            };
        }
    }
}
