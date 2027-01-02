package com.platform.core.sensorcontrol;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.logging.CorrelationIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.util.ResourceUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Opt-in dedicated HTTPS connector for remote Sensors.
 * Terminates TLS directly in Tomcat with optional client certificates so enrollment
 * works without a prior client cert while enrolled calls authenticate via mTLS.
 * Requests on this connector are restricted strictly to Sensor routes and telemetry ingestion.
 */
@Configuration
@ConditionalOnProperty(prefix = "platform.sensor-transport", name = "connector-enabled", havingValue = "true")
public class SensorConnectorConfiguration {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AtomicInteger boundSensorPort = new AtomicInteger(-1);

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> sensorTomcatConnectorCustomizer(
            @Value("${platform.sensor-transport.port:9443}") int sensorPort,
            @Value("${server.port:8443}") int mainPort,
            @Value("${platform.sensor-transport.key-store:${server.ssl.key-store:}}") String keyStore,
            @Value("${server.ssl.key-store-password:}") String keyStorePassword,
            @Value("${server.ssl.key-store-type:PKCS12}") String keyStoreType,
            @Value("${server.ssl.key-alias:core}") String keyAlias,
            @Value("${platform.sensor-transport.trust-store:${server.ssl.trust-store:}}") String trustStore,
            @Value("${server.ssl.trust-store-password:}") String trustStorePassword,
            @Value("${server.ssl.trust-store-type:PKCS12}") String trustStoreType
    ) {
        if (sensorPort < 1 || sensorPort > 65535 || sensorPort == mainPort) {
            throw new IllegalArgumentException("Sensor connector port must be 1-65535 and distinct from server.port");
        }
        return factory -> {
            Connector connector = new Connector(Http11NioProtocol.class.getName());
            connector.setScheme("https");
            connector.setSecure(true);
            connector.setPort(sensorPort);
            Http11NioProtocol protocol = (Http11NioProtocol) connector.getProtocolHandler();
            protocol.setSSLEnabled(true);

            SSLHostConfig sslHostConfig = new SSLHostConfig();
            sslHostConfig.setCertificateVerification("optional");
            sslHostConfig.setTruststoreFile(resolveStoreLocation(trustStore));
            sslHostConfig.setTruststorePassword(trustStorePassword);
            sslHostConfig.setTruststoreType(trustStoreType);

            SSLHostConfigCertificate certConfig = new SSLHostConfigCertificate(
                    sslHostConfig, SSLHostConfigCertificate.Type.UNDEFINED);
            certConfig.setCertificateKeystoreFile(resolveStoreLocation(keyStore));
            certConfig.setCertificateKeystorePassword(keyStorePassword);
            certConfig.setCertificateKeystoreType(keyStoreType);
            if (keyAlias != null && !keyAlias.isBlank()) {
                certConfig.setCertificateKeyAlias(keyAlias);
            }
            sslHostConfig.addCertificate(certConfig);
            connector.addSslHostConfig(sslHostConfig);

            factory.addAdditionalTomcatConnectors(connector);
            boundSensorPort.set(sensorPort);
        };
    }

    @Bean
    FilterRegistrationBean<SensorConnectorScopeFilter> sensorConnectorScopeFilterRegistration(
            @Value("${platform.sensor-transport.port:9443}") int sensorPort
    ) {
        boundSensorPort.compareAndSet(-1, sensorPort);
        FilterRegistrationBean<SensorConnectorScopeFilter> registration =
                new FilterRegistrationBean<>(new SensorConnectorScopeFilter(boundSensorPort));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        registration.addUrlPatterns("/*");
        return registration;
    }

    private static String resolveStoreLocation(String location) {
        if (location == null || location.isBlank()) {
            throw new IllegalStateException("TLS keystore and truststore paths are required when Sensor connector is enabled");
        }
        try {
            return ResourceUtils.getFile(location).getAbsolutePath();
        } catch (IOException ex) {
            if (location.startsWith("file:")) {
                return location.substring("file:".length());
            }
            return location;
        }
    }

    static boolean isAllowedSensorConnectorUri(String rawUri) {
        if (rawUri == null || rawUri.isEmpty()) {
            return false;
        }
        if (rawUri.contains(";") || rawUri.contains("%") || rawUri.contains("\\") || rawUri.contains("..")) {
            return false;
        }
        if (rawUri.contains("//")) {
            return false;
        }
        return rawUri.equals("/api/v1/telemetry") || rawUri.equals("/api/v1/agent/enrollment")
                || rawUri.startsWith("/api/v1/sensor/");
    }

    public static final class SensorConnectorScopeFilter extends OncePerRequestFilter {

        private final AtomicInteger sensorPort;

        SensorConnectorScopeFilter(AtomicInteger sensorPort) {
            this.sensorPort = sensorPort;
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request,
                HttpServletResponse response,
                FilterChain filterChain
        ) throws ServletException, IOException {
            int port = sensorPort.get();
            if (port > 0 && request.getLocalPort() == port) {
                if (!request.isSecure() || !isAllowedSensorConnectorUri(request.getRequestURI())) {
                    response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("code", "RESOURCE_NOT_FOUND");
                    body.put("message", "Resource not found");
                    String cid = MDC.get(CorrelationIdFilter.MDC_CORRELATION_ID_KEY);
                    body.put("correlationId", cid == null ? "" : cid);
                    body.put("timestamp", Instant.now().toString());
                    MAPPER.writeValue(response.getWriter(), body);
                    return;
                }
            }
            filterChain.doFilter(request, response);
        }
    }
}
