package com.platform.core.domain.sshmonitor;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.ThresholdAlertService;
import com.platform.core.domain.inventory.EntityManagementEndpoint;
import com.platform.core.domain.inventory.EntityManagementEndpointService;
import com.platform.core.domain.ncm.NcmService;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.id.UuidV7;
import com.platform.core.ingestion.KafkaTelemetryProducer;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.persistence.NcmRepository;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Agentless monitoring of Linux servers over SSH. Operators configure a server; its assigned Sensor
 * leases the work, reads it and returns measurements under the same metric names the Linux Agent uses.
 * Tenant, entity and Sensor come from server-side authority, never from the Sensor's request.
 */
@Service
public class SshMonitorService {

    /** The Sensor bounds a collection at 60 seconds. */
    static final Duration LEASE = Duration.ofSeconds(120);
    static final int MAX_SERVICES = 32;
    static final int MAX_MEASUREMENTS = 500;
    /** Failed logins with one credential before its other failing servers wait. Protects accounts from lockout. */
    static final int AUTH_FAILURE_LIMIT = 3;
    static final Duration AUTH_FAILURE_WINDOW = Duration.ofMinutes(15);
    private static final Pattern FINGERPRINT = Pattern.compile("SHA256:[A-Za-z0-9+/]{43}");
    /** A systemd unit name. Also enforced by the Sensor, because it becomes part of a remote command. */
    private static final Pattern SERVICE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9@_.:-]{0,127}");
    private static final Pattern ERROR_CODE = Pattern.compile("SSHMON_[A-Z_]{1,40}");
    private static final Pattern LABEL_VALUE = Pattern.compile("[A-Za-z0-9@_.:/ -]{1,128}");
    private static final int QUALITY_GOOD = 1;

    /** metric name to the one label it carries, or an empty string. */
    private static final Map<String, String> GAUGES = Map.of(
            "system.cpu.utilization", "",
            "system.memory.utilization", "",
            "system.filesystem.utilization", "mount",
            "system.service.state", "service");
    private static final Map<String, String> COUNTERS = Map.of(
            "system.network.rx.bytes", "interface",
            "system.network.tx.bytes", "interface");

    private final NamedParameterJdbcTemplate jdbc;
    private final NcmRepository credentials;
    private final EntityManagementEndpointService endpoints;
    private final SecretSealer sealer;
    private final KafkaTelemetryProducer telemetry;
    private final SecurityAuditEmitter audit;

    private ThresholdAlertService thresholdAlerts;

    @Autowired(required = false)
    void setThresholdAlerts(ThresholdAlertService thresholdAlerts) {
        this.thresholdAlerts = thresholdAlerts;
    }

    public SshMonitorService(NamedParameterJdbcTemplate jdbc, NcmRepository credentials,
                             EntityManagementEndpointService endpoints, SecretSealer sealer,
                             KafkaTelemetryProducer telemetry, SecurityAuditEmitter audit) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.endpoints = Objects.requireNonNull(endpoints, "endpoints");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public record Monitor(UUID entityId, String address, int sshPort, UUID credentialProfileId, String sensorId, int intervalSeconds,
                          String hostKeyPolicy, String hostKeySha256, List<String> services, boolean enabled,
                          String lastStatus, String lastErrorCode, Instant lastRunAt) {
    }

    public record Settings(Integer sshPort, UUID credentialProfileId, String sensorId, Integer intervalSeconds,
                           String hostKeyPolicy, String hostKeySha256, List<String> services, Boolean enabled) {
    }

    /** Carries the credential to the Sensor. Never log this value. */
    public record Task(UUID leaseId, UUID entityId, String address, int port, String username, String authKind,
                       byte[] secret, String hostKeyPolicy, String hostKeySha256, List<String> services) {
        @Override
        public String toString() {
            return "Task[entityId=" + entityId + ", secret omitted]";
        }
    }

    public record Measurement(String metric, String label, Double value, String counter) {
    }

    public record Result(UUID leaseId, UUID entityId, String errorCode, String hostKeySha256,
                         List<Measurement> measurements) {
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<Monitor> list(UUID tenantId) {
        return jdbc.query("SELECT * FROM platform.ssh_monitor_device WHERE tenant_id = :tenant "
                        + "ORDER BY entity_id LIMIT 2000",
                new MapSqlParameterSource("tenant", tenantId), (rs, n) -> monitor(rs));
    }

    @Transactional("transactionManager")
    public Monitor configure(UUID tenantId, UUID entityId, Settings settings, String actor) {
        int port = settings.sshPort() == null ? 22 : settings.sshPort();
        int interval = settings.intervalSeconds() == null ? 60 : settings.intervalSeconds();
        String policy = settings.hostKeyPolicy() == null ? "STRICT" : settings.hostKeyPolicy();
        String fingerprint = settings.hostKeySha256() == null || settings.hostKeySha256().isBlank()
                ? null : settings.hostKeySha256().trim();
        List<String> services = settings.services() == null ? List.of() : settings.services();
        require(port >= 1 && port <= 65_535, "sshPort is out of range");
        require(interval >= 60 && interval <= 3600, "intervalSeconds must be between 60 and 3600");
        require("STRICT".equals(policy) || "ACCEPT_NEW".equals(policy), "hostKeyPolicy must be STRICT or ACCEPT_NEW");
        require(fingerprint == null || FINGERPRINT.matcher(fingerprint).matches(),
                "hostKeySha256 must be in the form SHA256:<43 characters>");
        require(!"STRICT".equals(policy) || fingerprint != null, "STRICT needs hostKeySha256");
        require(services.size() <= MAX_SERVICES
                && services.stream().allMatch(s -> s != null && SERVICE.matcher(s).matches()),
                "services must be at most 32 systemd unit names");
        require(settings.credentialProfileId() != null && settings.sensorId() != null,
                "credentialProfileId and sensorId are required");
        if (credentials.findSealedProfile(tenantId, settings.credentialProfileId()).isEmpty()) {
            throw new DomainException("CREDENTIAL_PROFILE_NOT_FOUND", "Credential profile not found");
        }
        String address = primaryAddress(tenantId, entityId).orElse(null);
        require(address != null, "The entity needs a primary management address first");
        // A recorded key stays with the address and port it was seen on; moving either forgets it.
        String previousKey = find(tenantId, entityId).map(Monitor::hostKeySha256).orElse(null);
        String keptKey = find(tenantId, entityId)
                .filter(m -> m.address().equals(address) && m.sshPort() == port)
                .map(Monitor::hostKeySha256).orElse(null);
        String pin = fingerprint != null ? fingerprint : keptKey;
        String pinChange = pin == null ? (previousKey == null ? "NONE" : "CLEARED")
                : pin.equals(previousKey) ? "KEPT" : "SET";
        // Assigning a server to a Sensor puts it in that Sensor's scope, as SNMP polling assignment does.
        // A refusal below rolls this back.
        jdbc.update("""
                INSERT INTO platform.sensor_allowed_entity (tenant_id, sensor_id, entity_id, created_at)
                SELECT s.tenant_id, s.sensor_id, :entity, clock_timestamp() FROM platform.sensor s
                 WHERE s.tenant_id = :tenant AND s.sensor_id = :sensor AND s.status = 'ACTIVE'
                   AND NOT s.allow_all_tenant_entities
                ON CONFLICT (tenant_id, sensor_id, entity_id) DO NOTHING
                """, key(tenantId, entityId).addValue("sensor", settings.sensorId()));
        require(credentials.sensorMayServe(tenantId, settings.sensorId(), entityId),
                "Sensor is not active or cannot use SSH");
        jdbc.update("""
                INSERT INTO platform.ssh_monitor_device
                    (tenant_id, entity_id, address, ssh_port, credential_profile_id, sensor_id, interval_seconds,
                     host_key_policy, host_key_sha256, services, enabled, next_run_at, updated_by, updated_at)
                VALUES (:tenant, :entity, :address, :port, :profile, :sensor, :interval,
                        :policy, :fingerprint, :services, :enabled, :now, :actor, :now)
                ON CONFLICT (tenant_id, entity_id) DO UPDATE SET
                    address = :address, ssh_port = :port, consecutive_failures = 0, last_status = NULL,
                    last_error_code = NULL, credential_profile_id = :profile, sensor_id = :sensor,
                    interval_seconds = :interval, host_key_policy = :policy, host_key_sha256 = :fingerprint,
                    services = :services, enabled = :enabled, next_run_at = :now, lease_id = NULL,
                    lease_until = NULL, updated_by = :actor, updated_at = :now
                """, key(tenantId, entityId)
                .addValue("address", address).addValue("port", port).addValue("profile", settings.credentialProfileId())
                .addValue("sensor", settings.sensorId()).addValue("interval", interval)
                .addValue("policy", policy).addValue("fingerprint", pin)
                .addValue("services", String.join(",", services))
                .addValue("enabled", settings.enabled() == null || settings.enabled())
                .addValue("actor", actor).addValue("now", Timestamp.from(now())));
        if (thresholdAlerts != null) {
            boolean enabled = settings.enabled() == null || settings.enabled();
            thresholdAlerts.retire(tenantId, entityId, "system.service.state", enabled ? services : List.of());
            if (!enabled) {
                thresholdAlerts.retire(tenantId, entityId, "system.ssh.reachable", List.of());
                for (String metric : GAUGES.keySet()) {
                    thresholdAlerts.retire(tenantId, entityId, metric, List.of());
                }
            }
        }
        auditConfigured(tenantId, actor, Map.of(
                "entity_id", entityId.toString(), "sensor_id", settings.sensorId(),
                "credential_profile_id", settings.credentialProfileId().toString(),
                "ssh_port", Integer.toString(port), "host_key_policy", policy, "host_key_pin", pinChange,
                "enabled", Boolean.toString(settings.enabled() == null || settings.enabled())));
        return find(tenantId, entityId).orElseThrow();
    }

    /** Hands the Sensor one due server, or nothing. */
    @Transactional("transactionManager")
    public Optional<Task> claim(SensorScope scope) {
        UUID tenantId = scope.tenantId();
        Instant now = now();
        UUID lease = UuidV7.generate();
        List<UUID> claimed = jdbc.query("""
                UPDATE platform.ssh_monitor_device d
                   SET lease_id = :lease, lease_until = :until,
                       next_run_at = CAST(:now AS timestamptz) + make_interval(secs => d.interval_seconds)
                 WHERE (d.tenant_id, d.entity_id) = (
                        SELECT tenant_id, entity_id FROM platform.ssh_monitor_device q
                         WHERE tenant_id = :tenant AND sensor_id = :sensor AND enabled AND next_run_at <= :now
                           AND (lease_until IS NULL OR lease_until < :now)
                           -- A credential that keeps failing, with no success since, waits.
                           AND (SELECT COUNT(*) FROM platform.ssh_monitor_device f
                                 WHERE f.tenant_id = q.tenant_id
                                   AND f.credential_profile_id = q.credential_profile_id
                                   AND f.last_error_code = 'SSHMON_AUTH_FAILED' AND f.last_run_at > :recent
                                   AND f.last_run_at > COALESCE((SELECT MAX(s.last_run_at)
                                         FROM platform.ssh_monitor_device s
                                        WHERE s.tenant_id = q.tenant_id
                                          AND s.credential_profile_id = q.credential_profile_id
                                          AND s.last_status = 'OK'), '-infinity')) < :limit
                         ORDER BY next_run_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING d.entity_id
                """, new MapSqlParameterSource("tenant", tenantId).addValue("sensor", scope.sensorId())
                        .addValue("lease", lease).addValue("now", Timestamp.from(now))
                        .addValue("until", Timestamp.from(now.plus(LEASE)))
                        .addValue("recent", Timestamp.from(now.minus(AUTH_FAILURE_WINDOW)))
                        .addValue("limit", AUTH_FAILURE_LIMIT),
                (rs, n) -> rs.getObject("entity_id", UUID.class));
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        Monitor monitor = find(tenantId, claimed.get(0)).orElseThrow();
        // The Sensor's role or allow-list, or the address, may have changed since configuration.
        if (!scope.isEntityAllowed(monitor.entityId())
                || !credentials.sensorMayServe(tenantId, scope.sensorId(), monitor.entityId())) {
            finish(tenantId, monitor.entityId(), "SSHMON_SENSOR_NOT_ALLOWED", now);
            return Optional.empty();
        }
        String addressError = addressError(tenantId, monitor);
        if (addressError != null) {
            finish(tenantId, monitor.entityId(), addressError, now);
            return Optional.empty();
        }
        NcmRepository.SealedProfile profile = credentials
                .findSealedProfile(tenantId, monitor.credentialProfileId())
                .orElseThrow(() -> new DomainException("CREDENTIAL_PROFILE_NOT_FOUND", "Credential profile not found"));
        // Without a recorded host key the Sensor only reads the key: no credential leaves Core.
        if (monitor.hostKeySha256() == null) {
            return Optional.of(new Task(lease, monitor.entityId(), monitor.address(), monitor.sshPort(),
                    profile.username(), profile.authKind(), new byte[0], monitor.hostKeyPolicy(), null,
                    monitor.services()));
        }
        byte[] secret;
        try {
            secret = sealer.open(new SecretSealer.Sealed(profile.nonce(), profile.ciphertext(), profile.keyId()),
                    NcmService.secretAssociatedData(tenantId, profile.profileId()));
        } catch (RuntimeException ex) {
            // One unreadable profile must not stop the other servers.
            finish(tenantId, monitor.entityId(), "SSHMON_CREDENTIAL_UNAVAILABLE", now);
            return Optional.empty();
        }
        audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.SSH_MONITOR_CREDENTIAL_RELEASE,
                AuditOutcome.SUCCESS, tenantId, "SSH_MONITOR_CREDENTIAL_RELEASED",
                Map.of("entity_id", monitor.entityId().toString(), "sensor_id", scope.sensorId(),
                        "credential_profile_id", profile.profileId().toString()));
        return Optional.of(new Task(lease, monitor.entityId(), monitor.address(), monitor.sshPort(),
                profile.username(), profile.authKind(), secret, monitor.hostKeyPolicy(), monitor.hostKeySha256(),
                monitor.services()));
    }

    /**
     * Records the outcome of a lease once. Measurements are published before the lease is released, so a
     * failed publication is retried by the Sensor under the same lease.
     */
    @Transactional("transactionManager")
    public void submit(SensorScope scope, Result result) {
        UUID tenantId = scope.tenantId();
        require(result.leaseId() != null && result.entityId() != null, "lease_id and entity_id are required");
        List<UUID> held = jdbc.query("""
                SELECT entity_id FROM platform.ssh_monitor_device
                 WHERE tenant_id = :tenant AND entity_id = :entity AND sensor_id = :sensor AND enabled
                   AND lease_id = :lease AND lease_until >= :now FOR UPDATE
                """, key(tenantId, result.entityId()).addValue("sensor", scope.sensorId())
                        .addValue("lease", result.leaseId()).addValue("now", Timestamp.from(now())),
                (rs, n) -> rs.getObject("entity_id", UUID.class));
        if (held.isEmpty() || !scope.isEntityAllowed(result.entityId())) {
            throw new DomainException("RESOURCE_CONFLICT", "The SSH monitor lease is no longer held");
        }
        String error = result.errorCode() == null || result.errorCode().isBlank() ? null : result.errorCode();
        require(error == null || ERROR_CODE.matcher(error).matches(), "error_code is not recognised");
        Monitor monitor = find(tenantId, result.entityId()).orElseThrow();
        String addressError = addressError(tenantId, monitor);
        if (addressError != null) {
            finish(tenantId, result.entityId(), addressError, now());
            return;
        }
        if (monitor.hostKeySha256() == null && error == null) {
            // As SSH clients do, a first key is pinned once seen. The next run uses it.
            require(result.hostKeySha256() != null && FINGERPRINT.matcher(result.hostKeySha256()).matches(),
                    "host_key_sha256 is required");
            jdbc.update("""
                    UPDATE platform.ssh_monitor_device
                       SET host_key_sha256 = :fingerprint, lease_id = NULL, lease_until = NULL, next_run_at = :now
                     WHERE tenant_id = :tenant AND entity_id = :entity
                    """, key(tenantId, result.entityId()).addValue("fingerprint", result.hostKeySha256())
                    .addValue("now", Timestamp.from(now())));
            return;
        }
        evaluateReachability(scope, result, error);
        if (error == null) {
            TelemetryObservationBatch batch = observations(scope, result);
            telemetry.publishBatchTransactionally(batch);
            if (thresholdAlerts != null) {
                thresholdAlerts.evaluate(batch.numericObservations());
            }
        }
        finish(tenantId, result.entityId(), error, now());
    }

    /**
     * Only a failed connection means the server cannot be reached. A refused login or a changed host key
     * means it answered; anything else says nothing either way.
     */
    private void evaluateReachability(SensorScope scope, Result result, String error) {
        boolean down = "SSHMON_CONNECT_FAILED".equals(error);
        boolean up = error == null || "SSHMON_AUTH_FAILED".equals(error)
                || "SSHMON_HOST_KEY_MISMATCH".equals(error);
        if (thresholdAlerts == null || !(down || up)) {
            return;
        }
        thresholdAlerts.evaluate(List.of(new CanonicalObservation(scope.tenantId().toString(),
                result.entityId().toString(), "system.ssh.reachable", scope.sensorId(), now(), down ? 0 : 1,
                QUALITY_GOOD, 0, "ssh:" + result.leaseId() + ":reach", "ssh", null, null, null, null, null, null,
                null, null, Map.of())));
    }

    private static TelemetryObservationBatch observations(SensorScope scope, Result result) {
        List<Measurement> measurements = result.measurements() == null ? List.of() : result.measurements();
        require(!measurements.isEmpty() && measurements.size() <= MAX_MEASUREMENTS,
                "measurements must hold 1 to " + MAX_MEASUREMENTS + " entries");
        String tenant = scope.tenantId().toString();
        String entity = result.entityId().toString();
        Instant now = now();
        List<CanonicalObservation> numeric = new ArrayList<>();
        List<CanonicalCounterObservation> counters = new ArrayList<>();
        int index = 0;
        for (Measurement m : measurements) {
            String metric = m == null || m.metric() == null ? "" : m.metric();
            boolean gauge = GAUGES.containsKey(metric);
            require(gauge || COUNTERS.containsKey(metric), "measurement metric is not collected over SSH");
            String labelKey = gauge ? GAUGES.get(metric) : COUNTERS.get(metric);
            require(labelKey.isEmpty() || (m.label() != null && LABEL_VALUE.matcher(m.label()).matches()),
                    "measurement label is missing or invalid");
            Map<String, String> labels = labelKey.isEmpty() ? Map.of() : Map.of(labelKey, m.label());
            String sequence = "ssh:" + result.leaseId() + ":" + index++;
            if (gauge) {
                require(m.value() != null && Double.isFinite(m.value()) && m.value() >= 0 && m.value() <= 100,
                        "measurement value must be between 0 and 100");
                numeric.add(new CanonicalObservation(tenant, entity, metric, scope.sensorId(), now, m.value(),
                        QUALITY_GOOD, 0, sequence, "ssh", null, null, null, null, null, null, null, null, labels));
            } else {
                counters.add(new CanonicalCounterObservation(CanonicalCounterObservation.KIND, tenant, entity,
                        metric, scope.sensorId(), now, unsigned(m.counter()), QUALITY_GOOD, 0, sequence, "ssh",
                        labels));
            }
        }
        return new TelemetryObservationBatch(numeric, counters);
    }

    private static String unsigned(String value) {
        require(value != null && value.matches("[0-9]{1,20}")
                && new BigInteger(value).compareTo(CanonicalCounterObservation.MAX_UINT64) <= 0,
                "measurement counter must be an unsigned 64-bit number");
        return value;
    }

    private void finish(UUID tenantId, UUID entityId, String error, Instant now) {
        jdbc.update("""
                UPDATE platform.ssh_monitor_device
                   SET lease_id = NULL, lease_until = NULL, last_status = :status,
                       last_error_code = :error, last_run_at = :now,
                       consecutive_failures = CASE WHEN CAST(:error AS varchar) IS NULL THEN 0
                                                   ELSE LEAST(consecutive_failures + 1, 10) END,
                       next_run_at = CASE
                           WHEN CAST(:error AS varchar) IS NULL THEN next_run_at
                           -- 15, 30, then 60 minutes between failed logins.
                           WHEN :error = 'SSHMON_AUTH_FAILED' THEN CAST(:now AS timestamptz)
                                + make_interval(secs => LEAST(3600, 900 * power(2, consecutive_failures)))
                           ELSE CAST(:now AS timestamptz) + make_interval(secs => GREATEST(interval_seconds,
                                LEAST(900, interval_seconds * power(2, consecutive_failures))))
                       END
                 WHERE tenant_id = :tenant AND entity_id = :entity
                """, key(tenantId, entityId).addValue("status", error == null ? "OK" : "FAILED")
                .addValue("error", error).addValue("now", Timestamp.from(now)));
    }

    private Optional<String> primaryAddress(UUID tenantId, UUID entityId) {
        return endpoints.resolvePrimaryManagementEndpoint(tenantId, entityId)
                .map(EntityManagementEndpoint::address);
    }

    /** Null when the entity still has the address approved for this monitor. */
    private String addressError(UUID tenantId, Monitor monitor) {
        String current = primaryAddress(tenantId, monitor.entityId()).orElse(null);
        if (current == null) {
            return "SSHMON_NO_ENDPOINT";
        }
        return current.equals(monitor.address()) ? null : "SSHMON_ADDRESS_CHANGED";
    }

    private void auditConfigured(UUID tenantId, String actor, Map<String, String> metadata) {
        UUID subject;
        try {
            subject = UUID.fromString(actor);
        } catch (IllegalArgumentException ex) {
            audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.SSH_MONITOR_CONFIGURE,
                    AuditOutcome.SUCCESS, tenantId, "SSH_MONITOR_CONFIGURED", metadata);
            return;
        }
        audit.emitUserEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.SSH_MONITOR_CONFIGURE,
                AuditOutcome.SUCCESS, subject, tenantId, "SSH_MONITOR_CONFIGURED", metadata);
    }

    private Optional<Monitor> find(UUID tenantId, UUID entityId) {
        return jdbc.query("SELECT * FROM platform.ssh_monitor_device WHERE tenant_id = :tenant "
                        + "AND entity_id = :entity", key(tenantId, entityId), (rs, n) -> monitor(rs))
                .stream().findFirst();
    }

    private static Monitor monitor(ResultSet rs) throws SQLException {
        String services = rs.getString("services");
        Timestamp lastRun = rs.getTimestamp("last_run_at");
        return new Monitor(rs.getObject("entity_id", UUID.class), rs.getString("address"), rs.getInt("ssh_port"),
                rs.getObject("credential_profile_id", UUID.class), rs.getString("sensor_id"),
                rs.getInt("interval_seconds"), rs.getString("host_key_policy"), rs.getString("host_key_sha256"),
                services.isEmpty() ? List.of() : List.of(services.split(",")), rs.getBoolean("enabled"),
                rs.getString("last_status"), rs.getString("last_error_code"),
                lastRun == null ? null : lastRun.toInstant());
    }

    private static MapSqlParameterSource key(UUID tenantId, UUID entityId) {
        return new MapSqlParameterSource("tenant", tenantId).addValue("entity", entityId);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new DomainException("VALIDATION_FAILED", message);
        }
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
