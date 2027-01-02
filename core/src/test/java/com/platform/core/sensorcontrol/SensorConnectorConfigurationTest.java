package com.platform.core.sensorcontrol;

import com.platform.core.sensorcontrol.SensorConnectorConfiguration.SensorConnectorScopeFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class SensorConnectorConfigurationTest {

    @Test
    void allowlistAcceptsOnlySensorAndTelemetryPathsWithoutConfusion() {
        assertTrue(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/sensor/enrollment"));
        assertTrue(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/sensor/status"));
        assertTrue(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/sensor/control/desired-state"));
        assertTrue(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/telemetry"));

        assertTrue(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/agent/enrollment"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/agent/enrollment/x"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/tenants"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/tenants/123/sensor-enrollment-authorities"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/actuator/health"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/version"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/sensor/../tenants"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/sensor/status;jsessionid=1"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/sensor/%2e%2e/tenants"));
        assertFalse(SensorConnectorConfiguration.isAllowedSensorConnectorUri("/api/v1/telemetry/extra"));
    }

    @Test
    void connectorUsesItsOwnStoresAndFallsBackToTheMainOnes() {
        assertEquals("/own-key.p12", keyStoreOf(java.util.Map.of(
                "server.ssl.key-store", "/main-key.p12",
                "server.ssl.trust-store", "/main-trust.p12",
                "platform.sensor-transport.key-store", "/own-key.p12",
                "platform.sensor-transport.trust-store", "/own-trust.p12"), "/own-trust.p12"));
        assertEquals("/main-key.p12", keyStoreOf(java.util.Map.of(
                "server.ssl.key-store", "/main-key.p12",
                "server.ssl.trust-store", "/main-trust.p12"), "/main-trust.p12"));
    }

    @SuppressWarnings("unchecked")
    private static String keyStoreOf(java.util.Map<String, Object> properties, String expectedTrust) {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new org.springframework.core.env.MapPropertySource("test", properties));
            context.getEnvironment().getPropertySources().addFirst(
                    new org.springframework.core.env.MapPropertySource("on",
                            java.util.Map.of("platform.sensor-transport.connector-enabled", "true")));
            context.register(SensorConnectorConfiguration.class);
            context.refresh();
            var factory = new org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory();
            context.getBean(org.springframework.boot.web.server.WebServerFactoryCustomizer.class).customize(factory);
            var ssl = factory.getAdditionalTomcatConnectors().get(0).findSslHostConfigs()[0];
            assertEquals(expectedTrust, ssl.getTruststoreFile());
            return ssl.getCertificates().iterator().next().getCertificateKeystoreFile();
        }
    }

    @Test
    void scopeFilterBlocksBusinessRoutesOnSensorPortAndPassesPrimaryPort() throws Exception {
        SensorConnectorScopeFilter filter = new SensorConnectorScopeFilter(new AtomicInteger(9443));

        // Allowed Sensor path over TLS on Sensor port passes through
        MockHttpServletRequest sensorReq = new MockHttpServletRequest("POST", "/api/v1/sensor/enrollment");
        sensorReq.setLocalPort(9443);
        sensorReq.setSecure(true);
        MockHttpServletResponse sensorResp = new MockHttpServletResponse();
        FilterChain okChain = mock(FilterChain.class);
        filter.doFilter(sensorReq, sensorResp, okChain);
        verify(okChain, times(1)).doFilter(sensorReq, sensorResp);

        // Business API path on Sensor port returns 404 without invoking FilterChain
        MockHttpServletRequest tenantReq = new MockHttpServletRequest("GET", "/api/v1/tenants");
        tenantReq.setLocalPort(9443);
        tenantReq.setSecure(true);
        MockHttpServletResponse tenantResp = new MockHttpServletResponse();
        FilterChain blockedChain = mock(FilterChain.class);
        filter.doFilter(tenantReq, tenantResp, blockedChain);
        assertEquals(404, tenantResp.getStatus());
        assertTrue(tenantResp.getContentAsString().contains("RESOURCE_NOT_FOUND"));
        verifyNoInteractions(blockedChain);

        // Insecure request on Sensor port returns 404
        MockHttpServletRequest plainReq = new MockHttpServletRequest("POST", "/api/v1/sensor/enrollment");
        plainReq.setLocalPort(9443);
        plainReq.setSecure(false);
        MockHttpServletResponse plainResp = new MockHttpServletResponse();
        filter.doFilter(plainReq, plainResp, blockedChain);
        assertEquals(404, plainResp.getStatus());
        verifyNoInteractions(blockedChain);

        // Business API path on primary port (8443) passes through untouched
        MockHttpServletRequest primaryReq = new MockHttpServletRequest("GET", "/api/v1/tenants");
        primaryReq.setLocalPort(8443);
        primaryReq.setSecure(true);
        MockHttpServletResponse primaryResp = new MockHttpServletResponse();
        FilterChain primaryChain = mock(FilterChain.class);
        filter.doFilter(primaryReq, primaryResp, primaryChain);
        verify(primaryChain, times(1)).doFilter(primaryReq, primaryResp);
    }
}
