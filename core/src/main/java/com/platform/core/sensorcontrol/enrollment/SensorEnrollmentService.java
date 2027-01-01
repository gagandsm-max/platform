package com.platform.core.sensorcontrol.enrollment;

import com.platform.core.id.UuidV7;
import com.platform.core.sensorcontrol.ConsumedSensorEnrollmentAuthority;
import com.platform.core.sensorcontrol.SensorControlException;
import com.platform.core.sensorcontrol.SensorControlService;
import com.platform.core.sensorcontrol.SensorEnrollmentAuthorityService;
import com.platform.core.sensorcontrol.SensorRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * First-slice public Sensor enrollment orchestrator.
 * Tenant and deployment come from the consumed authority. The request cannot choose a tenant.
 */
@Service
public class SensorEnrollmentService {

    private static final Logger log = LoggerFactory.getLogger(SensorEnrollmentService.class);
    private static final int MAX_SENSOR_ID_ATTEMPTS = 3;

    private final SensorEnrollmentAuthorityService authorities;
    private final SensorControlService sensors;
    private final SensorCertificateSigner signer;

    public SensorEnrollmentService(
            SensorEnrollmentAuthorityService authorities,
            SensorControlService sensors,
            SensorCertificateSigner signer
    ) {
        this.authorities = Objects.requireNonNull(authorities, "authorities");
        this.sensors = Objects.requireNonNull(sensors, "sensors");
        this.signer = Objects.requireNonNull(signer, "signer");
    }

    @Transactional("transactionManager")
    public SensorEnrollmentResult enroll(String token, String role, String siteId, String poolId, String csrPem) {
        if (poolId != null && !poolId.isEmpty()) {
            throw SensorEnrollmentException.poolRefused();
        }
        SensorRole requestedRole = parseRole(role);
        UUID requestedSite = parseSite(siteId);
        SensorCsrVerifier.VerifiedCsr csr = SensorCsrVerifier.verify(csrPem);
        if (!signer.configured()) {
            log.warn("Sensor enrollment signer is not configured");
            throw SensorEnrollmentException.rejected();
        }
        ConsumedSensorEnrollmentAuthority consumed;
        try {
            consumed = authorities.consume(token, requestedRole, requestedSite);
        } catch (SensorControlException ex) {
            log.info("Sensor enrollment rejected code={}", SensorEnrollmentException.REJECTED);
            throw SensorEnrollmentException.rejected();
        }
        String sensorId = assignSensorId();
        SensorCertificateSigner.IssuedSensorCertificate issued =
                signer.issue(sensorId, csr.subjectPublicKeyInfo());
        try {
            sensors.enrollSensor(
                    sensorId,
                    consumed.tenantId(),
                    consumed.siteId(),
                    consumed.role(),
                    false
            );
            sensors.bindCertificate(sensorId, issued.certificate());
        } catch (SensorControlException ex) {
            if (SensorControlException.ERR_SENSOR_ALREADY_EXISTS.equals(ex.getCode())) {
                throw SensorEnrollmentException.alreadyExists();
            }
            log.warn("Sensor enrollment failed after authority consume code={}", ex.getCode());
            throw SensorEnrollmentException.rejected();
        }
        log.info("Sensor enrollment accepted sensorId={} authorityId={}", sensorId, consumed.authorityId());
        return new SensorEnrollmentResult(sensorId, issued.certificatePem(), issued.caBundlePem());
    }

    private String assignSensorId() {
        for (int attempt = 0; attempt < MAX_SENSOR_ID_ATTEMPTS; attempt++) {
            String candidate = "sensor-" + UuidV7.generate().toString().replace("-", "");
            if (candidate.length() <= 128) {
                return candidate;
            }
        }
        throw SensorEnrollmentException.rejected();
    }

    private static SensorRole parseRole(String role) {
        if (role == null) {
            throw SensorEnrollmentException.requestInvalid();
        }
        String normalized = role.trim().toUpperCase(Locale.ROOT);
        if ("NETWORK".equals(normalized)) {
            return SensorRole.NETWORK;
        }
        if ("INFRASTRUCTURE".equals(normalized)) {
            return SensorRole.INFRASTRUCTURE;
        }
        throw SensorEnrollmentException.requestInvalid();
    }

    private static UUID parseSite(String siteId) {
        if (siteId == null || siteId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(siteId.trim());
        } catch (IllegalArgumentException ex) {
            throw SensorEnrollmentException.requestInvalid();
        }
    }
}
