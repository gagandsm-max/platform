package com.platform.core.sensorcontrol.enrollment;

import com.platform.core.sensorcontrol.ConsumedSensorEnrollmentAuthority;
import com.platform.core.sensorcontrol.SensorControlException;
import com.platform.core.sensorcontrol.SensorControlService;
import com.platform.core.sensorcontrol.SensorEnrollmentAuthorityService;
import com.platform.core.sensorcontrol.SensorRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SensorEnrollmentServiceTest {

    @TempDir
    Path directory;

    private SensorEnrollmentAuthorityService authorities;
    private SensorControlService sensors;
    private SensorEnrollmentService service;
    private String csrPem;

    @BeforeEach
    void setUp() throws Exception {
        EnrollmentTestPki.IssuedCa ca = EnrollmentTestPki.rsaCa(directory);
        authorities = mock(SensorEnrollmentAuthorityService.class);
        sensors = mock(SensorControlService.class);
        service = new SensorEnrollmentService(
                authorities,
                sensors,
                new SensorCertificateSigner(ca.certificatePath().toString(), ca.privateKeyPath().toString(), "")
        );
        KeyPair key = EnrollmentTestPki.sensorKey();
        csrPem = EnrollmentTestPki.csrPem(key);
    }

    @Test
    void enrollsFromConsumedAuthorityAndDoesNotReturnPrivateKey() {
        UUID tenant = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
        when(authorities.consume(eq("fixture-enrollment-token"), eq(SensorRole.NETWORK), eq(null)))
                .thenReturn(new ConsumedSensorEnrollmentAuthority(
                        UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1"),
                        tenant,
                        "deploy-primary",
                        null,
                        SensorRole.NETWORK,
                        Instant.now().plusSeconds(600),
                        Instant.now()
                ));

        SensorEnrollmentResult result = service.enroll(
                "fixture-enrollment-token", "NETWORK", null, null, csrPem);

        assertFalse(result.certificatePem().contains("PRIVATE KEY"));
        assertFalse(result.caBundlePem().contains("PRIVATE KEY"));
        verify(sensors).enrollSensor(eq(result.sensorId()), eq(tenant), eq(null), eq(SensorRole.NETWORK), eq(false));
        verify(sensors).bindCertificate(eq(result.sensorId()), any());
    }

    @Test
    void poolIdIsRefusedBeforeAuthorityConsume() {
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> service.enroll("fixture-enrollment-token", "NETWORK", null, "pool-1", csrPem));
        assertEquals(SensorEnrollmentException.POOL_REFUSED, ex.code());
        verify(authorities, never()).consume(any(), any(), any());
    }

    @Test
    void replayDoesNotEnroll() {
        when(authorities.consume(anyString(), eq(SensorRole.NETWORK), eq(null)))
                .thenThrow(new SensorControlException(
                        SensorControlException.ERR_SENSOR_ENROLLMENT_AUTHORITY_INVALID,
                        "Enrollment authority is invalid"));
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> service.enroll("fixture-enrollment-token", "NETWORK", null, null, csrPem));
        assertEquals(SensorEnrollmentException.REJECTED, ex.code());
        assertEquals("Enrollment was rejected", ex.getMessage());
        verify(sensors, never()).enrollSensor(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void wrongRoleIsRejectedBeforeConsume() {
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> service.enroll("fixture-enrollment-token", "COMBINED", null, null, csrPem));
        assertEquals(SensorEnrollmentException.REQUEST_INVALID, ex.code());
        verify(authorities, never()).consume(any(), any(), any());
    }

    @Test
    void roleMismatchAgainstStoredAuthorityIsRejected() {
        when(authorities.consume(eq("fixture-enrollment-token"), eq(SensorRole.INFRASTRUCTURE), eq(null)))
                .thenThrow(new SensorControlException(
                        SensorControlException.ERR_SENSOR_ENROLLMENT_AUTHORITY_INVALID,
                        "Enrollment authority is invalid"));
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> service.enroll("fixture-enrollment-token", "INFRASTRUCTURE", null, null, csrPem));
        assertEquals(SensorEnrollmentException.REJECTED, ex.code());
        assertEquals("Enrollment was rejected", ex.getMessage());
        verify(sensors, never()).enrollSensor(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void siteMismatchIsRejectedWithoutEnrolling() {
        UUID site = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");
        when(authorities.consume(eq("fixture-enrollment-token"), eq(SensorRole.NETWORK), eq(site)))
                .thenThrow(new SensorControlException(
                        SensorControlException.ERR_SENSOR_ENROLLMENT_AUTHORITY_INVALID,
                        "Enrollment authority is invalid"));
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> service.enroll(
                        "fixture-enrollment-token", "NETWORK", site.toString(), null, csrPem));
        assertEquals(SensorEnrollmentException.REJECTED, ex.code());
        assertEquals("Enrollment was rejected", ex.getMessage());
        verify(sensors, never()).enrollSensor(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void unconfiguredSignerDoesNotConsumeAuthority() {
        SensorEnrollmentService unconfigured = new SensorEnrollmentService(
                authorities, sensors, new SensorCertificateSigner("", "", ""));
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> unconfigured.enroll("fixture-enrollment-token", "NETWORK", null, null, csrPem));
        assertEquals(SensorEnrollmentException.REJECTED, ex.code());
        verify(authorities, never()).consume(any(), any(), any());
    }
}
