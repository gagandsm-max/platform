package com.platform.core.security.http;

import com.platform.core.api.RecurringScheduleController;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.security.authorization.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Browser-session CSRF and tenant grants; no DB/listeners/token endpoints are exercised. */
@SpringBootTest(classes = {BrowserApiGatewayDispatchWebTest.TestApplication.class,
        BrowserMonitoringJourneySecurityWebTest.MonitoringConfig.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "platform.security.browser-session.enabled=true", "platform.security.browser-session.discovery=false",
        "platform.security.browser-session.cookie-secure=false", "platform.security.browser-session.client-id=platform-ui",
        "platform.security.browser-session.client-secret=synthetic-test-secret"})
class BrowserMonitoringJourneySecurityWebTest {
    static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    static final UUID SUBJECT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");
    static final String CANDIDATE = "018f0e0a-0000-7000-8000-0000000000e1";
    @Autowired MockMvc mvc;
    @Autowired ClientRegistrationRepository registrations;
    @MockBean OAuth2AuthorizedClientManager clients;
    @MockBean JwtDecoder decoder;
    @MockBean TenantService tenants;
    @MockBean SensorRecurringAssignmentService recurring;
    @MockBean com.platform.core.domain.alert.AlertQueryService alertQueries;
    @MockBean com.platform.core.sensorcontrol.SensorControlRepository sensors;
    @MockBean ProbeWrites probes;

    @BeforeEach void authenticateCurrentBrowser() {
        var now = Instant.now();
        when(decoder.decode("valid-browser-token")).thenReturn(Jwt.withTokenValue("valid-browser-token")
                .header("alg", "RS256").subject("user-a")
                .issuer("https://idp.platform.test/realms/platform").audience(List.of("platform-core-api"))
                .issuedAt(now.minusSeconds(30)).expiresAt(now.plusSeconds(300)).build());
        var token = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                "valid-browser-token", now.minusSeconds(30), now.plusSeconds(300));
        when(clients.authorize(any())).thenReturn(new OAuth2AuthorizedClient(
                registrations.findByRegistrationId(BrowserOidcClients.REGISTRATION_ID), "user-a", token));
        when(recurring.replaceAssignments(eq(TENANT), eq("sensor-1"), eq(0L), anyList()))
                .thenReturn(new SensorRecurringAssignmentService.AssignmentView(List.of(),1,"a".repeat(64),0,null,null));
    }

    @Test void everyJourneyMutationRequiresCsrfBeforeDispatch() throws Exception {
        for (int i=0;i<3;i++) mvc.perform(browser(write(i,TENANT))).andExpect(status().isForbidden());
        verifyNoInteractions(recurring,probes);
    }
    @Test void validCsrfAndTenantGrantsDispatchExactMutations() throws Exception {
        for (int i=0;i<3;i++) mvc.perform(browser(write(i,TENANT)).with(csrf().asHeader())).andExpect(status().isOk());
        verify(recurring).replaceAssignments(eq(TENANT),eq("sensor-1"),eq(0L),anyList());
        verify(probes,times(2)).accept(anyString());
    }
    @Test void validCsrfNeverGrantsCrossTenantAuthority() throws Exception {
        for (int i=0;i<3;i++) mvc.perform(browser(write(i,OTHER)).with(csrf().asHeader()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        verifyNoInteractions(recurring,probes);
    }
    @Test void csrfDoesNotReplaceAuthenticatedSession() throws Exception {
        mvc.perform(write(2,TENANT).with(csrf().asHeader())).andExpect(status().isUnauthorized());
        verifyNoInteractions(recurring,probes);
    }
    @Test void unrelatedBrowserMutationsRemainDenied() throws Exception {
        mvc.perform(browser(delete("/browser/api/v1/tenants/"+TENANT+"/entities/"+CANDIDATE)).with(csrf()))
                .andExpect(status().isNotFound());
        mvc.perform(browser(put("/browser/api/v1/tenants/"+TENANT+"/sensors/sensor-1/recurring-assignments?force=true"))
                .with(csrf())).andExpect(status().isNotFound());
        verifyNoInteractions(recurring,probes);
    }
    private static MockHttpServletRequestBuilder write(int index, UUID tenant) {
        String root="/browser/api/v1/tenants/"+tenant;
        var request = index==0 ? post(root+"/discovery/requests")
                : index==1 ? post(root+"/onboarding/candidates/"+CANDIDATE+":decide")
                : put(root+"/sensors/sensor-1/recurring-assignments");
        return request.contentType("application/json").content("{\"expectedGeneration\":0,\"assignments\":[]}");
    }
    private static MockHttpServletRequestBuilder browser(MockHttpServletRequestBuilder request) {
        return request.sessionAttr(BrowserAccessTokenAuthenticator.OAUTH_PRINCIPAL_NAME,"user-a")
                .with(authentication(new UsernamePasswordAuthenticationToken("user-a","",
                        AuthorityUtils.createAuthorityList("USER"))));
    }
    interface ProbeWrites { void accept(String operation); }
    /** Security-dispatch probes only; backend discovery/onboarding logic has separate maintained tests. */
    @RestController static class JourneyWriteProbes {
        final ProbeWrites writes;
        JourneyWriteProbes(ProbeWrites writes) { this.writes=writes; }
        @PostMapping("/api/v1/tenants/{tenantId}/discovery/requests") Map<String,String> discovery() {
            writes.accept("discovery");return Map.of("status","PROBE");
        }
        @PostMapping("/api/v1/tenants/{tenantId}/onboarding/candidates/{candidateId}:decide") Map<String,String> decide() {
            writes.accept("onboarding");return Map.of("status","PROBE");
        }
    }
    @org.springframework.boot.test.context.TestConfiguration
    @Import({RecurringScheduleController.class,JourneyWriteProbes.class})
    static class MonitoringConfig {
        @Bean @Primary PermissionGrantDirectory monitoringGrants() {
            return subject -> SUBJECT.equals(subject.subjectId())
                    ? new PermissionGrantDirectory.PrincipalAuthorization(Set.of(TENANT),Set.of(
                        new PermissionGrant(TENANT,PlatformPermissions.DISCOVERY_RUN,ResourceScope.tenantWide(ResourceType.TENANT)),
                        new PermissionGrant(TENANT,PlatformPermissions.PROFILE_ASSIGN,ResourceScope.tenantWide(ResourceType.TENANT)),
                        new PermissionGrant(TENANT,PlatformPermissions.ONBOARDING_REVIEW,ResourceScope.tenantWide(ResourceType.TENANT)),
                        new PermissionGrant(TENANT,PlatformPermissions.MONITORING_SCHEDULE_ASSIGN,ResourceScope.tenantWide(ResourceType.TENANT))))
                    : new PermissionGrantDirectory.PrincipalAuthorization(Set.of(),Set.of());
        }
    }
}
