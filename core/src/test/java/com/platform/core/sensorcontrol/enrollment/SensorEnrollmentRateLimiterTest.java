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

    @Test
    void fullSourceTableRejectsNewSourcesWhileExistingActiveSourceRetainsQuota() {
        SensorEnrollmentRateLimiter limiter = new SensorEnrollmentRateLimiter(2);
        limiter.check("existing-sensor");
        for (int i = 0; i < SensorEnrollmentRateLimiter.MAX_TRACKED_SOURCES - 1; i++) {
            limiter.check("source-" + i);
        }
        // Existing tracked source retains its remaining quota inside the window.
        limiter.check("existing-sensor");
        // Additional unknown source fails closed once MAX_TRACKED_SOURCES is full.
        SensorEnrollmentException overflow = assertThrows(
                SensorEnrollmentException.class, () -> limiter.check("new-attacker"));
        assertEquals(SensorEnrollmentException.RATE_LIMITED, overflow.code());
    }
}
