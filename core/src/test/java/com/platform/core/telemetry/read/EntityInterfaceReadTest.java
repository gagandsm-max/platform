package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.security.authorization.PermissionGrant;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceScope;
import com.platform.core.security.authorization.ResourceType;
import com.platform.core.security.http.AuthorizationEnforcementFilter;
import com.platform.core.security.http.AuthorizationRouteMapper;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.security.http.SecurityErrorResponseWriter;
import com.platform.core.security.identity.AuthenticatedExternalIdentity;
import com.platform.core.security.identity.AuthenticationAssurance;
import com.platform.core.security.identity.ExternalSubject;
import com.platform.core.security.identity.IdentityProviderType;
import com.platform.core.security.identity.PlatformSubject;
import com.platform.core.security.identity.ProviderInstanceId;
import com.platform.core.security.identity.ResolvedAuthenticatedIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.format.datetime.standard.DateTimeFormatterRegistrar;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import com.platform.core.api.EntityInterfaceController;
import com.platform.core.domain.DomainException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import java.util.Set;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


class EntityInterfaceReadTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID OTHER_TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID OTHER_ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2");
    private static final UUID SUBJECT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000aa");

    private EntityService entities;
    private MockMvc mockMvc;
    private HttpServer server;
    private volatile String responseBody = "";
    private volatile int responseStatus = 200;
    private volatile int calls = 0;
    private volatile String lastSql = "";
    private volatile Map<String, String> lastParams = Map.of();

    @BeforeEach
    void setUp() throws Exception {
        entities = mock(EntityService.class);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls++;
            lastSql = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = new HashMap<>();
            for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
                String[] kv = pair.split("=", 2);
                params.put(kv[0], kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
            lastParams = params;
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(responseStatus, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        ClickHouseMetricObservationReader reader = new ClickHouseMetricObservationReader(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "Basic test", HttpClient.newHttpClient(), mapper, Duration.ofSeconds(5));
        DefaultFormattingConversionService conversion = new DefaultFormattingConversionService();
        DateTimeFormatterRegistrar registrar = new DateTimeFormatterRegistrar();
        registrar.setUseIsoFormat(true);
        registrar.registerFormatters(conversion);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new EntityInterfaceController(new EntityInterfaceReadService(entities, reader)))
                .addFilters(new CorrelationIdFilter(), new AuthorizationEnforcementFilter(
                        new AuthorizationRouteMapper(),
                        new SecurityErrorResponseWriter(mapper),
                        new SecurityAuditEmitter()))
                .setControllerAdvice(new ApiExceptionHandler())
                .setConversionService(conversion)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void authorizedReadListsStoredSnmpAndAgentInterfaces() throws Exception {
        allow();
        responseBody = agent("eth0") + "\n" + snmp(TENANT, 2) + "\n";
        mockMvc.perform(window(path(TENANT, ENTITY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(TENANT.toString()))
                .andExpect(jsonPath("$.entityId").value(ENTITY.toString()))
                .andExpect(jsonPath("$.returned").value(2))
                .andExpect(jsonPath("$.truncated").value(false))
                .andExpect(jsonPath("$.identityKind").value("STORED_TELEMETRY_OBSERVATION"))
                .andExpect(jsonPath("$.items[0].source").value("AGENT"))
                .andExpect(jsonPath("$.items[0].interfaceName").value("eth0"))
                .andExpect(jsonPath("$.items[1].source").value("SNMP"))
                .andExpect(jsonPath("$.items[1].ifIndex").value(2))
                .andExpect(jsonPath("$.items[1].metrics[0].metricId").value(".1.3.6.1.2.1.2.2.1.8.2"))
                .andExpect(jsonPath("$.items[1].metrics[0].valueKind").value("NUMERIC"))
                .andExpect(jsonPath("$.items[1].metrics[1].valueKind").value("COUNTER64"));
        verify(entities).get(TENANT, ENTITY);
        assertEquals(TENANT.toString(), lastParams.get("param_tenant_id"));
        assertEquals(ENTITY.toString(), lastParams.get("param_entity_id"));
        assertEquals("101", lastParams.get("param_row_limit"));
        assertTrue(lastSql.contains("FROM platform.metric_counter"));
        assertTrue(lastSql.contains("FROM platform.metric_numeric"));
        assertFalse(lastSql.contains("_raw"));
        assertFalse(lastSql.contains(TENANT.toString()));
    }

    @Test
    void reportsTruncationAndEmptyWindow() throws Exception {
        allow();
        responseBody = snmp(TENANT, 1) + "\n" + snmp(TENANT, 2);
        mockMvc.perform(window(path(TENANT, ENTITY)).param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returned").value(1))
                .andExpect(jsonPath("$.truncated").value(true));
        responseBody = "";
        mockMvc.perform(get(path(TENANT, ENTITY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returned").value(0))
                .andExpect(jsonPath("$.observationState").value("NO_DATA"));
    }

    @Test
    void deniesUnauthorizedAndOutOfScopeReads() throws Exception {
        int anonymous = mockMvc.perform(get(path(TENANT, ENTITY))).andReturn().getResponse().getStatus();
        assertTrue(anonymous == 401 || anonymous == 403 || anonymous == 404, "anonymous status " + anonymous);

        authenticate(principal(TENANT));
        mockMvc.perform(get(path(TENANT, ENTITY))).andExpect(status().isNotFound());

        allow();
        mockMvc.perform(get(path(OTHER_TENANT, ENTITY))).andExpect(status().isNotFound());
        mockMvc.perform(get(path(TENANT, OTHER_ENTITY))).andExpect(status().isNotFound());
        verifyNoInteractions(entities);
        assertEquals(0, calls);
    }

    @Test
    void missingTenantEntityDoesNotQueryTelemetry() throws Exception {
        allow();
        when(entities.get(TENANT, ENTITY)).thenThrow(new DomainException("ENTITY_NOT_FOUND", "Entity not found"));
        mockMvc.perform(get(path(TENANT, ENTITY))).andExpect(status().isNotFound());
        assertEquals(0, calls);
    }

    @Test
    void rejectsInvalidWindowsAndLimits() throws Exception {
        allow();
        mockMvc.perform(get(path(TENANT, ENTITY)).param("from", "2026-10-16T00:00:00Z"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get(path(TENANT, ENTITY))
                        .param("from", "2026-10-16T00:00:00Z")
                        .param("to", "2026-10-17T00:00:01Z"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(window(path(TENANT, ENTITY)).param("limit", "501"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(window(path(TENANT, ENTITY)).param("limit", "0"))
                .andExpect(status().isBadRequest());
        assertEquals(0, calls);
    }

    @Test
    void failsClosedOnForeignMalformedOrUnavailableData() throws Exception {
        allow();
        responseBody = snmp(OTHER_TENANT, 1);
        mockMvc.perform(window(path(TENANT, ENTITY)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("DATA_INTEGRITY_ERROR"));

        responseBody = snmp(TENANT, 1).replace(".1.3.6.1.2.1.31.1.1.1.6.1", ".1.3.6.1.2.1.31.1.1.1.6.9");
        mockMvc.perform(window(path(TENANT, ENTITY)))
                .andExpect(status().isInternalServerError());

        responseStatus = 503;
        responseBody = "";
        mockMvc.perform(window(path(TENANT, ENTITY)))
                .andExpect(status().isServiceUnavailable());
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder window(String path) {
        return get(path).param("from", "2026-10-16T00:00:00Z").param("to", "2026-10-16T01:00:00Z");
    }

    private static String path(UUID tenant, UUID entity) {
        return "/api/v1/tenants/" + tenant + "/entities/" + entity + "/interfaces";
    }

    private static String snmp(UUID tenant, int index) {
        return "{\"tenant_id\":\"" + tenant + "\",\"entity_id\":\"" + ENTITY
                + "\",\"source\":\"SNMP\",\"identity\":\"" + index
                + "\",\"last_ts\":\"2026-10-16 00:30:00.000\",\"metric_ids\":[\".1.3.6.1.2.1.31.1.1.1.6."
                + index + "\",\".1.3.6.1.2.1.2.2.1.8." + index + "\"]}";
    }

    private static String agent(String name) {
        return "{\"tenant_id\":\"" + TENANT + "\",\"entity_id\":\"" + ENTITY
                + "\",\"source\":\"AGENT\",\"identity\":\"" + name
                + "\",\"last_ts\":\"2026-10-16 00:30:00.000\",\"metric_ids\":[\"system.network.rx.bytes\"]}";
    }

    private static void allow() {
        authenticate(principal(TENANT, new PermissionGrant(
                TENANT, PlatformPermissions.ENTITY_READ,
                ResourceScope.named(ResourceType.ENTITY, Set.of(ENTITY)))));
    }

    private static void authenticate(PrincipalContext principal) {
        Instant now = Instant.parse("2026-10-16T12:00:00Z");
        AuthenticatedExternalIdentity evidence = new AuthenticatedExternalIdentity(
                IdentityProviderType.OIDC,
                new ProviderInstanceId("platform-oidc"),
                new ExternalSubject("user-a"),
                now.minusSeconds(60),
                AuthenticationAssurance.withoutVerifiedMfa(),
                now.plusSeconds(3600)
        );
        ResolvedAuthenticatedIdentity identity = ResolvedAuthenticatedIdentity.current(
                new PlatformSubject(SUBJECT), evidence, now);
        SecurityContextHolder.getContext().setAuthentication(
                new PlatformAuthenticationToken(identity, principal));
    }

    private static PrincipalContext principal(UUID tenantScope, PermissionGrant... grants) {
        return new PrincipalContext(
                "subject",
                com.platform.core.security.authorization.AuthenticationState.AUTHENTICATED,
                Set.of(tenantScope),
                Set.of(grants)
        );
    }
}
