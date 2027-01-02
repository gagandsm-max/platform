package com.platform.core.domain.polling;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityManagementEndpoint;
import com.platform.core.domain.inventory.EntityManagementEndpointService;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.inventory.ManagementEndpointAddressType;
import com.platform.core.domain.inventory.ManagementEndpointAddressValidator;
import com.platform.core.domain.inventory.ManagementEndpointState;
import com.platform.core.domain.polling.SnmpCredentialProfileService.UnsealedSnmpCredential;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.audit.AuditAction;
import com.platform.core.security.authorization.AuthorizationEvaluator;
import com.platform.core.security.authorization.AuthorizationRequest;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceType;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.sensorcontrol.SensorLifecycleStatus;
import com.platform.core.sensorcontrol.SensorPrincipal;
import com.platform.core.sensorcontrol.SensorRole;
import com.platform.core.sensorcontrol.pollgrant.SensorPollGrant;
import com.platform.core.sensorcontrol.pollgrant.SensorPollGrantIssuer;
import com.platform.core.sensorcontrol.pollgrant.SensorPollGrantRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Tenant-authorized polling device configuration and Sensor grant lifecycle.
 * Reuses EntityService, EntityManagementEndpointService, V015 sensor_poll_grant,
 * and SensorPollGrantIssuer without relaxing mTLS or tenant isolation.
 */
@Service
public class DevicePollingService {

    public static final String PLAN_VERSION = "prod-poll-v1";
    private static final String SNMP_PLAN_PREFIX = "prod-snmp-v1-port-";
    private static final String ICMP_PLAN_ID = "prod-icmp-v1";
    private static final Duration GRANT_DURATION = Duration.ofDays(365);
    private static final int MIN_INTERVAL_SECONDS = 10;
    private static final int MAX_INTERVAL_SECONDS = 86_400;
    private static final int DEFAULT_INTERVAL_SECONDS = 30;
    private static final int DEFAULT_SNMP_PORT = 161;
    /** 500 devices, each with an SNMP and a companion ICMP assignment. The Sensor enforces the same bound. */
    static final int MAX_ASSIGNMENTS_PER_SENSOR = 1000;
    private static final AuthorizationEvaluator EVALUATOR = new AuthorizationEvaluator();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DevicePollingService.class);
    private static final long MAX_SAFE_GENERATION = 9007199254740991L;
    private static final Pattern IPV4_SHAPE = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    public static final List<String> SNMP_OIDS = List.of(
            ".1.3.6.1.2.1.2.2.1.8.1",
            ".1.3.6.1.2.1.31.1.1.1.6.1",
            ".1.3.6.1.2.1.31.1.1.1.10.1",
            ".1.3.6.1.2.1.25.3.3.1.2",
            ".1.3.6.1.2.1.25.2.3.1.2",
            ".1.3.6.1.2.1.25.2.3.1.5",
            ".1.3.6.1.2.1.25.2.3.1.6");

    public record PollDeviceSummary(
            UUID entityId,
            UUID tenantId,
            String displayName,
            String entityType,
            UUID endpointId,
            String addressType,
            String address,
            String sensorId,
            String protocol,
            int snmpPort,
            int intervalSeconds,
            UUID credentialProfileId,
            String credentialDisplayName,
            String credentialType,
            boolean enabled,
            boolean icmpEnabled,
            UUID activeGrantId,
            UUID activeIcmpGrantId,
            Long assignmentGeneration,
            Instant updatedAt
    ) {
    }

    public record UpsertPollDeviceCommand(
            String displayName,
            String entityType,
            String address,
            String addressType,
            String sensorId,
            String protocol,
            Integer snmpPort,
            Integer intervalSeconds,
            UUID credentialProfileId,
            Boolean enabled,
            Boolean icmpEnabled
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SensorSnmpCredentials(
            String version,
            String community,
            String username,
            String securityLevel,
            String authProtocol,
            String authPassword,
            String privProtocol,
            String privPassword
    ) {
        @Override
        public String toString() {
            return "SensorSnmpCredentials{version=" + version + ", secret=[REDACTED]}";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SensorPollAssignment(
            UUID grantId,
            String sensorId,
            UUID entityId,
            UUID endpointId,
            String protocol,
            String addressType,
            String address,
            int port,
            long assignmentVersion,
            int intervalSeconds,
            List<String> oids,
            String windowStart,
            String windowEnd,
            SensorSnmpCredentials snmpCredentials
    ) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EntityService entityService;
    private final EntityManagementEndpointService endpointService;
    private final SensorControlRepository sensors;
    private final SnmpCredentialProfileService credentials;
    private final SensorPollGrantRepository grants;
    private final SensorPollGrantIssuer issuer;
    private final SecurityAuditEmitter audit;

    @Autowired
    public DevicePollingService(
            NamedParameterJdbcTemplate jdbc,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager,
            EntityService entityService,
            EntityManagementEndpointService endpointService,
            EntityManagementEndpointRepository endpointRepo,
            SensorControlRepository sensors,
            SnmpCredentialProfileService credentials,
            SecurityAuditEmitter audit
    ) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.tx = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.entityService = Objects.requireNonNull(entityService, "entityService");
        this.endpointService = Objects.requireNonNull(endpointService, "endpointService");
        this.sensors = Objects.requireNonNull(sensors, "sensors");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.grants = new SensorPollGrantRepository(jdbc);
        this.issuer = new SensorPollGrantIssuer(sensors, endpointRepo, grants, audit);
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public List<PollDeviceSummary> list(UUID tenantId) {
        return tx.execute(status -> querySummaries(tenantId, null));
    }

    public PollDeviceSummary createDevice(UUID tenantId, UpsertPollDeviceCommand command) {
        ValidatedCommand validated = validateCommand(command, true);
        if ("SNMP".equals(validated.protocol())) {
            requireCredentialUse(tenantId, validated.credentialProfileId());
        }
        String actor = currentActor();
        return tx.execute(status -> {
            lockTenant(tenantId);
            Entity created = entityService.create(
                    tenantId,
                    validated.entityType(),
                    validated.displayName(),
                    null,
                    null,
                    LifecycleState.ACTIVE,
                    null,
                    null,
                    null,
                    null,
                    null,
                    actor,
                    null);
            EntityManagementEndpoint endpoint = resolveOrCreatePrimaryEndpoint(
                    tenantId, created.entityId(), validated.address().type(), validated.address().address());
            upsertConfigAndGrant(tenantId, created.entityId(), endpoint.endpointId(), validated, actor);
            return requireSummary(tenantId, created.entityId());
        });
    }

    public PollDeviceSummary editDevice(UUID tenantId, UUID entityId, UpsertPollDeviceCommand command) {
        ValidatedCommand validated = validateCommand(command, false);
        String actor = currentActor();
        return tx.execute(status -> {
            lockTenant(tenantId);
            Entity existing = entityService.get(tenantId, entityId);
            if (validated.displayName() != null || validated.entityType() != null) {
                entityService.update(
                        tenantId,
                        entityId,
                        validated.entityType(),
                        validated.displayName(),
                        null,
                        null,
                        existing.lifecycleState(),
                        null,
                        false,
                        null,
                        null,
                        false,
                        null,
                        null,
                        null);
            }
            PollConfigRow currentConfig = findConfig(tenantId, entityId)
                    .orElseThrow(() -> new DomainException("ENTITY_NOT_FOUND", "Polling device not found"));
            // Any edit of an SNMP device can direct its credential, so the caller must be allowed to use it.
            String requested = validated.protocol() != null ? validated.protocol() : currentConfig.protocol();
            if ("SNMP".equals(requested)) {
                UUID used = validated.credentialProfileId() != null
                        ? validated.credentialProfileId() : currentConfig.credentialProfileId();
                if (used != null) {
                    requireCredentialUse(tenantId, used);
                }
            }

            ManagementEndpointAddressValidator.NormalizedAddress addr = validated.address();
            UUID endpointId = currentConfig.endpointId();
            if (addr != null) {
                EntityManagementEndpoint ep = resolveOrCreatePrimaryEndpoint(
                        tenantId, entityId, addr.type(), addr.address());
                endpointId = ep.endpointId();
            }

            String sensorId = validated.sensorId() != null ? validated.sensorId() : currentConfig.sensorId();
            String protocol = validated.protocol() != null ? validated.protocol() : currentConfig.protocol();
            int port = validated.snmpPort() != null ? validated.snmpPort() : currentConfig.snmpPort();
            int interval = validated.intervalSeconds() != null ? validated.intervalSeconds() : currentConfig.intervalSeconds();
            UUID credId = "ICMP".equals(protocol)
                    ? null
                    : (validated.credentialProfileId() != null
                        ? validated.credentialProfileId()
                        : currentConfig.credentialProfileId());
            if ("SNMP".equals(protocol) && credId == null) {
                throw new DomainException("VALIDATION_FAILED", "credentialProfileId is required for SNMP polling");
            }
            boolean enabled = validated.enabled() != null ? validated.enabled() : currentConfig.enabled();
            boolean icmpEnabled = "ICMP".equals(protocol)
                    ? true
                    : (validated.icmpEnabled() != null ? validated.icmpEnabled() : currentConfig.icmpEnabled());

            ValidatedCommand merged = new ValidatedCommand(
                    existing.displayName(),
                    existing.entityType(),
                    addr,
                    sensorId,
                    protocol,
                    port,
                    interval,
                    credId,
                    enabled,
                    icmpEnabled);
            upsertConfigAndGrant(tenantId, entityId, endpointId, merged, actor);
            return requireSummary(tenantId, entityId);
        });
    }

    public PollDeviceSummary setEnabled(UUID tenantId, UUID entityId, boolean enabled) {
        String actor = currentActor();
        return tx.execute(status -> {
            lockTenant(tenantId);
            entityService.get(tenantId, entityId);
            PollConfigRow currentConfig = findConfig(tenantId, entityId)
                    .orElseThrow(() -> new DomainException("ENTITY_NOT_FOUND", "Polling device not found"));
            if (enabled && "SNMP".equals(currentConfig.protocol())) {
                requireCredentialUse(tenantId, currentConfig.credentialProfileId());
            }
            ValidatedCommand cmd = new ValidatedCommand(
                    null,
                    null,
                    null,
                    currentConfig.sensorId(),
                    currentConfig.protocol(),
                    currentConfig.snmpPort(),
                    currentConfig.intervalSeconds(),
                    currentConfig.credentialProfileId(),
                    enabled,
                    currentConfig.icmpEnabled());
            upsertConfigAndGrant(tenantId, entityId, currentConfig.endpointId(), cmd, actor);
            return requireSummary(tenantId, entityId);
        });
    }

    /**
     * Reads active production polling grants for a single mTLS-authenticated Sensor,
     * unsealing SNMP secrets in memory only.
     */
    public List<SensorPollAssignment> forSensor(UUID tenantId, String sensorId) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        List<ActiveSensorGrantRow> rows = jdbc.query("""
                SELECT g.grant_id, g.sensor_id, g.entity_id, g.endpoint_id, g.protocol,
                       g.issued_address_type, g.issued_address, g.assignment_generation,
                       g.window_start, g.window_end,
                       cfg.snmp_port, cfg.interval_seconds, cfg.credential_profile_id
                  FROM platform.sensor_poll_grant g
                  JOIN platform.poll_device_config cfg
                    ON cfg.tenant_id = g.tenant_id
                   AND cfg.entity_id = g.entity_id
                   AND cfg.endpoint_id = g.endpoint_id
                   AND cfg.sensor_id = g.sensor_id
                   AND cfg.enabled = TRUE
                   AND (g.protocol = 'SNMP' OR cfg.icmp_enabled = TRUE)
                  JOIN platform.sensor s
                    ON s.tenant_id = g.tenant_id AND s.sensor_id = g.sensor_id
                  JOIN platform.entity e
                    ON e.tenant_id = g.tenant_id AND e.entity_id = g.entity_id
                  JOIN platform.entity_management_endpoint ep
                    ON ep.tenant_id = g.tenant_id AND ep.entity_id = g.entity_id
                   AND ep.endpoint_id = g.endpoint_id
                 WHERE g.tenant_id = :tenant
                   AND g.sensor_id = :sensor
                   AND g.status = 'ISSUED'
                   AND g.profile_plan_version = :planVersion
                   AND s.status = 'ACTIVE'
                   AND s.role IN ('NETWORK', 'COMBINED')
                   AND e.lifecycle_state = 'ACTIVE'
                   AND ep.state = 'ACTIVE'
                   AND ep.address = g.issued_address
                   AND ep.address_type = g.issued_address_type
                   AND (s.allow_all_tenant_entities OR EXISTS (
                        SELECT 1 FROM platform.sensor_allowed_entity a
                         WHERE a.tenant_id = g.tenant_id AND a.sensor_id = g.sensor_id
                           AND a.entity_id = g.entity_id))
                   AND g.window_start <= :now
                   AND g.window_end > :now
                 ORDER BY g.assignment_generation, g.grant_id
                """,
                new MapSqlParameterSource("tenant", tenantId)
                        .addValue("sensor", sensorId)
                        .addValue("planVersion", PLAN_VERSION)
                        .addValue("now", Timestamp.from(now)),
                (rs, n) -> new ActiveSensorGrantRow(
                        rs.getObject("grant_id", UUID.class),
                        rs.getString("sensor_id"),
                        rs.getObject("entity_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("protocol"),
                        rs.getString("issued_address_type"),
                        rs.getString("issued_address"),
                        rs.getInt("snmp_port"),
                        rs.getLong("assignment_generation"),
                        rs.getInt("interval_seconds"),
                        rs.getObject("credential_profile_id", UUID.class),
                        rs.getObject("window_start", OffsetDateTime.class).toInstant(),
                        rs.getObject("window_end", OffsetDateTime.class).toInstant()));

        // Each profile is opened once per response. An unreadable one skips only its own devices.
        Map<UUID, Optional<SensorSnmpCredentials>> opened = new java.util.HashMap<>();
        List<SensorPollAssignment> out = new java.util.ArrayList<>(rows.size());
        for (ActiveSensorGrantRow row : rows) {
            boolean isIcmp = "ICMP".equals(row.protocol());
            SensorSnmpCredentials snmpCreds = null;
            if (!isIcmp) {
                snmpCreds = opened.computeIfAbsent(row.credentialProfileId(),
                        id -> openForSensor(tenantId, id)).orElse(null);
                if (snmpCreds == null) {
                    continue;
                }
            }
            out.add(new SensorPollAssignment(
                    row.grantId(),
                    row.sensorId(),
                    row.entityId(),
                    row.endpointId(),
                    row.protocol(),
                    row.addressType(),
                    row.address(),
                    isIcmp ? 0 : row.snmpPort(),
                    row.assignmentGeneration(),
                    row.intervalSeconds(),
                    isIcmp ? List.of() : SNMP_OIDS,
                    row.windowStart().toString(),
                    row.windowEnd().toString(),
                    snmpCreds));
        }
        return List.copyOf(out);
    }

    private Optional<SensorSnmpCredentials> openForSensor(UUID tenantId, UUID profileId) {
        try {
            Optional<UnsealedSnmpCredential> opened = credentials.unsealForSensor(tenantId, profileId);
            if (opened.isEmpty()) {
                LOG.warn("event_code=POLL_CREDENTIAL_UNAVAILABLE credential_profile_id={}", profileId);
            }
            return opened.map(u -> new SensorSnmpCredentials(u.version(), u.community(), u.username(),
                    u.securityLevel(), u.authProtocol(), u.authPassword(), u.privProtocol(), u.privPassword()));
        } catch (DomainException ex) {
            LOG.warn("event_code=POLL_CREDENTIAL_UNAVAILABLE credential_profile_id={} code={}",
                    profileId, ex.getCode());
            return Optional.empty();
        }
    }

    /** Fails closed without an authenticated caller holding credential.use on this profile. */
    private void requireCredentialUse(UUID tenantId, UUID profileId) {
        PrincipalContext principal = PlatformSecurityContext.requirePrincipal();
        if (!EVALUATOR.authorize(principal, new AuthorizationRequest(
                tenantId, PlatformPermissions.CREDENTIAL_USE, ResourceType.CREDENTIAL, profileId)).allowed()) {
            auditAs(audit, principal.subjectId(), AuditActions.CREDENTIAL_USE, AuditOutcome.DENIED, tenantId,
                    "SNMP_CREDENTIAL_USE_DENIED", Map.of("credential_profile_id", profileId.toString()));
            throw new DomainException("CREDENTIAL_USE_DENIED",
                    "Permission to use this SNMP credential is required");
        }
    }

    static void auditAs(SecurityAuditEmitter audit, String actor, AuditAction action, AuditOutcome outcome,
                        UUID tenantId, String reason, Map<String, String> metadata) {
        UUID subject;
        try {
            subject = UUID.fromString(actor);
        } catch (IllegalArgumentException ex) {
            audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, action, outcome, tenantId, reason, metadata);
            return;
        }
        audit.emitUserEvent(AuditCategory.SECURITY_ADMINISTRATION, action, outcome, subject, tenantId, reason, metadata);
    }

    private void upsertConfigAndGrant(
            UUID tenantId,
            UUID entityId,
            UUID endpointId,
            ValidatedCommand cmd,
            String actor
    ) {
        SensorPrincipal sensor = sensors.lockPrincipalForShare(tenantId, cmd.sensorId());
        // A device on a Sensor that is no longer active can still be switched off.
        if (cmd.enabled() && sensor.status() != SensorLifecycleStatus.ACTIVE) {
            throw new DomainException("SENSOR_NOT_ACTIVE", "Target Sensor must be ACTIVE");
        }
        if ("SNMP".equals(cmd.protocol())) {
            if (sensor.role() != SensorRole.NETWORK && sensor.role() != SensorRole.COMBINED) {
                throw new DomainException("VALIDATION_FAILED",
                        "Assigned Sensor role must be NETWORK or COMBINED for SNMP polling");
            }
            if (!credentials.existsSnmpProfile(tenantId, cmd.credentialProfileId())) {
                throw new DomainException("CREDENTIAL_PROFILE_NOT_FOUND", "SNMP credential profile not found");
            }
        } else if (sensor.role() != SensorRole.NETWORK && sensor.role() != SensorRole.COMBINED) {
            throw new DomainException("VALIDATION_FAILED", "Assigned Sensor role cannot execute ICMP polling");
        }

        List<PreviousGrant> previous = findPreviousGrants(tenantId, entityId);
        TreeSet<String> sensorIdsToLock = new TreeSet<>();
        sensorIdsToLock.add(cmd.sensorId());
        previous.forEach(p -> sensorIdsToLock.add(p.sensorId()));
        sensorIdsToLock.forEach(id -> lockSensor(tenantId, id));

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        jdbc.update("""
                INSERT INTO platform.poll_device_config (
                    tenant_id, entity_id, endpoint_id, sensor_id, protocol,
                    snmp_port, interval_seconds, credential_profile_id, icmp_enabled, enabled,
                    updated_by, updated_at
                ) VALUES (
                    :tenant, :entity, :endpoint, :sensor, :protocol,
                    :port, :interval, :credId, :icmpEnabled, :enabled,
                    :actor, :updatedAt
                )
                ON CONFLICT (tenant_id, entity_id) DO UPDATE SET
                    endpoint_id = EXCLUDED.endpoint_id,
                    sensor_id = EXCLUDED.sensor_id,
                    protocol = EXCLUDED.protocol,
                    snmp_port = EXCLUDED.snmp_port,
                    interval_seconds = EXCLUDED.interval_seconds,
                    credential_profile_id = EXCLUDED.credential_profile_id,
                    icmp_enabled = EXCLUDED.icmp_enabled,
                    enabled = EXCLUDED.enabled,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = EXCLUDED.updated_at
                """,
                new MapSqlParameterSource("tenant", tenantId)
                        .addValue("entity", entityId)
                        .addValue("endpoint", endpointId)
                        .addValue("sensor", cmd.sensorId())
                        .addValue("protocol", cmd.protocol())
                        .addValue("port", cmd.snmpPort())
                        .addValue("interval", cmd.intervalSeconds())
                        .addValue("credId", cmd.credentialProfileId())
                        .addValue("icmpEnabled", cmd.icmpEnabled())
                        .addValue("enabled", cmd.enabled())
                        .addValue("actor", actor)
                        .addValue("updatedAt", Timestamp.from(now)));

        for (PreviousGrant old : previous) {
            terminateGrant(tenantId, old, actor, cmd.enabled());
        }

        if ("SNMP".equals(cmd.protocol())) {
            Map<String, String> bound = Map.of("entity_id", entityId.toString(),
                    "endpoint_id", endpointId.toString(), "sensor_id", cmd.sensorId(),
                    "credential_profile_id", cmd.credentialProfileId().toString(),
                    "snmp_port", Integer.toString(cmd.snmpPort()), "enabled", Boolean.toString(cmd.enabled()));
            afterCommit(() -> auditAs(audit, actor, AuditActions.CREDENTIAL_USE, AuditOutcome.SUCCESS, tenantId,
                    "SNMP_CREDENTIAL_BOUND", bound));
        }

        if (!cmd.enabled()) {
            return;
        }

        boolean issueCompanionIcmp = "SNMP".equals(cmd.protocol()) && Boolean.TRUE.equals(cmd.icmpEnabled());
        int grantsToIssue = issueCompanionIcmp ? 2 : 1;
        long activeForTarget = countActiveForSensor(tenantId, cmd.sensorId());
        if (activeForTarget + grantsToIssue > MAX_ASSIGNMENTS_PER_SENSOR) {
            throw new DomainException("RESOURCE_CONFLICT", "Sensor polling assignment limit reached");
        }

        int addedScope = 0;
        if (!sensor.allowAllTenantEntities()) {
            addedScope = jdbc.update("""
                    INSERT INTO platform.sensor_allowed_entity (tenant_id, sensor_id, entity_id, created_at)
                    VALUES (:tenant, :sensor, :entity, clock_timestamp())
                    ON CONFLICT (tenant_id, sensor_id, entity_id) DO NOTHING
                    """,
                    new MapSqlParameterSource("tenant", tenantId)
                            .addValue("sensor", cmd.sensorId())
                            .addValue("entity", entityId));
        }

        Long maxGen = jdbc.queryForObject("""
                SELECT COALESCE(MAX(GREATEST(grant_generation, assignment_generation)), 0)
                  FROM platform.sensor_poll_grant
                 WHERE tenant_id = :tenant
                """,
                new MapSqlParameterSource("tenant", tenantId),
                Long.class);
        long generation = (maxGen == null ? 0 : maxGen) + 1;
        if (generation + grantsToIssue - 1 > MAX_SAFE_GENERATION) {
            throw new DomainException("ERR_CONTROL_GENERATION_EXHAUSTED", "Polling generation exhausted");
        }

        SensorPollGrant.Protocol grantProto = "ICMP".equals(cmd.protocol())
                ? SensorPollGrant.Protocol.ICMP
                : SensorPollGrant.Protocol.SNMP;
        String planId = grantProto == SensorPollGrant.Protocol.ICMP
                ? ICMP_PLAN_ID
                : SNMP_PLAN_PREFIX + cmd.snmpPort();

        SensorPollGrant grant = issuer.issue(new SensorPollGrantIssuer.IssueRequest(
                tenantId,
                cmd.sensorId(),
                entityId,
                endpointId,
                grantProto,
                generation,
                generation,
                planId,
                PLAN_VERSION,
                now.minusSeconds(5),
                now.plus(GRANT_DURATION),
                actor));

        if (issueCompanionIcmp) {
            issuer.issue(new SensorPollGrantIssuer.IssueRequest(
                    tenantId,
                    cmd.sensorId(),
                    entityId,
                    endpointId,
                    SensorPollGrant.Protocol.ICMP,
                    generation + 1,
                    generation + 1,
                    ICMP_PLAN_ID,
                    PLAN_VERSION,
                    now.minusSeconds(5),
                    now.plus(GRANT_DURATION),
                    actor));
        }

        if (addedScope > 0) {
            afterCommit(() -> audit.emitControlEvent(
                    AuditCategory.SECURITY_ADMINISTRATION,
                    AuditActions.SENSOR_SCOPE_REPLACE,
                    AuditOutcome.SUCCESS,
                    tenantId,
                    "SENSOR_POLL_ENTITY_SCOPE_ADDED",
                    Map.of(
                            "sensor_id", cmd.sensorId(),
                            "entity_id", entityId.toString(),
                            "grant_id", grant.grantId().toString())));
        }
    }

    private EntityManagementEndpoint resolveOrCreatePrimaryEndpoint(
            UUID tenantId,
            UUID entityId,
            ManagementEndpointAddressType type,
            String address
    ) {
        List<EntityManagementEndpoint> existing = endpointService.list(tenantId, entityId);
        for (EntityManagementEndpoint ep : existing) {
            if (ep.addressType() == type && ep.address().equals(address)) {
                if (ep.state() == ManagementEndpointState.ACTIVE && ep.primary()) {
                    return ep;
                }
                return endpointService.updateState(
                        tenantId, entityId, ep.endpointId(), ManagementEndpointState.ACTIVE, true);
            }
        }
        return endpointService.createManual(tenantId, entityId, type, address, true);
    }

    private List<PollDeviceSummary> querySummaries(UUID tenantId, UUID entityFilter) {
        String filterClause = entityFilter == null ? "" : " AND cfg.entity_id = :entityId ";
        MapSqlParameterSource params = new MapSqlParameterSource("tenant", tenantId)
                .addValue("planVersion", PLAN_VERSION);
        if (entityFilter != null) {
            params.addValue("entityId", entityFilter);
        }
        return jdbc.query("""
                SELECT cfg.entity_id, cfg.tenant_id, e.display_name, e.entity_type,
                       cfg.endpoint_id, ep.address_type, ep.address,
                       cfg.sensor_id, cfg.protocol, cfg.snmp_port, cfg.interval_seconds,
                       cfg.credential_profile_id, cp.display_name AS cred_display_name,
                       cp.profile_type AS cred_type, cfg.enabled, cfg.icmp_enabled,
                       g.grant_id, g_icmp.grant_id AS icmp_grant_id,
                       COALESCE(g_icmp.assignment_generation, g.assignment_generation) AS assignment_generation,
                       cfg.updated_at
                  FROM platform.poll_device_config cfg
                  JOIN platform.entity e
                    ON e.tenant_id = cfg.tenant_id AND e.entity_id = cfg.entity_id
                  JOIN platform.entity_management_endpoint ep
                    ON ep.tenant_id = cfg.tenant_id AND ep.entity_id = cfg.entity_id
                   AND ep.endpoint_id = cfg.endpoint_id
                  LEFT JOIN platform.credential_profile cp
                    ON cp.tenant_id = cfg.tenant_id AND cp.profile_id = cfg.credential_profile_id
                  LEFT JOIN LATERAL (
                      SELECT grant_id, assignment_generation
                        FROM platform.sensor_poll_grant spg
                       WHERE spg.tenant_id = cfg.tenant_id
                         AND spg.entity_id = cfg.entity_id
                         AND spg.protocol = cfg.protocol
                         AND spg.status = 'ISSUED'
                         AND spg.profile_plan_version = :planVersion
                       ORDER BY spg.assignment_generation DESC
                       LIMIT 1
                  ) g ON TRUE
                  LEFT JOIN LATERAL (
                      SELECT grant_id, assignment_generation
                        FROM platform.sensor_poll_grant spg
                       WHERE spg.tenant_id = cfg.tenant_id
                         AND spg.entity_id = cfg.entity_id
                         AND spg.protocol = 'ICMP'
                         AND spg.status = 'ISSUED'
                         AND spg.profile_plan_version = :planVersion
                       ORDER BY spg.assignment_generation DESC
                       LIMIT 1
                  ) g_icmp ON TRUE
                 WHERE cfg.tenant_id = :tenant
                """ + filterClause + " ORDER BY e.display_name, cfg.entity_id",
                params,
                (rs, n) -> new PollDeviceSummary(
                        rs.getObject("entity_id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("display_name"),
                        rs.getString("entity_type"),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("address_type"),
                        rs.getString("address"),
                        rs.getString("sensor_id"),
                        rs.getString("protocol"),
                        rs.getInt("snmp_port"),
                        rs.getInt("interval_seconds"),
                        rs.getObject("credential_profile_id", UUID.class),
                        rs.getString("cred_display_name"),
                        rs.getString("cred_type"),
                        rs.getBoolean("enabled"),
                        rs.getBoolean("icmp_enabled"),
                        rs.getObject("grant_id", UUID.class),
                        rs.getObject("icmp_grant_id", UUID.class),
                        rs.getObject("assignment_generation", Long.class),
                        rs.getTimestamp("updated_at").toInstant()));
    }

    private PollDeviceSummary requireSummary(UUID tenantId, UUID entityId) {
        return querySummaries(tenantId, entityId).stream()
                .findFirst()
                .orElseThrow(() -> new DomainException("ENTITY_NOT_FOUND", "Polling device not found"));
    }

    private Optional<PollConfigRow> findConfig(UUID tenantId, UUID entityId) {
        return jdbc.query("""
                SELECT endpoint_id, sensor_id, protocol, snmp_port, interval_seconds,
                       credential_profile_id, icmp_enabled, enabled
                  FROM platform.poll_device_config
                 WHERE tenant_id = :tenant AND entity_id = :entity
                """,
                new MapSqlParameterSource("tenant", tenantId).addValue("entity", entityId),
                (rs, n) -> new PollConfigRow(
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("sensor_id"),
                        rs.getString("protocol"),
                        rs.getInt("snmp_port"),
                        rs.getInt("interval_seconds"),
                        rs.getObject("credential_profile_id", UUID.class),
                        rs.getBoolean("icmp_enabled"),
                        rs.getBoolean("enabled"))).stream().findFirst();
    }

    private long countActiveForSensor(UUID tenantId, String sensorId) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM platform.sensor_poll_grant
                 WHERE tenant_id = :tenant
                   AND sensor_id = :sensor
                   AND status = 'ISSUED'
                   AND profile_plan_version = :planVersion
                """,
                new MapSqlParameterSource("tenant", tenantId)
                        .addValue("sensor", sensorId)
                        .addValue("planVersion", PLAN_VERSION),
                Long.class);
        return count == null ? 0 : count;
    }

    private List<PreviousGrant> findPreviousGrants(UUID tenantId, UUID entityId) {
        return jdbc.query("""
                SELECT grant_id, sensor_id, issued_at
                  FROM platform.sensor_poll_grant
                 WHERE tenant_id = :tenant
                   AND entity_id = :entity
                   AND status = 'ISSUED'
                   AND profile_plan_version = :planVersion
                 ORDER BY sensor_id, grant_id
                """,
                new MapSqlParameterSource("tenant", tenantId)
                        .addValue("entity", entityId)
                        .addValue("planVersion", PLAN_VERSION),
                (rs, n) -> new PreviousGrant(
                        rs.getObject("grant_id", UUID.class),
                        rs.getString("sensor_id"),
                        rs.getObject("issued_at", OffsetDateTime.class).toInstant()));
    }

    private void terminateGrant(UUID tenantId, PreviousGrant old, String actor, boolean superseded) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (now.isBefore(old.issuedAt())) {
            now = old.issuedAt();
        }
        grants.terminate(
                tenantId,
                old.sensorId(),
                old.grantId(),
                new SensorPollGrantRepository.Termination(
                        superseded ? SensorPollGrant.Status.SUPERSEDED : SensorPollGrant.Status.REVOKED,
                        now,
                        actor,
                        superseded ? SensorPollGrant.RevocationClass.SUPERSEDED : SensorPollGrant.RevocationClass.ROUTINE,
                        superseded ? "Device polling configuration updated" : "Device polling disabled"));
    }

    private void lockTenant(UUID tenantId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))",
                Map.of("key", "prod-polling:" + tenantId),
                rs -> {
                });
    }

    private void lockSensor(UUID tenantId, String sensorId) {
        List<String> found = jdbc.queryForList("""
                SELECT sensor_id FROM platform.sensor
                 WHERE tenant_id = :tenant AND sensor_id = :sensor FOR UPDATE
                """,
                new MapSqlParameterSource("tenant", tenantId).addValue("sensor", sensorId),
                String.class);
        if (found.isEmpty()) {
            throw new DomainException("SENSOR_NOT_FOUND", "Sensor not found");
        }
    }

    private static ValidatedCommand validateCommand(UpsertPollDeviceCommand cmd, boolean create) {
        if (cmd == null) {
            throw new DomainException("VALIDATION_FAILED", "request body is required");
        }
        String displayName = create
                ? requireNonBlank(cmd.displayName(), "displayName", 200)
                : optionalTrimmed(cmd.displayName(), 200);
        String entityType = cmd.entityType() == null || cmd.entityType().isBlank()
                ? (create ? "NETWORK_DEVICE" : null)
                : cmd.entityType().trim();
        ManagementEndpointAddressValidator.NormalizedAddress addr = null;
        if (cmd.address() != null && !cmd.address().isBlank()) {
            addr = validateAddress(cmd.addressType(), cmd.address());
        } else if (create) {
            throw new DomainException("VALIDATION_FAILED", "address is required");
        }
        String sensorId = create
                ? requireNonBlank(cmd.sensorId(), "sensorId", 128)
                : optionalTrimmed(cmd.sensorId(), 128);
        String protocol;
        if (cmd.protocol() == null || cmd.protocol().isBlank()) {
            protocol = create ? "SNMP" : null;
        } else {
            protocol = cmd.protocol().trim().toUpperCase();
            if (!"SNMP".equals(protocol) && !"ICMP".equals(protocol)) {
                throw new DomainException("VALIDATION_FAILED", "protocol must be SNMP or ICMP");
            }
        }
        Integer port = cmd.snmpPort();
        if (port == null && create) {
            port = DEFAULT_SNMP_PORT;
        }
        if (port != null && (port < 1 || port > 65_535)) {
            throw new DomainException("VALIDATION_FAILED", "snmpPort must be between 1 and 65535");
        }
        Integer interval = cmd.intervalSeconds();
        if (interval == null && create) {
            interval = DEFAULT_INTERVAL_SECONDS;
        }
        if (interval != null && (interval < MIN_INTERVAL_SECONDS || interval > MAX_INTERVAL_SECONDS)) {
            throw new DomainException("VALIDATION_FAILED",
                    "intervalSeconds must be between " + MIN_INTERVAL_SECONDS + " and " + MAX_INTERVAL_SECONDS);
        }
        if (create && "SNMP".equals(protocol) && cmd.credentialProfileId() == null) {
            throw new DomainException("VALIDATION_FAILED", "credentialProfileId is required for SNMP polling");
        }
        Boolean enabled = cmd.enabled() != null ? cmd.enabled() : (create ? Boolean.TRUE : null);
        Boolean icmpEnabled = "ICMP".equals(protocol)
                ? Boolean.TRUE
                : (cmd.icmpEnabled() != null ? cmd.icmpEnabled() : (create ? Boolean.TRUE : null));
        if ("ICMP".equals(protocol) && Boolean.FALSE.equals(cmd.icmpEnabled())) {
            throw new DomainException("VALIDATION_FAILED", "icmpEnabled cannot be false for ICMP devices");
        }
        return new ValidatedCommand(
                displayName,
                entityType,
                addr,
                sensorId,
                protocol,
                port,
                interval,
                cmd.credentialProfileId(),
                enabled,
                icmpEnabled);
    }

    private static ManagementEndpointAddressValidator.NormalizedAddress validateAddress(
            String rawType,
            String rawAddress
    ) {
        String trimmed = rawAddress.trim();
        ManagementEndpointAddressType type;
        if (rawType != null && !rawType.isBlank()) {
            try {
                type = ManagementEndpointAddressType.valueOf(rawType.trim().toUpperCase());
            } catch (IllegalArgumentException ex) {
                throw new DomainException("VALIDATION_FAILED", "addressType must be IPV4, IPV6, or FQDN");
            }
        } else if (IPV4_SHAPE.matcher(trimmed).matches()) {
            type = ManagementEndpointAddressType.IPV4;
        } else if (trimmed.contains(":")) {
            type = ManagementEndpointAddressType.IPV6;
        } else {
            type = ManagementEndpointAddressType.FQDN;
        }
        ManagementEndpointAddressValidator.NormalizedAddress normalized =
                ManagementEndpointAddressValidator.normalizeAndValidate(type, trimmed);
        if (type != ManagementEndpointAddressType.FQDN) {
            java.net.InetAddress ip;
            try {
                // Already a validated literal, so no lookup happens.
                ip = java.net.InetAddress.getByName(normalized.address());
            } catch (java.net.UnknownHostException ex) {
                throw new DomainException("VALIDATION_FAILED", "address is invalid");
            }
            if (ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isMulticastAddress()
                    || ip.isAnyLocalAddress()) {
                throw new DomainException("VALIDATION_FAILED",
                        "Loopback, link-local, multicast and unspecified addresses cannot be polled");
            }
        }
        return normalized;
    }

    private static String requireNonBlank(String value, String field, int max) {
        if (value == null || value.isBlank() || value.trim().length() > max) {
            throw new DomainException("VALIDATION_FAILED", field + " is required and must be at most " + max + " characters");
        }
        return value.trim();
    }

    private static String optionalTrimmed(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw new DomainException("VALIDATION_FAILED", "field exceeds maximum length " + max);
        }
        return trimmed;
    }

    private static String currentActor() {
        try {
            return PlatformSecurityContext.requirePrincipal().subjectId();
        } catch (RuntimeException ex) {
            return "system";
        }
    }

    private static void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private record ValidatedCommand(
            String displayName,
            String entityType,
            ManagementEndpointAddressValidator.NormalizedAddress address,
            String sensorId,
            String protocol,
            Integer snmpPort,
            Integer intervalSeconds,
            UUID credentialProfileId,
            Boolean enabled,
            Boolean icmpEnabled
    ) {
    }

    private record PollConfigRow(
            UUID endpointId,
            String sensorId,
            String protocol,
            int snmpPort,
            int intervalSeconds,
            UUID credentialProfileId,
            boolean icmpEnabled,
            boolean enabled
    ) {
    }

    private record PreviousGrant(UUID grantId, String sensorId, Instant issuedAt) {
    }

    private record ActiveSensorGrantRow(
            UUID grantId,
            String sensorId,
            UUID entityId,
            UUID endpointId,
            String protocol,
            String addressType,
            String address,
            int snmpPort,
            long assignmentGeneration,
            int intervalSeconds,
            UUID credentialProfileId,
            Instant windowStart,
            Instant windowEnd
    ) {
    }
}
