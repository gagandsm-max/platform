package com.platform.core.security.http;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.platform.core.api.AlertController;
import com.platform.core.api.dto.AlertQueryDtos.AlertCurrentDto;
import com.platform.core.api.dto.AlertQueryDtos.AlertDataQuality;
import com.platform.core.api.dto.AlertQueryDtos.AlertListPage;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertQueryService;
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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = AlertQueryHttpSecurityWebTest.TestApplication.class)
@AutoConfigureMockMvc
class AlertQueryHttpSecurityWebTest {

    private static final String ISSUER = "https://idp.platform.test/realms/platform";
    private static final String AUDIENCE = "platform-core-api";
    private static final String PROVIDER = "platform-oidc";
    private static final KeyPair KEY_PAIR = rsaKeyPair();
    private static final UUID SUBJECT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");
    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ALERT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AlertQueryService alertQueryService;

    @Test
    void alertListRequiresAuthAndReturnsEtagForEmptyAvailableStore() throws Exception {
        when(alertQueryService.list(eq(TENANT_A), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), isNull(), any()))
                .thenReturn(new AlertListPage(
                        List.of(),
                        null,
                        50,
                        false,
                        new AlertDataQuality("UNEVALUATED", "EMPTY_STORAGE_NO_EVALUATION", Instant.now().toString(),
                                "UNEVALUATED", false, false, true),
                        "c0-v0-u0"
                ));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/alerts"))
                .andExpect(status().isUnauthorized());
        String token = signedJwt("user-a");
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/alerts")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "W/\"c0-v0-u0\""))
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.dataQuality.storeAvailable").value(true))
                .andExpect(jsonPath("$.dataQuality.coverage").value("UNEVALUATED"))
                .andExpect(jsonPath("$.dataQuality.freshness").value("UNEVALUATED"))
                .andExpect(jsonPath("$.dataQuality.reason").value("EMPTY_STORAGE_NO_EVALUATION"))
                .andExpect(jsonPath("$.collectionRevision").value("c0-v0-u0"))
                .andExpect(jsonPath("$.dataQuality.correlationAvailable").value(false));
    }

    @Test
    void alertGetNotFoundVersusStoreUnavailable() throws Exception {
        when(alertQueryService.get(eq(TENANT_A), eq(ALERT)))
                .thenThrow(new DomainException("ALERT_NOT_FOUND", "Alert not found"));
        String token = signedJwt("user-a");
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ALERT_NOT_FOUND"));

        when(alertQueryService.get(eq(TENANT_A), eq(ALERT)))
                .thenThrow(new DomainException("ALERT_STORE_UNAVAILABLE", "Alert store is unavailable"));
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ALERT_STORE_UNAVAILABLE"));
    }

    @Test
    void alertGetReturnsStrongEtagFromVersion() throws Exception {
        when(alertQueryService.get(eq(TENANT_A), eq(ALERT)))
                .thenReturn(new AlertCurrentDto(
                        ALERT.toString(), "k", TENANT_A.toString(), TENANT_A.toString(), 1,
                        "DEGRADED", "MAJOR", "HIGH", "NEW", null, List.of(), 1,
                        Instant.now().toString(), Instant.now().toString(), "ev", null,
                        "ALERT_CURRENT", 7L
                ));
        String token = signedJwt("user-a");
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/alerts/" + ALERT)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"7\""))
                .andExpect(jsonPath("$.sourceKind").value("ALERT_CURRENT"))
                .andExpect(jsonPath("$.version").value(7));
    }

    @Test
    void populatedAlertListReturnsStorageOnlyUnevaluatedQualityAndMembershipEtag() throws Exception {
        String revision = "c1-v1-u1733227200000";
        when(alertQueryService.list(eq(TENANT_A), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), isNull(), any()))
                .thenReturn(new AlertListPage(
                        List.of(new AlertCurrentDto(
                                ALERT.toString(),
                                "fixture/synthetic-router-a1/cpu",
                                TENANT_A.toString(),
                                TENANT_A.toString(),
                                1,
                                "DEGRADED",
                                "MAJOR",
                                "HIGH",
                                "NEW",
                                null,
                                List.of(),
                                1,
                                "2026-12-03T12:00:00Z",
                                "2026-12-03T12:00:00Z",
                                "fixture-ev-1",
                                null,
                                "ALERT_CURRENT",
                                1L
                        )),
                        null,
                        50,
                        false,
                        new AlertDataQuality(
                                "UNEVALUATED",
                                "STORAGE_ONLY_NO_EVALUATION",
                                Instant.parse("2026-12-03T12:00:00Z").toString(),
                                "UNEVALUATED",
                                false,
                                false,
                                true
                        ),
                        revision
                ));
        String token = signedJwt("user-a");
        mockMvc.perform(get("/api/v1/tenants/" + TENANT_A + "/alerts")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "W/\"" + revision + "\""))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].sourceKind").value("ALERT_CURRENT"))
                .andExpect(jsonPath("$.dataQuality.storeAvailable").value(true))
                .andExpect(jsonPath("$.dataQuality.coverage").value("UNEVALUATED"))
                .andExpect(jsonPath("$.dataQuality.freshness").value("UNEVALUATED"))
                .andExpect(jsonPath("$.dataQuality.reason").value("STORAGE_ONLY_NO_EVALUATION"))
                .andExpect(jsonPath("$.collectionRevision").value(revision))
                .andExpect(jsonPath("$.dataQuality.correlationAvailable").value(false));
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
            AlertController.class,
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
                                    PlatformPermissions.ALERTS_READ,
                                    ResourceScope.tenantWide(ResourceType.TENANT))));
                }
                return new PermissionGrantDirectory.PrincipalAuthorization(Set.of(), Set.of());
            };
        }
    }
}
