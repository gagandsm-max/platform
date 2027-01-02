package com.platform.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.security.authorization.AuthenticationState;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.identity.AuthenticatedExternalIdentity;
import com.platform.core.security.identity.AuthenticationAssurance;
import com.platform.core.security.identity.ExternalSubject;
import com.platform.core.security.identity.IdentityProviderType;
import com.platform.core.security.identity.PlatformSubject;
import com.platform.core.security.identity.ProviderInstanceId;
import com.platform.core.security.identity.ResolvedAuthenticatedIdentity;
import com.platform.core.sensorcontrol.IssuedSensorEnrollmentAuthority;
import com.platform.core.sensorcontrol.SensorControlException;
import com.platform.core.sensorcontrol.SensorEnrollmentAuthorityService;
import com.platform.core.sensorcontrol.SensorRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SensorEnrollmentAuthorityControllerTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private static final UUID AUTHORITY = UUID.fromString("018f0e0a-0000-7000-8000-000000000055");
    private static final UUID ACTOR = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");
    private static final Instant ISSUED_AT = Instant.parse("2027-01-02T07:00:00Z");
    private static final Instant EXPIRES_AT = Instant.parse("2027-01-02T08:00:00Z");

    private MockMvc mockMvc;
    private SensorEnrollmentAuthorityService service;

    @BeforeEach
    void setUp() {
        service = mock(SensorEnrollmentAuthorityService.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        mockMvc = MockMvcBuilders.standaloneSetup(new SensorEnrollmentAuthorityController(service))
                .addFilters(new CorrelationIdFilter())
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
        authenticate(ACTOR.toString());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(String subjectId) {
        AuthenticatedExternalIdentity evidence = new AuthenticatedExternalIdentity(
                IdentityProviderType.OIDC,
                new ProviderInstanceId("platform-oidc"),
                new ExternalSubject("user-a"),
                ISSUED_AT.minusSeconds(60),
                AuthenticationAssurance.withoutVerifiedMfa(),
                ISSUED_AT.plusSeconds(3600));
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(
                ResolvedAuthenticatedIdentity.current(new PlatformSubject(ACTOR), evidence, ISSUED_AT),
                new PrincipalContext(subjectId, AuthenticationState.AUTHENTICATED, Set.of(TENANT), Set.of())));
    }

    @Test
    void refusesToIssueWithoutAnIdentifiableActor() throws Exception {
        authenticate("not-a-subject-id");
        mockMvc.perform(post("/api/v1/tenants/{tenantId}/sensor-enrollment-authorities", TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"NETWORK\"}"))
                .andExpect(status().isUnauthorized());

        SecurityContextHolder.clearContext();
        mockMvc.perform(post("/api/v1/tenants/{tenantId}/sensor-enrollment-authorities", TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"NETWORK\"}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(service);
    }

    @Test
    void issuesSingleUseAuthorityWithDefaultsAndReturns201() throws Exception {
        when(service.issueForUser(eq(ACTOR), eq(TENANT), eq("default"), eq(null), eq(SensorRole.NETWORK), eq(Duration.ofSeconds(3600))))
                .thenReturn(new IssuedSensorEnrollmentAuthority(
                        AUTHORITY, "one-time-token-value", TENANT, "default", null,
                        SensorRole.NETWORK, ISSUED_AT, EXPIRES_AT));

        mockMvc.perform(post("/api/v1/tenants/{tenantId}/sensor-enrollment-authorities", TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"network\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.authorityId").value(AUTHORITY.toString()))
                .andExpect(jsonPath("$.token").value("one-time-token-value"))
                .andExpect(jsonPath("$.tenantId").value(TENANT.toString()))
                .andExpect(jsonPath("$.deploymentId").value("default"))
                .andExpect(jsonPath("$.role").value("NETWORK"));

        verify(service).issueForUser(ACTOR, TENANT, "default", null, SensorRole.NETWORK, Duration.ofSeconds(3600));
    }

    @Test
    void rejectsInvalidRoleAndNonPositiveTtlWith400() throws Exception {
        mockMvc.perform(post("/api/v1/tenants/{tenantId}/sensor-enrollment-authorities", TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"OTHER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post("/api/v1/tenants/{tenantId}/sensor-enrollment-authorities", TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"INFRASTRUCTURE\",\"ttlSeconds\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        verifyNoInteractions(service);
    }

    @Test
    void unknownTenantMapsTo404() throws Exception {
        when(service.issueForUser(eq(ACTOR), eq(TENANT), eq("default"), eq(null), eq(SensorRole.INFRASTRUCTURE), eq(Duration.ofSeconds(300))))
                .thenThrow(new SensorControlException("TENANT_NOT_FOUND", "Tenant not found"));

        mockMvc.perform(post("/api/v1/tenants/{tenantId}/sensor-enrollment-authorities", TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"INFRASTRUCTURE\",\"ttlSeconds\":300}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TENANT_NOT_FOUND"));
    }
}
