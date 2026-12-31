package com.platform.core.sensorcontrol.pollgrant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.LabPollAssignmentController;
import com.platform.core.controller.SensorPollAssignmentController;
import com.platform.core.domain.DomainException;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.AuthorizationRouteMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LabPollAssignmentTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void disabledByDefaultAndRestrictedToLab() {
        new ApplicationContextRunner()
                .withUserConfiguration(LabPollAssignmentService.class,
                        LabPollAssignmentController.class, SensorPollAssignmentController.class)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(LabPollAssignmentService.class).isEmpty());
                    assertTrue(context.getBeansOfType(LabPollAssignmentController.class).isEmpty());
                    assertTrue(context.getBeansOfType(SensorPollAssignmentController.class).isEmpty());
                });
        assertThrows(IllegalStateException.class,
                () -> LabPollAssignmentService.requireLabEnvironment(new MockEnvironment()));
        assertThrows(IllegalStateException.class,
                () -> LabPollAssignmentService.requireLabEnvironment(
                        new MockEnvironment().withProperty("PLATFORM_ENV", "production")));
        MockEnvironment prod = new MockEnvironment().withProperty("PLATFORM_ENV", "poc-lab");
        prod.setActiveProfiles("production");
        assertThrows(IllegalStateException.class, () -> LabPollAssignmentService.requireLabEnvironment(prod));
        assertDoesNotThrow(() -> LabPollAssignmentService.requireLabEnvironment(
                new MockEnvironment().withProperty("PLATFORM_ENV", "poc-lab")));
    }

    @Test
    void validatesRequestFields() throws Exception {
        String base = "{\"sensorId\":\"sensor-net-01\",\"endpointId\":\"018f0e0a-0000-7000-8000-000000000401\",";
        var snmp = LabPollAssignmentService.parse(mapper.readTree(base + "\"protocol\":\"SNMP\"}"));
        assertEquals(SensorPollGrant.Protocol.SNMP, snmp.protocol());
        assertEquals(161, snmp.port());
        var icmp = LabPollAssignmentService.parse(mapper.readTree(base + "\"protocol\":\"ICMP\"}"));
        assertEquals(SensorPollGrant.Protocol.ICMP, icmp.protocol());
        assertEquals(0, icmp.port());
        var icmpZero = LabPollAssignmentService.parse(mapper.readTree(base + "\"protocol\":\"ICMP\",\"port\":0}"));
        assertEquals(SensorPollGrant.Protocol.ICMP, icmpZero.protocol());
        for (String extra : List.of(
                "\"protocol\":\"SSH\"",
                "\"protocol\":\"ICMP\",\"port\":161",
                "\"protocol\":\"ICMP\",\"port\":\"0\"",
                "\"protocol\":\"SNMP\",\"port\":0",
                "\"protocol\":\"SNMP\",\"port\":65536",
                "\"protocol\":\"SNMP\",\"port\":\"161\"",
                "\"protocol\":\"SNMP\",\"port\":1.5",
                "\"protocol\":\"SNMP\",\"community\":\"unused\"")) {
            assertThrows(DomainException.class,
                    () -> LabPollAssignmentService.parse(mapper.readTree(base + extra + "}")));
        }
    }

    @Test
    void boundsAndParsesAssignmentRequestBody() throws Exception {
        LabPollAssignmentService service = mock(LabPollAssignmentService.class);
        LabPollAssignmentController controller = new LabPollAssignmentController(service);
        UUID tenant = UUID.randomUUID();
        UUID entity = UUID.randomUUID();
        String valid = "{\"sensorId\":\"sensor-net-01\",\"endpointId\":\"018f0e0a-0000-7000-8000-000000000401\",\"protocol\":\"SNMP\"}";

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent(valid.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        controller.publish(tenant, entity, request);
        verify(service).publish(tenant, entity, mapper.readTree(valid));
        clearInvocations(service);

        MockHttpServletRequest oversized = new MockHttpServletRequest();
        oversized.setContent(new byte[4097]);
        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller.publish(tenant, entity, oversized));
        assertEquals(413, error.getStatusCode().value());

        for (String invalid : List.of("{", valid + " {}", "{\"protocol\":\"SNMP\",\"protocol\":\"ICMP\"}")) {
            MockHttpServletRequest bad = new MockHttpServletRequest();
            bad.setContent(invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertThrows(DomainException.class, () -> controller.publish(tenant, entity, bad));
        }
        verifyNoInteractions(service);
    }

    @Test
    void routesRequireEntityPermissions() {
        UUID tenant = UUID.randomUUID();
        UUID entity = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        PrincipalContext reader = principal(tenant, entity, PlatformPermissions.ENTITY_READ);
        PrincipalContext writer = principal(tenant, entity, PlatformPermissions.ENTITY_UPDATE);
        AuthorizationRouteMapper routes = new AuthorizationRouteMapper();
        String path = "/api/v1/tenants/" + tenant + "/entities/" + entity + "/poll-assignments";
        assertTrue(routes.evaluate(reader, "GET", path).orElseThrow().allowed());
        assertFalse(routes.evaluate(reader, "PUT", path).orElseThrow().allowed());
        assertFalse(routes.evaluate(reader, "DELETE", path).orElseThrow().allowed());
        assertTrue(routes.evaluate(writer, "PUT", path).orElseThrow().allowed());
        assertTrue(routes.evaluate(writer, "DELETE", path).orElseThrow().allowed());
        assertFalse(routes.evaluate(writer, "POST", path).orElseThrow().allowed());
        assertFalse(routes.evaluate(writer, "PUT", path.replace(entity.toString(), other.toString()))
                .orElseThrow().allowed());
    }

    @Test
    void sensorDeliveryUsesCertificateIdentity() {
        UUID tenant = UUID.randomUUID();
        SensorAuthorityResolver resolver = mock(SensorAuthorityResolver.class);
        LabPollAssignmentService service = mock(LabPollAssignmentService.class);
        SensorPollAssignmentController controller = new SensorPollAssignmentController(resolver, service);
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertEquals(401, controller.get(request).getStatusCode().value());
        verifyNoInteractions(service);

        X509Certificate cert = mock(X509Certificate.class);
        request.setAttribute("jakarta.servlet.request.X509Certificate", new X509Certificate[]{cert});
        request.addParameter("sensorId", "another-sensor");
        when(resolver.resolve(cert)).thenReturn(new SensorScope("sensor-net-01", tenant, null, Set.of(), false));
        when(service.forSensor(tenant, "sensor-net-01")).thenReturn(List.of());
        assertEquals(204, controller.get(request).getStatusCode().value());
        verify(service).forSensor(tenant, "sensor-net-01");

        var assignment = new LabPollAssignmentService.Assignment(
                UUID.randomUUID(), "sensor-net-01", UUID.randomUUID(), UUID.randomUUID(),
                "SNMP", "IPV6", "2001:db8::aa", 1161, 1, 30, LabPollAssignmentService.OIDS,
                "2026-12-28T00:00:00Z", "2026-12-29T00:00:00Z");
        when(service.forSensor(tenant, "sensor-net-01")).thenReturn(List.of(assignment));
        assertEquals(200, controller.get(request).getStatusCode().value());
        assertEquals(List.of(
                ".1.3.6.1.2.1.2.2.1.8.1",
                ".1.3.6.1.2.1.31.1.1.1.6.1",
                ".1.3.6.1.2.1.31.1.1.1.10.1",
                ".1.3.6.1.2.1.25.3.3.1.2",
                ".1.3.6.1.2.1.25.2.3.1.2",
                ".1.3.6.1.2.1.25.2.3.1.5",
                ".1.3.6.1.2.1.25.2.3.1.6"), LabPollAssignmentService.OIDS);
    }

    private static PrincipalContext principal(UUID tenant, UUID entity, Permission permission) {
        return new PrincipalContext("operator", AuthenticationState.AUTHENTICATED, Set.of(tenant),
                Set.of(new PermissionGrant(tenant, permission,
                        ResourceScope.named(ResourceType.ENTITY, List.of(entity)))));
    }
}
