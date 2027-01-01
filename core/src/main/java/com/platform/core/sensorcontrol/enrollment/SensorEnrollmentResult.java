package com.platform.core.sensorcontrol.enrollment;

public record SensorEnrollmentResult(String sensorId, String certificatePem, String caBundlePem) {
}
