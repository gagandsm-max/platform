package com.platform.core.sensorcontrol;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.UUID;

/**
 * Registers the two Sensors bundled with a one-node install, using the public certificates the
 * installer mounts into Core. It only adds a Sensor that is missing; it never rebinds, rotates or
 * re-enables an existing one.
 */
@Component
@Order(100)
@ConditionalOnProperty(name = "platform.sensor-control.register-installed-sensors", havingValue = "true")
public class InstalledSensorRegistration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(InstalledSensorRegistration.class);
    private static final UUID DEFAULT_TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");

    private final SensorControlService sensorControlService;
    private final SensorControlRepository repository;
    private final Path certDir;
    private final String networkSensorId;
    private final String infrastructureSensorId;

    public InstalledSensorRegistration(
            SensorControlService sensorControlService,
            SensorControlRepository repository,
            @Value("${platform.sensor-control.installed-cert-dir:/certs}") String certDir,
            @Value("${platform.sensor-control.installed-network-sensor-id:sensor-net-01}") String networkSensorId,
            @Value("${platform.sensor-control.installed-infrastructure-sensor-id:sensor-infra-01}")
            String infrastructureSensorId
    ) {
        this.sensorControlService = sensorControlService;
        this.repository = repository;
        this.certDir = Path.of(certDir);
        this.networkSensorId = networkSensorId;
        this.infrastructureSensorId = infrastructureSensorId;
    }

    @Override
    public void run(ApplicationArguments args) {
        register(networkSensorId, SensorRole.NETWORK, "sensor-net.crt");
        register(infrastructureSensorId, SensorRole.INFRASTRUCTURE, "sensor-infra.crt");
    }

    private void register(String sensorId, SensorRole role, String certFile) {
        try {
            X509Certificate certificate = load(certDir.resolve(certFile));
            if (sensorControlService.registerSensorIfAbsent(sensorId, DEFAULT_TENANT, role, certificate)) {
                log.info("Installed Sensor registered: sensorId={} role={}", sensorId, role);
                return;
            }
            var bound = repository.findCredentialByFingerprint(CertificateFingerprints.sha256DerHex(certificate));
            if (bound.isEmpty() || !bound.get().sensorId().equals(sensorId)) {
                log.warn("Installed Sensor {} exists but its mounted certificate is not bound to it; left unchanged",
                        sensorId);
            }
        } catch (Exception e) {
            // Core stays up: a missing Sensor is visible, an unavailable Core is an outage.
            log.warn("Installed Sensor registration failed for {}: {}", sensorId, e.getMessage());
        }
    }

    private static X509Certificate load(Path path) throws Exception {
        try (InputStream in = Files.newInputStream(path)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }
}
