package com.platform.core.controller;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentException;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentRateLimiter;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentResult;
import com.platform.core.sensorcontrol.enrollment.SensorEnrollmentService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * First-slice Sensor enrollment. The route is not authenticated by client certificate.
 * The single-use token is the bootstrap proof. The token is never logged.
 */
@RestController
@RequestMapping("/api/v1/sensor")
public class SensorEnrollmentController {

    static final int MAX_BODY_BYTES = 16384;
    private static final Logger log = LoggerFactory.getLogger(SensorEnrollmentController.class);
    private static final Set<String> ALLOWED = Set.of("token", "role", "siteId", "poolId", "csrPem");
    private static final ObjectMapper MAPPER = new ObjectMapper(
            JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final SensorEnrollmentService enrollment;
    private final SensorEnrollmentRateLimiter rateLimiter;

    public SensorEnrollmentController(
            SensorEnrollmentService enrollment,
            SensorEnrollmentRateLimiter rateLimiter
    ) {
        this.enrollment = Objects.requireNonNull(enrollment, "enrollment");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
    }

    @PostMapping(value = "/enrollment", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> enroll(HttpServletRequest request) {
        try {
            if (!request.isSecure()) {
                throw SensorEnrollmentException.requestInvalid();
            }
            rateLimiter.check(request.getRemoteAddr());
            JsonNode body = readBody(request, ALLOWED);
            String token = text(body, "token", true);
            String role = text(body, "role", true);
            String siteId = text(body, "siteId", false);
            String poolId = text(body, "poolId", false);
            String csrPem = text(body, "csrPem", true);
            SensorEnrollmentResult result = enrollment.enroll(token, role, siteId, poolId, csrPem);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("sensorId", result.sensorId());
            response.put("certificatePem", result.certificatePem());
            response.put("caBundlePem", result.caBundlePem());
            return ResponseEntity.ok(response);
        } catch (SensorEnrollmentException ex) {
            log.info("Sensor enrollment refused code={}", ex.code());
            return error(ex.httpStatus(), ex.code(), ex.getMessage());
        } catch (Exception ex) {
            log.warn("Sensor enrollment failed");
            return error(500, "INTERNAL_ERROR", "Enrollment failed");
        }
    }

    static JsonNode readBody(HttpServletRequest request, Set<String> allowed) throws Exception {
        long declared = request.getContentLengthLong();
        if (declared > MAX_BODY_BYTES) {
            throw SensorEnrollmentException.tooLarge();
        }
        byte[] body = readBounded(request.getInputStream());
        if (body.length == 0) {
            throw SensorEnrollmentException.requestInvalid();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (Exception ex) {
            throw SensorEnrollmentException.requestInvalid();
        }
        if (root == null || !root.isObject()) {
            throw SensorEnrollmentException.requestInvalid();
        }
        Iterator<String> names = root.fieldNames();
        while (names.hasNext()) {
            if (!allowed.contains(names.next())) {
                throw SensorEnrollmentException.requestInvalid();
            }
        }
        return root;
    }

    private static byte[] readBounded(InputStream input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > MAX_BODY_BYTES) {
                throw SensorEnrollmentException.tooLarge();
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    static String text(JsonNode body, String field, boolean required) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) {
            if (required) {
                throw SensorEnrollmentException.requestInvalid();
            }
            return null;
        }
        if (!value.isTextual()) {
            throw SensorEnrollmentException.requestInvalid();
        }
        String text = value.textValue();
        if (required && (text == null || text.isBlank())) {
            throw SensorEnrollmentException.requestInvalid();
        }
        if ("token".equals(field) && text.length() > 512) {
            throw SensorEnrollmentException.requestInvalid();
        }
        if ("csrPem".equals(field) && text.length() > 8192) {
            throw SensorEnrollmentException.requestInvalid();
        }
        if ("poolId".equals(field) && text != null && text.length() > 128) {
            throw SensorEnrollmentException.poolRefused();
        }
        return text;
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ERROR");
        body.put("code", code);
        body.put("message", message);
        return ResponseEntity.status(HttpStatus.valueOf(status)).body(body);
    }
}
