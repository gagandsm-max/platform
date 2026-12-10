package com.platform.core.api.error;

import com.platform.core.domain.DomainException;
import com.platform.core.logging.CoreSupportabilityEventCodes;
import com.platform.core.logging.CorrelationIdFilter;
import com.platform.core.logging.SupportabilityMdc;
import com.platform.core.migration.MigrationException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<Map<String, Object>> handleDomain(DomainException ex, HttpServletRequest request) {
        HttpStatus status = mapStatus(ex.getCode());
        return ResponseEntity.status(status).body(errorBody(ex.getCode(), ex.getMessage(), ex.getFieldErrors()));
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<Map<String, Object>> handleDuplicate(DuplicateKeyException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(errorBody("RESOURCE_CONFLICT", "Resource conflicts with an existing record", Map.of()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> handleIntegrity(DataIntegrityViolationException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(errorBody("RESOURCE_CONFLICT", "Resource violates an integrity constraint", Map.of()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest()
                .body(errorBody("VALIDATION_FAILED", "Request body is malformed or unreadable", Map.of()));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, ServletRequestBindingException.class})
    public ResponseEntity<Map<String, Object>> handleRequestBinding(Exception ex) {
        return ResponseEntity.badRequest()
                .body(errorBody("VALIDATION_FAILED", "Request path or parameter is invalid", Map.of()));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMediaType(HttpMediaTypeNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(errorBody("UNSUPPORTED_MEDIA_TYPE", "Content type is not supported", Map.of()));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethod(HttpRequestMethodNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(errorBody("METHOD_NOT_ALLOWED", "HTTP method is not supported for this resource", Map.of()));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNoResource(NoResourceFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(errorBody("RESOURCE_NOT_FOUND", "Resource not found", Map.of()));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, Object>> handleDataAccess(DataAccessException ex) {
        final String failureClass = ex.getClass().getSimpleName();
        SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.DATABASE_ACCESS_FAILED, () ->
                log.error("Database access failure failureClass={}", failureClass)
        );
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(errorBody("DATABASE_UNAVAILABLE", "Database temporarily unavailable", Map.of()));
    }

    @ExceptionHandler(MigrationException.class)
    public ResponseEntity<Map<String, Object>> handleMigration(MigrationException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(errorBody(ex.getCode(), ex.getMessage(), Map.of()));
    }

    @ExceptionHandler(com.platform.core.security.http.UnauthorizedAccessException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthorized(
            com.platform.core.security.http.UnauthorizedAccessException ex
    ) {
        HttpStatus status = ex.httpStatus() == 404 ? HttpStatus.NOT_FOUND : HttpStatus.UNAUTHORIZED;
        return ResponseEntity.status(status).body(errorBody(ex.code(), ex.getMessage(), Map.of()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex) {
        final String failureClass = ex.getClass().getSimpleName();
        SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.UNHANDLED_API_FAILURE, () ->
                log.error("Unhandled API failure failureClass={}", failureClass)
        );
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(errorBody("INTERNAL_ERROR", "Unexpected internal error", Map.of()));
    }

    private static Map<String, Object> errorBody(String code, String message, Map<String, String> fieldErrors) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("correlationId", correlationId());
        body.put("timestamp", Instant.now().toString());
        if (fieldErrors != null && !fieldErrors.isEmpty()) {
            body.put("fieldErrors", fieldErrors);
        }
        return body;
    }

    private static String correlationId() {
        String fromMdc = MDC.get(CorrelationIdFilter.MDC_CORRELATION_ID_KEY);
        return fromMdc == null ? "" : fromMdc;
    }

    private static HttpStatus mapStatus(String code) {
        return switch (code) {
            case "DISCOVERY_LEASE_EXPIRED", "PREFLIGHT_AUTHORITY_EXPIRED", "PREFLIGHT_ASSIGNMENT_UNVERIFIED", "PREFLIGHT_ENTITY_UNVERIFIED", "STALE_ASSIGNMENT" -> HttpStatus.CONFLICT;
            case "PROVISIONING_AUTHORITY_UNAVAILABLE", "ASYNC_EXECUTOR_UNAVAILABLE" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "VALIDATION_FAILED", "QUERY_LIMIT_EXCEEDED", "QUERY_LIMITED", "CURSOR_INVALID", "STALE_AS_OF", "CAPABILITY_PACK_PATH_IDENTITY_MISMATCH", "CAPABILITY_PACK_SNAPSHOT_INVALID", "CAPABILITY_PACK_DEPENDENCY_IN_USE", "MANIFEST_TOO_LARGE", "SENSOR_NOT_ACTIVE", "NESTED_GROUP_NOT_SUPPORTED_V1", "UNSUPPORTED_FORMAT", "EVIDENCE_REQUIRED" -> HttpStatus.BAD_REQUEST;
            case "SCOPE_NOT_AUTHORIZED", "PERMISSION_DENIED_AT_EXECUTION", "CREDENTIAL_ACCESS_DENIED", "ERR_RECURRING_TARGET_UNAUTHORIZED", "ERR_ENTITY_SCOPE_UNAUTHORIZED", "ERR_RECURRING_PROTOCOL_NOT_ALLOWED" -> HttpStatus.FORBIDDEN;
            case "TENANT_NOT_FOUND", "SITE_NOT_FOUND", "GROUP_NOT_FOUND", "TAG_NOT_FOUND", "ENTITY_NOT_FOUND", "IDENTIFIER_NOT_FOUND", "CAPABILITY_PACK_NOT_FOUND", "SENSOR_NOT_FOUND", "CAPABILITY_PACK_ARTIFACT_NOT_FOUND", "MANAGEMENT_ENDPOINT_NOT_FOUND", "ALERT_NOT_FOUND", "POLICY_NOT_FOUND", "VERSION_NOT_FOUND", "INCIDENT_NOT_FOUND", "MAINTENANCE_WINDOW_NOT_FOUND", "SUPPRESSION_RULE_NOT_FOUND", "RCA_NOT_FOUND", "REPORT_NOT_FOUND", "OBLIGATION_NOT_FOUND", "RESOURCE_NOT_FOUND" -> HttpStatus.NOT_FOUND;
            case "ARTIFACT_EXPIRED" -> HttpStatus.GONE;
            case "INSUFFICIENT_DATA" -> HttpStatus.UNPROCESSABLE_ENTITY;
            case "IDENTIFIER_CONFLICT", "RESOURCE_CONFLICT", "HIERARCHY_CYCLE", "CROSS_TENANT_REFERENCE", "CAPABILITY_PACK_IDENTITY_CONFLICT", "CAPABILITY_PACK_GENERATION_CONFLICT", "CAPABILITY_PACK_SENSOR_GENERATION_CONFLICT", "CAPABILITY_PACK_VERSION_NOT_ACTIVE", "CAPABILITY_PACK_SENSOR_ASSIGNMENTS_EXIST", "ERR_SENSOR_PACK_STATE_STALE", "ERR_SENSOR_PACK_CHECKSUM_MISMATCH", "MANAGEMENT_ENDPOINT_PRIMARY_CONFLICT", "ERR_CONTROL_GENERATION_EXHAUSTED", "SENSOR_CONTROL_GENERATION_CONFLICT", "ERR_SENSOR_CONTROL_ACK_STALE", "ERR_SENSOR_CONTROL_ACK_FUTURE", "ERR_SENSOR_CONTROL_CHECKSUM_MISMATCH", "ERR_SENSOR_CONTROL_OUTCOME_CONFLICT", "ERR_SENSOR_CONTROL_SCHEMA_UNSUPPORTED", "STALE_VERSION", "INVALID_TRANSITION", "ALERT_CLOSED", "ALERT_ALREADY_LINKED_ELSEWHERE", "LINK_NOT_FOUND", "RECOVERY_NOT_QUALIFIED", "REOPEN_WINDOW_EXPIRED", "MERGE_SOURCE_INVALID", "SPLIT_ALERT_NOT_LINKED", "WINDOW_CONFLICT", "CREDENTIAL_REVISION_CONFLICT", "RECURRING_SCHEDULE_SENSOR_GENERATION_CONFLICT", "INVALID_STATE_TRANSITION", "IDEMPOTENCY_CONFLICT", "IDENTITY_CONFLICT_REVIEW_REQUIRED", "ERR_SENSOR_RECURRING_STATE_STALE", "ERR_SENSOR_RECURRING_CHECKSUM_MISMATCH" -> HttpStatus.CONFLICT;
            case "DATABASE_UNAVAILABLE", "ALERT_STORE_UNAVAILABLE", "CREDENTIAL_STORE_UNAVAILABLE", "SERVICE_UNAVAILABLE" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "DATA_INTEGRITY_ERROR", "INTERNAL_ERROR", "RENDER_FAILED" -> HttpStatus.INTERNAL_SERVER_ERROR;
            default -> HttpStatus.BAD_REQUEST;
        };
    }
}
