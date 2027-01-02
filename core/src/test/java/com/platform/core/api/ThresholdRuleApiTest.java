package com.platform.core.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.ThresholdRule;
import com.platform.core.domain.alert.ThresholdRuleService;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.authorization.AuthenticationState;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.security.identity.ResolvedAuthenticatedIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ThresholdRuleApiTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ACTOR = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");
    private static final UUID RULE = UUID.fromString("018f0e0a-0000-7000-8000-0000000000d1");
    private static final UUID SHARED_RULE = UUID.fromString("018f0e12-0000-7000-8000-000000000301");
    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");

    private MockMvc mockMvc;
    private ThresholdRuleService service;
    private SecurityAuditEmitter audit;

    @BeforeEach
    void setUp() {
        service = mock(ThresholdRuleService.class);
        audit = mock(SecurityAuditEmitter.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        mockMvc = MockMvcBuilders.standaloneSetup(new ThresholdRuleController(service, audit))
                .addFilters(new CorrelationIdFilter())
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
        PrincipalContext principal = new PrincipalContext(
                ACTOR.toString(), AuthenticationState.AUTHENTICATED, Set.of(TENANT), Set.of());
        SecurityContextHolder.getContext().setAuthentication(
                new PlatformAuthenticationToken(mock(ResolvedAuthenticatedIdentity.class), principal));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void listAndGetReturnTenantAndSharedRules() throws Exception {
        ThresholdRule shared = new ThresholdRule(
                SHARED_RULE, null, "Not responding to ping", "icmp.packet_loss_pct",
                "GE", 100.0, 1, "CRITICAL", "SKIP", true, NOW, NOW);
        ThresholdRule custom = sample(true);
        when(service.list(TENANT)).thenReturn(List.of(shared, custom));
        when(service.get(TENANT, RULE)).thenReturn(custom);

        mockMvc.perform(get("/api/v1/tenants/" + TENANT + "/threshold-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].sharedDefault").value(true))
                .andExpect(jsonPath("$.items[1].sharedDefault").value(false))
                .andExpect(jsonPath("$.items[1].metricId").value("system.memory.utilization"));

        mockMvc.perform(get("/api/v1/tenants/" + TENANT + "/threshold-rules/" + RULE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ruleId").value(RULE.toString()));
    }

    @Test
    void createEditEnableAndDisableEmitAuditEvents() throws Exception {
        ThresholdRule created = sample(true);
        ThresholdRule disabled = sample(false);
        when(service.create(eq(TENANT), any())).thenReturn(created);
        when(service.update(eq(TENANT), eq(RULE), any())).thenReturn(created);
        when(service.setEnabled(TENANT, RULE, false)).thenReturn(disabled);
        when(service.setEnabled(TENANT, RULE, true)).thenReturn(created);

        String body = """
                {
                  "title":"Memory high",
                  "metricId":"system.memory.utilization",
                  "operator":"GE",
                  "limitValue":85,
                  "consecutiveSamples":2,
                  "severity":"WARNING"
                }
                """;
        mockMvc.perform(post("/api/v1/tenants/" + TENANT + "/threshold-rules")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ruleId").value(RULE.toString()));
        verify(audit).emitUserEvent(
                eq(AuditCategory.SECURITY_ADMINISTRATION),
                eq(AuditActions.ALERT_THRESHOLD_RULE_CREATE),
                eq(AuditOutcome.SUCCESS),
                eq(ACTOR), eq(TENANT), eq("THRESHOLD_RULE_CREATED"), anyMap());

        mockMvc.perform(put("/api/v1/tenants/" + TENANT + "/threshold-rules/" + RULE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
        verify(audit).emitUserEvent(
                eq(AuditCategory.SECURITY_ADMINISTRATION),
                eq(AuditActions.ALERT_THRESHOLD_RULE_UPDATE),
                eq(AuditOutcome.SUCCESS),
                eq(ACTOR), eq(TENANT), eq("THRESHOLD_RULE_UPDATED"), anyMap());

        mockMvc.perform(post("/api/v1/tenants/" + TENANT + "/threshold-rules/" + RULE + "/disable"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        verify(audit).emitUserEvent(
                eq(AuditCategory.SECURITY_ADMINISTRATION),
                eq(AuditActions.ALERT_THRESHOLD_RULE_DISABLE),
                eq(AuditOutcome.SUCCESS),
                eq(ACTOR), eq(TENANT), eq("THRESHOLD_RULE_DISABLED"), anyMap());

        mockMvc.perform(post("/api/v1/tenants/" + TENANT + "/threshold-rules/" + RULE + "/enable"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));
        verify(audit).emitUserEvent(
                eq(AuditCategory.SECURITY_ADMINISTRATION),
                eq(AuditActions.ALERT_THRESHOLD_RULE_ENABLE),
                eq(AuditOutcome.SUCCESS),
                eq(ACTOR), eq(TENANT), eq("THRESHOLD_RULE_ENABLED"), anyMap());
    }

    @Test
    void sharedDefaultRejectionIsForbiddenAndCrossTenantIsNotFound() throws Exception {
        when(service.setEnabled(TENANT, SHARED_RULE, false))
                .thenThrow(new DomainException("THRESHOLD_RULE_SHARED_DEFAULT", "Shared default threshold rules cannot be modified"));
        when(service.get(TENANT, RULE))
                .thenThrow(new DomainException("THRESHOLD_RULE_NOT_FOUND", "Threshold rule not found"));

        mockMvc.perform(post("/api/v1/tenants/" + TENANT + "/threshold-rules/" + SHARED_RULE + "/disable"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("THRESHOLD_RULE_SHARED_DEFAULT"));
        verify(audit).emitUserEvent(
                eq(AuditCategory.SECURITY_ADMINISTRATION),
                eq(AuditActions.ALERT_THRESHOLD_RULE_DISABLE),
                eq(AuditOutcome.DENIED),
                eq(ACTOR), eq(TENANT), eq("THRESHOLD_RULE_SHARED_DEFAULT"), anyMap());

        mockMvc.perform(get("/api/v1/tenants/" + TENANT + "/threshold-rules/" + RULE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("THRESHOLD_RULE_NOT_FOUND"));
    }

    private static ThresholdRule sample(boolean enabled) {
        return new ThresholdRule(
                RULE, TENANT, "Memory high", "system.memory.utilization",
                "GE", 85.0, 2, "WARNING", "SKIP", enabled, NOW, NOW);
    }
}
