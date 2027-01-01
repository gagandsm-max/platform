package com.platform.core.sensorcontrol.enrollment;

/**
 * Public enrollment failures. Messages stay information-poor and never carry a token or key.
 */
public final class SensorEnrollmentException extends RuntimeException {

    public static final String REQUEST_INVALID = "ERR_SENSOR_ENROLLMENT_REQUEST_INVALID";
    public static final String POOL_REFUSED = "ERR_SENSOR_ENROLLMENT_POOL_REFUSED";
    public static final String REJECTED = "ERR_SENSOR_ENROLLMENT_REJECTED";
    public static final String ALREADY_EXISTS = "ERR_SENSOR_ALREADY_EXISTS";
    public static final String TOO_LARGE = "ERR_SENSOR_ENROLLMENT_REQUEST_TOO_LARGE";
    public static final String RATE_LIMITED = "ERR_SENSOR_ENROLLMENT_RATE_LIMITED";

    private final int httpStatus;
    private final String code;

    private SensorEnrollmentException(int httpStatus, String code, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String code() {
        return code;
    }

    public static SensorEnrollmentException requestInvalid() {
        return new SensorEnrollmentException(400, REQUEST_INVALID, "Enrollment request is invalid");
    }

    public static SensorEnrollmentException poolRefused() {
        return new SensorEnrollmentException(400, POOL_REFUSED, "Enrollment pool is not accepted");
    }

    public static SensorEnrollmentException rejected() {
        return new SensorEnrollmentException(401, REJECTED, "Enrollment was rejected");
    }

    public static SensorEnrollmentException alreadyExists() {
        return new SensorEnrollmentException(409, ALREADY_EXISTS, "Sensor already exists");
    }

    public static SensorEnrollmentException tooLarge() {
        return new SensorEnrollmentException(413, TOO_LARGE, "Enrollment request is too large");
    }

    public static SensorEnrollmentException rateLimited() {
        return new SensorEnrollmentException(429, RATE_LIMITED, "Enrollment rate limit exceeded");
    }
}
