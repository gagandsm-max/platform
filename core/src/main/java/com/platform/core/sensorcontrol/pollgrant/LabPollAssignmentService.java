package com.platform.core.sensorcontrol.pollgrant;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.ManagementEndpointAddressType;
import com.platform.core.domain.inventory.ManagementEndpointAddressValidator;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.authorization.AuthorizationEvaluator;
import com.platform.core.security.authorization.AuthorizationRequest;
import com.platform.core.security.authorization.Permission;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceType;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.security.http.UnauthorizedAccessException;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.sensorcontrol.SensorLifecycleStatus;
import com.platform.core.sensorcontrol.SensorPrincipal;
import com.platform.core.sensorcontrol.SensorRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Default-off, isolated-lab publication of bounded SNMP polling assignments.
 * Each assignment is an immutable V015 grant. The versioned plan identifier
 * binds the fixed interface-1 plan and the SNMP port.
 */
@Service
@ConditionalOnProperty(name = "platform.lab-polling.enabled", havingValue = "true")
public class LabPollAssignmentService {

    static final String PLAN_VERSION = "stage1-lab-v1";
    static final String PLAN_PREFIX = "stage1-lab-snmp-interface-1-port-";
    static final String ICMP_PLAN_ID = "stage1-lab-icmp-echo-v1";
    static final int MAX_ASSIGNMENTS = 8;
    static final int INTERVAL_SECONDS = 30;
    static final Duration GRANT_DURATION = Duration.ofHours(24);
    static final List<String> OIDS = List.of(
            ".1.3.6.1.2.1.2.2.1.8.1",
            ".1.3.6.1.2.1.31.1.1.1.6.1",
            ".1.3.6.1.2.1.31.1.1.1.10.1",
            ".1.3.6.1.2.1.25.3.3.1.2.1",
            ".1.3.6.1.2.1.25.2.3.1.2.1",
            ".1.3.6.1.2.1.25.2.3.1.5.1",
            ".1.3.6.1.2.1.25.2.3.1.6.1");

    private static final String OWNED =
            " g.profile_plan_version = 'stage1-lab-v1'"
            + " AND ((g.protocol = 'SNMP' AND g.profile_plan_id ~ '^stage1-lab-snmp-interface-1-port-[1-9][0-9]{0,4}$')"
            + " OR (g.protocol = 'ICMP' AND g.profile_plan_id = 'stage1-lab-icmp-echo-v1')) ";

    private static final String CURRENT = """
            SELECT g.grant_id, g.sensor_id, g.entity_id, g.endpoint_id, g.protocol,
                   g.issued_address_type, g.issued_address, g.profile_plan_id,
                   g.assignment_generation, g.window_start, g.window_end
              FROM platform.sensor_poll_grant g
              JOIN platform.sensor s
                ON s.tenant_id = g.tenant_id AND s.sensor_id = g.sensor_id
              JOIN platform.entity e
                ON e.tenant_id = g.tenant_id AND e.entity_id = g.entity_id
              JOIN platform.entity_management_endpoint ep
                ON ep.tenant_id = g.tenant_id AND ep.entity_id = g.entity_id
               AND ep.endpoint_id = g.endpoint_id
             WHERE g.tenant_id = :tenant
               AND g.status = 'ISSUED'
               AND g.window_start <= :now AND g.window_end > :now
               AND s.status = 'ACTIVE' AND s.role = 'NETWORK'
               AND e.lifecycle_state = 'ACTIVE'
               AND ep.state = 'ACTIVE'
               AND ep.address = g.issued_address
               AND ep.address_type = g.issued_address_type
               AND (s.allow_all_tenant_entities OR EXISTS (
                    SELECT 1 FROM platform.sensor_allowed_entity a
                     WHERE a.tenant_id = g.tenant_id AND a.sensor_id = g.sensor_id
                       AND a.entity_id = g.entity_id))
               AND
            """ + OWNED;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SensorControlRepository sensors;
    private final SensorPollGrantRepository grants;
    private final SensorPollGrantIssuer issuer;
    private final SecurityAuditEmitter audit;
    private final AuthorizationEvaluator evaluator = new AuthorizationEvaluator();

    @Autowired
    public LabPollAssignmentService(
            NamedParameterJdbcTemplate jdbc,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager,
            SensorControlRepository sensors,
            EntityManagementEndpointRepository endpoints,
            SecurityAuditEmitter audit,
            Environment environment) {
        requireLabEnvironment(environment);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.sensors = sensors;
        this.grants = new SensorPollGrantRepository(jdbc);
        this.issuer = new SensorPollGrantIssuer(sensors, endpoints, grants, audit);
        this.audit = audit;
    }

    static void requireLabEnvironment(Environment environment) {
        if (!"poc-lab".equals(environment.getProperty("PLATFORM_ENV", ""))) {
            throw new IllegalStateException("Lab polling requires PLATFORM_ENV=poc-lab");
        }
        List<String> profiles = new ArrayList<>(List.of(environment.getActiveProfiles()));
        profiles.addAll(List.of(environment.getDefaultProfiles()));
        profiles.addAll(List.of(environment.getProperty("spring.profiles.active", "").split(",")));
        profiles.addAll(List.of(environment.getProperty("spring.profiles.include", "").split(",")));
        for (String profile : profiles) {
            String p = profile.trim().toLowerCase(Locale.ROOT);
            if (p.equals("prod") || p.equals("production") || p.equals("prd")
                    || p.startsWith("prod-") || p.startsWith("production-")) {
                throw new IllegalStateException("Lab polling is forbidden in production profiles");
            }
        }
    }

    public Assignment publish(UUID tenant, UUID entity, JsonNode body) {
        String actor = authorize(tenant, entity, PlatformPermissions.ENTITY_UPDATE);
        Request request = parse(body);
        return tx.execute(status -> {
            lockTenant(tenant);
            List<Previous> previous = previous(tenant, entity);
            TreeSet<String> lockIds = new TreeSet<>();
            lockIds.add(request.sensorId());
            previous.forEach(p -> lockIds.add(p.sensorId()));
            for (String id : lockIds) {
                lockSensor(tenant, id);
            }
            SensorPrincipal sensor = sensors.lockPrincipalForUpdate(tenant, request.sensorId());
            if (sensor.status() != SensorLifecycleStatus.ACTIVE || sensor.role() != SensorRole.NETWORK) {
                throw invalid("Polling requires an ACTIVE NETWORK Sensor");
            }

            MapSqlParameterSource p = params(tenant).addValue("entity", entity)
                    .addValue("endpoint", request.endpointId())
                    .addValue("sensor", request.sensorId());
            List<String> lifecycle = jdbc.queryForList("""
                    SELECT lifecycle_state FROM platform.entity
                     WHERE tenant_id = :tenant AND entity_id = :entity FOR SHARE
                    """, p, String.class);
            if (lifecycle.isEmpty()) {
                throw new DomainException("ENTITY_NOT_FOUND", "Entity not found");
            }
            if (!"ACTIVE".equals(lifecycle.get(0))) {
                throw invalid("Polling requires an ACTIVE entity");
            }
            List<Map<String, Object>> endpointRows = jdbc.queryForList("""
                    SELECT state, address_type, address FROM platform.entity_management_endpoint
                     WHERE tenant_id = :tenant AND entity_id = :entity AND endpoint_id = :endpoint
                     FOR SHARE
                    """, p);
            if (endpointRows.isEmpty()) {
                throw new DomainException("MANAGEMENT_ENDPOINT_NOT_FOUND", "Management endpoint not found");
            }
            if (!"ACTIVE".equals(endpointRows.get(0).get("state"))) {
                throw invalid("Polling requires an ACTIVE management endpoint");
            }
            Object addressType = endpointRows.get(0).get("address_type");
            Object addressValue = endpointRows.get(0).get("address");
            if (request.protocol() == SensorPollGrant.Protocol.ICMP) {
                validateIcmpEndpointAddress(
                        addressType == null ? null : addressType.toString(),
                        addressValue == null ? null : addressValue.toString());
            }

            List<Assignment> current = query(tenant, " AND g.sensor_id = :sensor", request.sensorId());
            for (Assignment a : current) {
                if (a.entityId().equals(entity)
                        && a.protocol().equals(request.protocol().name())
                        && a.endpointId().equals(request.endpointId())
                        && a.port() == request.port()) {
                    return a;
                }
            }
            long others = current.stream().filter(a -> !a.entityId().equals(entity)).count();
            if (others >= MAX_ASSIGNMENTS) {
                throw new DomainException("RESOURCE_CONFLICT", "Sensor polling assignment limit reached");
            }

            for (Previous old : previous) {
                terminate(tenant, old, actor, true);
            }
            int added = 0;
            if (!sensor.allowAllTenantEntities()) {
                added = jdbc.update("""
                        INSERT INTO platform.sensor_allowed_entity (tenant_id, sensor_id, entity_id, created_at)
                        VALUES (:tenant, :sensor, :entity, clock_timestamp())
                        ON CONFLICT (tenant_id, sensor_id, entity_id) DO NOTHING
                        """, p);
            }
            Long max = jdbc.queryForObject("""
                    SELECT COALESCE(MAX(GREATEST(grant_generation, assignment_generation)), 0)
                      FROM platform.sensor_poll_grant WHERE tenant_id = :tenant
                    """, p, Long.class);
            long generation = (max == null ? 0 : max) + 1;
            if (generation > 9007199254740991L) {
                throw new DomainException("ERR_CONTROL_GENERATION_EXHAUSTED", "Polling generation exhausted");
            }
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            String planId = request.protocol() == SensorPollGrant.Protocol.ICMP
                    ? ICMP_PLAN_ID
                    : PLAN_PREFIX + request.port();
            List<String> assignmentOids = request.protocol() == SensorPollGrant.Protocol.ICMP ? List.of() : OIDS;
            SensorPollGrant grant = issuer.issue(new SensorPollGrantIssuer.IssueRequest(
                    tenant, request.sensorId(), entity, request.endpointId(),
                    request.protocol(), generation, generation,
                    planId, PLAN_VERSION,
                    now, now.plus(GRANT_DURATION), actor));
            if (added > 0) {
                afterCommit(() -> audit.emitControlEvent(
                        AuditCategory.SECURITY_ADMINISTRATION, AuditActions.SENSOR_SCOPE_REPLACE,
                        AuditOutcome.SUCCESS, tenant, "SENSOR_POLL_ENTITY_SCOPE_ADDED",
                        Map.of("sensor_id", request.sensorId(), "entity_id", entity.toString(),
                                "grant_id", grant.grantId().toString())));
            }
            return new Assignment(
                    grant.grantId(), grant.sensorId(), grant.entityId(), grant.endpointId(),
                    grant.protocol().name(), grant.issuedAddressType().name(), grant.issuedAddress(),
                    request.port(), grant.assignmentGeneration(), INTERVAL_SECONDS, assignmentOids,
                    grant.windowStart().toString(), grant.windowEnd().toString());
        });
    }

    public List<Assignment> list(UUID tenant, UUID entity) {
        authorize(tenant, entity, PlatformPermissions.ENTITY_READ);
        return tx.execute(status -> {
            Integer count = jdbc.queryForObject("""
                    SELECT count(*) FROM platform.entity
                     WHERE tenant_id = :tenant AND entity_id = :entity
                    """, params(tenant).addValue("entity", entity), Integer.class);
            if (count == null || count == 0) {
                throw new DomainException("ENTITY_NOT_FOUND", "Entity not found");
            }
            return query(tenant, " AND g.entity_id = :entity", entity);
        });
    }

    /**
     * Revokes polling grants. The entity-specific Sensor scope is retained so that
     * observations collected before revocation can still be uploaded.
     */
    public void revoke(UUID tenant, UUID entity) {
        String actor = authorize(tenant, entity, PlatformPermissions.ENTITY_UPDATE);
        tx.executeWithoutResult(status -> {
            lockTenant(tenant);
            List<Previous> previous = previous(tenant, entity);
            TreeSet<String> ids = new TreeSet<>();
            previous.forEach(p -> ids.add(p.sensorId()));
            ids.forEach(id -> lockSensor(tenant, id));
            for (Previous old : previous) {
                terminate(tenant, old, actor, false);
            }
        });
    }

    /** Caller identity must come from the verified Sensor mTLS certificate. */
    public List<Assignment> forSensor(UUID tenant, String sensor) {
        List<Assignment> result = query(tenant, " AND g.sensor_id = :sensor", sensor);
        if (result.size() > MAX_ASSIGNMENTS) {
            throw new DomainException("RESOURCE_CONFLICT", "Sensor polling assignment limit reached");
        }
        return result;
    }

    private List<Assignment> query(UUID tenant, String filter, Object value) {
        MapSqlParameterSource p = params(tenant)
                .addValue("now", utc(Instant.now()))
                .addValue("sensor", value)
                .addValue("entity", value);
        return jdbc.query(CURRENT + filter + " ORDER BY g.assignment_generation, g.grant_id", p,
                (rs, n) -> {
                    String protocol = rs.getString("protocol");
                    String planId = rs.getString("profile_plan_id");
                    boolean isIcmp = "ICMP".equals(protocol);
                    int port = isIcmp ? 0 : Integer.parseInt(planId.substring(PLAN_PREFIX.length()));
                    List<String> oids = isIcmp ? List.of() : OIDS;
                    return new Assignment(
                            rs.getObject("grant_id", UUID.class),
                            rs.getString("sensor_id"),
                            rs.getObject("entity_id", UUID.class),
                            rs.getObject("endpoint_id", UUID.class),
                            protocol,
                            rs.getString("issued_address_type"),
                            rs.getString("issued_address"),
                            port,
                            rs.getLong("assignment_generation"),
                            INTERVAL_SECONDS,
                            oids,
                            rs.getObject("window_start", OffsetDateTime.class).toInstant().toString(),
                            rs.getObject("window_end", OffsetDateTime.class).toInstant().toString());
                });
    }

    private void lockTenant(UUID tenant) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))",
                Map.of("key", "stage1-lab-polling:" + tenant), rs -> {
                    // The lock is held until the transaction ends.
                });
    }

    private void lockSensor(UUID tenant, String sensor) {
        List<String> found = jdbc.queryForList("""
                SELECT sensor_id FROM platform.sensor
                 WHERE tenant_id = :tenant AND sensor_id = :sensor FOR UPDATE
                """, params(tenant).addValue("sensor", sensor), String.class);
        if (found.isEmpty()) {
            throw new DomainException("SENSOR_NOT_FOUND", "Sensor not found");
        }
    }

    private List<Previous> previous(UUID tenant, UUID entity) {
        return jdbc.query("""
                SELECT g.grant_id, g.sensor_id, g.issued_at
                  FROM platform.sensor_poll_grant g
                 WHERE g.tenant_id = :tenant AND g.entity_id = :entity
                   AND g.status = 'ISSUED' AND
                """ + OWNED + " ORDER BY g.sensor_id, g.grant_id",
                params(tenant).addValue("entity", entity),
                (rs, n) -> new Previous(
                        rs.getObject("grant_id", UUID.class),
                        rs.getString("sensor_id"),
                        rs.getObject("issued_at", OffsetDateTime.class).toInstant()));
    }

    private void terminate(UUID tenant, Previous old, String actor, boolean superseded) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (now.isBefore(old.issuedAt())) {
            now = old.issuedAt();
        }
        grants.terminate(tenant, old.sensorId(), old.grantId(), new SensorPollGrantRepository.Termination(
                superseded ? SensorPollGrant.Status.SUPERSEDED : SensorPollGrant.Status.REVOKED,
                now, actor,
                superseded ? SensorPollGrant.RevocationClass.SUPERSEDED : SensorPollGrant.RevocationClass.ROUTINE,
                superseded ? "Lab polling assignment replaced" : "Lab polling assignment removed"));
        afterCommit(() -> audit.emitControlEvent(
                AuditCategory.SECURITY_ADMINISTRATION, AuditActions.SENSOR_CONTROL_DESIRED_SET,
                AuditOutcome.SUCCESS, tenant,
                superseded ? "SENSOR_POLL_ASSIGNMENT_SUPERSEDED" : "SENSOR_POLL_ASSIGNMENT_REVOKED",
                Map.of("sensor_id", old.sensorId(), "grant_id", old.grantId().toString())));
    }

    private String authorize(UUID tenant, UUID entity, Permission permission) {
        PrincipalContext principal = PlatformSecurityContext.requirePrincipal();
        if (tenant == null || entity == null
                || !evaluator.authorize(principal,
                        new AuthorizationRequest(tenant, permission, ResourceType.ENTITY, entity)).allowed()) {
            throw new UnauthorizedAccessException("NOT_FOUND", "Not found", 404);
        }
        return principal.subjectId();
    }

    static Request parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("Polling assignment must be a JSON object");
        }
        Set<String> allowed = Set.of("sensorId", "endpointId", "protocol", "port");
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            if (!allowed.contains(names.next())) {
                throw invalid("Unknown polling assignment field");
            }
        }
        String sensor = text(body, "sensorId");
        if (sensor.isBlank() || sensor.length() > 128 || !sensor.equals(sensor.trim())) {
            throw invalid("sensorId is invalid");
        }
        String endpointText = text(body, "endpointId");
        UUID endpoint;
        try {
            endpoint = UUID.fromString(endpointText);
            if (!endpoint.toString().equalsIgnoreCase(endpointText)) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException ex) {
            throw invalid("endpointId is invalid");
        }
        String protocolText = text(body, "protocol");
        SensorPollGrant.Protocol protocol;
        int port;
        switch (protocolText) {
            case "SNMP" -> {
                protocol = SensorPollGrant.Protocol.SNMP;
                port = 161;
                if (body.has("port")) {
                    JsonNode value = body.get("port");
                    if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                        throw invalid("port must be an integer between 1 and 65535");
                    }
                    port = value.intValue();
                    if (port < 1 || port > 65535) {
                        throw invalid("port must be an integer between 1 and 65535");
                    }
                }
            }
            case "ICMP" -> {
                protocol = SensorPollGrant.Protocol.ICMP;
                port = 0;
                if (body.has("port")) {
                    JsonNode value = body.get("port");
                    if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() != 0) {
                        throw invalid("ICMP polling assignments do not use port");
                    }
                }
            }
            default -> throw invalid("Only SNMP or ICMP polling assignments are supported");
        }
        return new Request(sensor, endpoint, protocol, port);
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual()) {
            throw invalid(field + " is required and must be a string");
        }
        return value.textValue();
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private static DomainException invalid(String message) {
        return new DomainException("VALIDATION_FAILED", message);
    }

    private static void validateIcmpEndpointAddress(String addressType, String rawAddress) {
        ManagementEndpointAddressType parsedType;
        if ("IPV4".equals(addressType)) {
            parsedType = ManagementEndpointAddressType.IPV4;
        } else if ("IPV6".equals(addressType)) {
            parsedType = ManagementEndpointAddressType.IPV6;
        } else {
            throw invalid("ICMP polling requires an IPV4 or IPV6 management endpoint");
        }
        String normalized = ManagementEndpointAddressValidator.normalizeAndValidate(parsedType, rawAddress).address();
        InetAddress ip;
        try {
            ip = InetAddress.getByName(normalized);
        } catch (Exception ex) {
            throw invalid("ICMP polling target address is invalid");
        }
        boolean familyMatch = (parsedType == ManagementEndpointAddressType.IPV4 && ip instanceof Inet4Address)
                || (parsedType == ManagementEndpointAddressType.IPV6 && ip instanceof Inet6Address);
        if (!familyMatch) {
            throw invalid("ICMP polling target address family mismatch");
        }
        if (ip.isAnyLocalAddress()
                || ip.isLoopbackAddress()
                || ip.isLinkLocalAddress()
                || ip.isMulticastAddress()) {
            throw invalid("ICMP polling target address is prohibited");
        }
    }

    private static MapSqlParameterSource params(UUID tenant) {
        return new MapSqlParameterSource("tenant", tenant);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    record Request(String sensorId, UUID endpointId, SensorPollGrant.Protocol protocol, int port) {}

    private record Previous(UUID grantId, String sensorId, Instant issuedAt) {}

    public record Assignment(
            UUID grantId, String sensorId, UUID entityId, UUID endpointId,
            String protocol, String addressType, String address, int port,
            long assignmentVersion, int intervalSeconds, List<String> oids,
            String windowStart, String windowEnd) {}
}
