package com.platform.core.sensorcontrol.enrollment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SensorEnrollmentRateLimiterTest {

    @Test
    void exceedingTheBoundIsRejected() {
        SensorEnrollmentRateLimiter limiter = new SensorEnrollmentRateLimiter(2);
        limiter.check("source-a");
        limiter.check("source-a");
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class, () -> limiter.check("source-a"));
        assertEquals(SensorEnrollmentException.RATE_LIMITED, ex.code());
        assertEquals(429, ex.httpStatus());
    }
}
