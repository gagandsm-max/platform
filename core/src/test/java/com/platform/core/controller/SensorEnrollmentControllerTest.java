package com.platform.core.controller;

import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentException;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentRateLimiter;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentResult;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SensorEnrollmentControllerTest {

    private MockMvc mockMvc;
    private SensorEnrollmentService enrollment;

    @BeforeEach
    void setUp() {
        enrollment = mock(SensorEnrollmentService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(
                new SensorEnrollmentController(enrollment, new SensorEnrollmentRateLimiter(30)))
                .build();
    }

    @Test
    void successReturnsCertificateAndNoPrivateKey() throws Exception {
        when(enrollment.enroll(eq("fixture-enrollment-token"), eq("NETWORK"), isNull(), isNull(), any()))
                .thenReturn(new SensorEnrollmentResult(
                        "sensor-01",
                        "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n",
                        "-----BEGIN CERTIFICATE-----\nMIIC\n-----END CERTIFICATE-----\n"));

        mockMvc.perform(post("/api/v1/sensor/enrollment")
                        .secure(true)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"fixture-enrollment-token","role":"NETWORK","csrPem":"-----BEGIN CERTIFICATE REQUEST-----\\nZg==\\n-----END CERTIFICATE REQUEST-----\\n"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sensorId").value("sensor-01"))
                .andExpect(jsonPath("$.certificatePem").isString())
                .andExpect(jsonPath("$.caBundlePem").isString())
                .andExpect(jsonPath("$.privateKeyPem").doesNotExist())
                .andExpect(jsonPath("$.token").doesNotExist());
    }

    @Test
    void plainHttpIsRejectedWithoutCallingEnrollment() throws Exception {
        mockMvc.perform(post("/api/v1/sensor/enrollment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"fixture-enrollment-token","role":"NETWORK","csrPem":"csr"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.code").value(SensorEnrollmentException.REQUEST_INVALID))
                .andExpect(jsonPath("$.correlationId").doesNotExist());
        verify(enrollment, never()).enroll(any(), any(), any(), any(), any());
    }

    @Test
    void nonEmptyPoolIsRefused() throws Exception {
        when(enrollment.enroll(any(), any(), any(), eq("pool-1"), any()))
                .thenThrow(SensorEnrollmentException.poolRefused());
        mockMvc.perform(post("/api/v1/sensor/enrollment")
                        .secure(true)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"fixture-enrollment-token","role":"NETWORK","poolId":"pool-1","csrPem":"csr"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(SensorEnrollmentException.POOL_REFUSED))
                .andExpect(jsonPath("$.message").value("Enrollment pool is not accepted"));
    }

    @Test
    void unknownFieldIsRejected() throws Exception {
        mockMvc.perform(post("/api/v1/sensor/enrollment")
                        .secure(true)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"fixture-enrollment-token","role":"NETWORK","csrPem":"csr","tenantId":"nope"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(SensorEnrollmentException.REQUEST_INVALID));
        verify(enrollment, never()).enroll(any(), any(), any(), any(), any());
    }

    @Test
    void oversizedBodyIsRejected() throws Exception {
        String body = "{\"token\":\"fixture-enrollment-token\",\"role\":\"NETWORK\",\"csrPem\":\""
                + "a".repeat(17000) + "\"}";
        mockMvc.perform(post("/api/v1/sensor/enrollment")
                        .secure(true)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value(SensorEnrollmentException.TOO_LARGE));
        verify(enrollment, never()).enroll(any(), any(), any(), any(), any());
    }

    @Test
    void replayIsInformationPoor() throws Exception {
        when(enrollment.enroll(any(), any(), any(), any(), any()))
                .thenThrow(SensorEnrollmentException.rejected());
        mockMvc.perform(post("/api/v1/sensor/enrollment")
                        .secure(true)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"token":"fixture-enrollment-token","role":"NETWORK","csrPem":"csr"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(SensorEnrollmentException.REJECTED))
                .andExpect(jsonPath("$.message").value("Enrollment was rejected"));
    }
}
