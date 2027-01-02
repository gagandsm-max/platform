package com.platform.core.domain.hypervisor;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.EntityManagementEndpoint;
import com.platform.core.domain.inventory.EntityManagementEndpointService;
import com.platform.core.domain.ncm.NcmService;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.id.UuidV7;
import com.platform.core.ingestion.KafkaTelemetryProducer;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.persistence.NcmRepository;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Agentless monitoring of virtualization platforms. Operators configure a management server; its assigned
 * Sensor leases the work, reads hosts, virtual machines and datastores, and returns them. Tenant, entity and
 * Sensor come from server-side authority, never from the Sensor's request.
 */
@Service
public class HypervisorService {

    /** The Sensor bounds a read at 60 seconds. */
    static final Duration LEASE = Duration.ofSeconds(120);
    static final int MAX_OBJECTS = 5000;
    static final int AUTH_FAILURE_LIMIT = 3;
    static final Duration AUTH_FAILURE_WINDOW = Duration.ofMinutes(15);
    private static final Pattern FINGERPRINT = Pattern.compile("SHA256:[A-Za-z0-9+/]{43}");
    private static final Pattern ERROR_CODE = Pattern.compile("HYPER_[A-Z_]{1,40}");
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9._:/@-]{1,128}");
    private static final Set<String> OBJECT_KINDS = Set.of("HOST", "VM", "DATASTORE");
    /** Platform kind to its usual management port. */
    private static final Map<String, Integer> KINDS = Map.of("VMWARE", 443, "PROXMOX", 8006, "KVM", 22);
    private static final int QUALITY_GOOD = 1;

    private final NamedParameterJdbcTemplate jdbc;
    private final NcmRepository credentials;
    private final EntityManagementEndpointService endpoints;
    private final SecretSealer sealer;
    private final KafkaTelemetryProducer telemetry;
    private final SecurityAuditEmitter audit;

    public HypervisorService(NamedParameterJdbcTemplate jdbc, NcmRepository credentials,
                             EntityManagementEndpointService endpoints, SecretSealer sealer,
                             KafkaTelemetryProducer telemetry, SecurityAuditEmitter audit) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.endpoints = Objects.requireNonNull(endpoints, "endpoints");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public record Source(UUID entityId, String kind, String address, int port, UUID credentialProfileId,
                         String sensorId, int intervalSeconds, String tlsPolicy, String tlsSha256, boolean enabled,
                         String lastStatus, String lastErrorCode, Instant lastRunAt) {
    }

    public record Settings(String kind, Integer port, UUID credentialProfileId, String sensorId,
                           Integer intervalSeconds, String tlsPolicy, String tlsSha256, Boolean enabled) {
    }

    /** Carries the credential to the Sensor. Never log this value. */
    public record Task(UUID leaseId, UUID entityId, String kind, String address, int port, String username,
                       String authKind, byte[] secret, String tlsSha256) {
        @Override
        public String toString() {
            return "Task[entityId=" + entityId + ", secret omitted]";
        }
    }

    /** One host, virtual machine or datastore. */
    public record Item(String kind, String ref, String name, String host, String state, Double cpuPercent,
                       Double memoryPercent, Long capacityBytes, Long usedBytes) {
    }

    public record Result(UUID leaseId, UUID entityId, String errorCode, String tlsSha256, List<Item> objects) {
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<Source> list(UUID tenantId) {
        return jdbc.query("SELECT * FROM platform.hypervisor_source WHERE tenant_id = :tenant "
                        + "ORDER BY entity_id LIMIT 2000",
                new MapSqlParameterSource("tenant", tenantId), (rs, n) -> source(rs));
    }

    @Transactional("transactionManager")
    public Source configure(UUID tenantId, UUID entityId, Settings settings, String actor) {
        String kind = settings.kind() == null ? "" : settings.kind();
        require(KINDS.containsKey(kind), "kind must be one of " + KINDS.keySet());
        int port = settings.port() == null ? KINDS.get(kind) : settings.port();
        int interval = settings.intervalSeconds() == null ? 60 : settings.intervalSeconds();
        String policy = settings.tlsPolicy() == null ? "STRICT" : settings.tlsPolicy();
        String fingerprint = settings.tlsSha256() == null || settings.tlsSha256().isBlank()
                ? null : settings.tlsSha256().trim();
        require(port >= 1 && port <= 65_535, "port is out of range");
        require(interval >= 60 && interval <= 3600, "intervalSeconds must be between 60 and 3600");
        require("STRICT".equals(policy) || "ACCEPT_NEW".equals(policy), "tlsPolicy must be STRICT or ACCEPT_NEW");
        require(fingerprint == null || FINGERPRINT.matcher(fingerprint).matches(),
                "tlsSha256 must be in the form SHA256:<43 characters>");
        require(!"STRICT".equals(policy) || fingerprint != null, "STRICT needs tlsSha256");
        require(settings.credentialProfileId() != null && settings.sensorId() != null,
                "credentialProfileId and sensorId are required");
        NcmRepository.SealedProfile chosen = credentials.findSealedProfile(tenantId, settings.credentialProfileId())
                .orElseThrow(() -> new DomainException("CREDENTIAL_PROFILE_NOT_FOUND", "Credential profile not found"));
        // Only KVM is reached over SSH, so only it can use a private key.
        require("KVM".equals(kind) || "PASSWORD".equals(chosen.authKind()),
                kind + " needs a PASSWORD credential profile");
        String address = primaryAddress(tenantId, entityId).orElse(null);
        require(address != null, "The entity needs a primary management address first");
        // A recorded certificate stays with the address and port it was seen on; moving either forgets it.
        String previousKey = find(tenantId, entityId).map(Source::tlsSha256).orElse(null);
        String keptKey = find(tenantId, entityId)
                .filter(m -> m.address().equals(address) && m.port() == port)
                .map(Source::tlsSha256).orElse(null);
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
                "Sensor is not active or cannot read this source");
        // A different platform kind makes the stored inventory meaningless.
        jdbc.update("""
                DELETE FROM platform.hypervisor_object o USING platform.hypervisor_source s
                 WHERE s.tenant_id = :tenant AND s.entity_id = :entity AND s.kind <> :kind
                   AND o.tenant_id = s.tenant_id AND o.entity_id = s.entity_id
                """, key(tenantId, entityId).addValue("kind", kind));
        jdbc.update("""
                INSERT INTO platform.hypervisor_source
                    (tenant_id, entity_id, kind, address, port, credential_profile_id, sensor_id, interval_seconds,
                     tls_policy, tls_sha256, enabled, next_run_at, updated_by, updated_at)
                VALUES (:tenant, :entity, :kind, :address, :port, :profile, :sensor, :interval,
                        :policy, :fingerprint, :enabled, :now, :actor, :now)
                ON CONFLICT (tenant_id, entity_id) DO UPDATE SET
                    kind = :kind, address = :address, port = :port, consecutive_failures = 0, last_status = NULL,
                    last_error_code = NULL, credential_profile_id = :profile, sensor_id = :sensor,
                    interval_seconds = :interval, tls_policy = :policy, tls_sha256 = :fingerprint,
                    enabled = :enabled, next_run_at = :now, lease_id = NULL,
                    lease_until = NULL, updated_by = :actor, updated_at = :now
                """, key(tenantId, entityId).addValue("kind", kind)
                .addValue("address", address).addValue("port", port).addValue("profile", settings.credentialProfileId())
                .addValue("sensor", settings.sensorId()).addValue("interval", interval)
                .addValue("policy", policy).addValue("fingerprint", pin)
                .addValue("enabled", settings.enabled() == null || settings.enabled())
                .addValue("actor", actor).addValue("now", Timestamp.from(now())));
        auditConfigured(tenantId, actor, Map.of(
                "entity_id", entityId.toString(), "sensor_id", settings.sensorId(), "kind", kind,
                "credential_profile_id", settings.credentialProfileId().toString(),
                "port", Integer.toString(port), "tls_policy", policy, "certificate_pin", pinChange,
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
                UPDATE platform.hypervisor_source d
                   SET lease_id = :lease, lease_until = :until,
                       next_run_at = CAST(:now AS timestamptz) + make_interval(secs => d.interval_seconds)
                 WHERE (d.tenant_id, d.entity_id) = (
                        SELECT tenant_id, entity_id FROM platform.hypervisor_source q
                         WHERE tenant_id = :tenant AND sensor_id = :sensor AND enabled AND next_run_at <= :now
                           AND (lease_until IS NULL OR lease_until < :now)
                           -- A credential that keeps failing, with no success since, waits.
                           AND (SELECT COUNT(*) FROM platform.hypervisor_source f
                                 WHERE f.tenant_id = q.tenant_id
                                   AND f.credential_profile_id = q.credential_profile_id
                                   AND f.last_error_code = 'HYPER_AUTH_FAILED' AND f.last_run_at > :recent
                                   AND f.last_run_at > COALESCE((SELECT MAX(s.last_run_at)
                                         FROM platform.hypervisor_source s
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
        Source monitor = find(tenantId, claimed.get(0)).orElseThrow();
        // The Sensor's role or allow-list, or the address, may have changed since configuration.
        if (!scope.isEntityAllowed(monitor.entityId())
                || !credentials.sensorMayServe(tenantId, scope.sensorId(), monitor.entityId())) {
            finish(tenantId, monitor.entityId(), "HYPER_SENSOR_NOT_ALLOWED", now);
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
        // Without a recorded certificate the Sensor only reads it: no credential leaves Core.
        if (monitor.tlsSha256() == null) {
            return Optional.of(new Task(lease, monitor.entityId(), monitor.kind(), monitor.address(),
                    monitor.port(), profile.username(), profile.authKind(), new byte[0], null));
        }
        byte[] secret;
        try {
            secret = sealer.open(new SecretSealer.Sealed(profile.nonce(), profile.ciphertext(), profile.keyId()),
                    NcmService.secretAssociatedData(tenantId, profile.profileId()));
        } catch (RuntimeException ex) {
            // One unreadable profile must not stop the other servers.
            finish(tenantId, monitor.entityId(), "HYPER_CREDENTIAL_UNAVAILABLE", now);
            return Optional.empty();
        }
        audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.HYPERVISOR_CREDENTIAL_RELEASE,
                AuditOutcome.SUCCESS, tenantId, "HYPERVISOR_CREDENTIAL_RELEASED",
                Map.of("entity_id", monitor.entityId().toString(), "sensor_id", scope.sensorId(),
                        "credential_profile_id", profile.profileId().toString()));
        return Optional.of(new Task(lease, monitor.entityId(), monitor.kind(), monitor.address(), monitor.port(),
                profile.username(), profile.authKind(), secret, monitor.tlsSha256()));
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
                SELECT entity_id FROM platform.hypervisor_source
                 WHERE tenant_id = :tenant AND entity_id = :entity AND sensor_id = :sensor AND enabled
                   AND lease_id = :lease AND lease_until >= :now FOR UPDATE
                """, key(tenantId, result.entityId()).addValue("sensor", scope.sensorId())
                        .addValue("lease", result.leaseId()).addValue("now", Timestamp.from(now())),
                (rs, n) -> rs.getObject("entity_id", UUID.class));
        if (held.isEmpty() || !scope.isEntityAllowed(result.entityId())) {
            throw new DomainException("RESOURCE_CONFLICT", "The hypervisor lease is no longer held");
        }
        String error = result.errorCode() == null || result.errorCode().isBlank() ? null : result.errorCode();
        require(error == null || ERROR_CODE.matcher(error).matches(), "error_code is not recognised");
        Source monitor = find(tenantId, result.entityId()).orElseThrow();
        String addressError = addressError(tenantId, monitor);
        if (addressError != null) {
            finish(tenantId, result.entityId(), addressError, now());
            return;
        }
        if (monitor.tlsSha256() == null && error == null) {
            // As SSH clients do with host keys, a first certificate is pinned once seen. The next run uses it.
            require(result.tlsSha256() != null && FINGERPRINT.matcher(result.tlsSha256()).matches(),
                    "tls_sha256 is required");
            jdbc.update("""
                    UPDATE platform.hypervisor_source
                       SET tls_sha256 = :fingerprint, lease_id = NULL, lease_until = NULL, next_run_at = :now
                     WHERE tenant_id = :tenant AND entity_id = :entity
                    """, key(tenantId, result.entityId()).addValue("fingerprint", result.tlsSha256())
                    .addValue("now", Timestamp.from(now())));
            return;
        }
        if (error == null) {
            telemetry.publishBatchTransactionally(record(scope, result));
        }
        finish(tenantId, result.entityId(), error, now());
    }

    /** Replaces the inventory with this read and returns the readings to publish. */
    private TelemetryObservationBatch record(SensorScope scope, Result result) {
        List<Item> items = result.objects() == null ? List.of() : result.objects();
        require(!items.isEmpty() && items.size() <= MAX_OBJECTS,
                "objects must hold 1 to " + MAX_OBJECTS + " entries");
        String tenant = scope.tenantId().toString();
        String entity = result.entityId().toString();
        Instant now = now();
        List<CanonicalObservation> numeric = new ArrayList<>();
        List<MapSqlParameterSource> rows = new ArrayList<>();
        Set<String> refs = new HashSet<>();
        Set<String> labels = new HashSet<>();
        for (Item item : items) {
            require(item != null && item.kind() != null && OBJECT_KINDS.contains(item.kind())
                    && item.ref() != null && REF.matcher(item.ref()).matches()
                    && refs.add(item.kind() + " " + item.ref()), "object kind or ref is missing, invalid or repeated");
            String name = text(item.name(), item.ref());
            // Names need not be unique on a platform; a series label must be.
            String label = labels.add(item.kind() + " " + name) ? name : text(name, "") + " (" + item.ref() + ")";
            require(percentage(item.cpuPercent()) && percentage(item.memoryPercent()),
                    "percentages must be between 0 and 100");
            Long capacity = item.capacityBytes();
            Long used = item.usedBytes();
            require((capacity == null || capacity >= 0) && (used == null || used >= 0),
                    "sizes must not be negative");
            rows.add(key(scope.tenantId(), result.entityId()).addValue("kind", item.kind())
                    .addValue("ref", item.ref()).addValue("name", name).addValue("host", text(item.host(), null))
                    .addValue("state", text(item.state(), null)).addValue("cpu", item.cpuPercent())
                    .addValue("memory", item.memoryPercent()).addValue("capacity", capacity)
                    .addValue("used", used).addValue("at", Timestamp.from(now)));
            String prefix = "hypervisor." + item.kind().toLowerCase(Locale.ROOT) + ".";
            Map<String, Double> readings = new LinkedHashMap<>();
            if (item.cpuPercent() != null) {
                readings.put(prefix + "cpu.utilization", item.cpuPercent());
            }
            if (item.memoryPercent() != null) {
                readings.put(prefix + "memory.utilization", item.memoryPercent());
            }
            if ("VM".equals(item.kind())) {
                readings.put(prefix + "state", "ON".equals(item.state()) ? 1d : 0d);
            }
            if (capacity != null && used != null && capacity > 0) {
                readings.put(prefix + "utilization", Math.min(100d, 100d * used / capacity));
            }
            readings.forEach((metric, value) -> numeric.add(new CanonicalObservation(tenant, entity, metric,
                    scope.sensorId(), now, value, QUALITY_GOOD, 0,
                    "hyper:" + result.leaseId() + ":" + numeric.size(), "hypervisor", null, null, null, null,
                    null, null, null, null, Map.of("instance", label))));
        }
        jdbc.update("DELETE FROM platform.hypervisor_object WHERE tenant_id = :tenant AND entity_id = :entity",
                key(scope.tenantId(), result.entityId()));
        jdbc.batchUpdate("""
                INSERT INTO platform.hypervisor_object
                    (tenant_id, entity_id, object_kind, object_ref, name, host_name, state, cpu_percent,
                     memory_percent, capacity_bytes, used_bytes, observed_at)
                VALUES (:tenant, :entity, :kind, :ref, :name, :host, :state, :cpu, :memory, :capacity, :used, :at)
                """, rows.toArray(MapSqlParameterSource[]::new));
        return new TelemetryObservationBatch(numeric, List.of());
    }

    private static boolean percentage(Double value) {
        return value == null || (Double.isFinite(value) && value >= 0 && value <= 100);
    }

    /** Names come from the platform: drop control characters and bound the length. */
    private static String text(String value, String fallback) {
        String clean = value == null ? "" : value.replaceAll("\\p{Cntrl}", " ").strip();
        if (clean.isEmpty()) {
            return fallback;
        }
        return clean.length() <= 128 ? clean : clean.substring(0, 128);
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<Item> objects(UUID tenantId, UUID entityId) {
        return jdbc.query("""
                SELECT * FROM platform.hypervisor_object WHERE tenant_id = :tenant AND entity_id = :entity
                 ORDER BY object_kind, name, object_ref
                """, key(tenantId, entityId), (rs, n) -> new Item(rs.getString("object_kind"),
                rs.getString("object_ref"), rs.getString("name"), rs.getString("host_name"), rs.getString("state"),
                rs.getObject("cpu_percent", Double.class), rs.getObject("memory_percent", Double.class),
                rs.getObject("capacity_bytes", Long.class), rs.getObject("used_bytes", Long.class)));
    }

    private void finish(UUID tenantId, UUID entityId, String error, Instant now) {
        jdbc.update("""
                UPDATE platform.hypervisor_source
                   SET lease_id = NULL, lease_until = NULL, last_status = :status,
                       last_error_code = :error, last_run_at = :now,
                       consecutive_failures = CASE WHEN CAST(:error AS varchar) IS NULL THEN 0
                                                   ELSE LEAST(consecutive_failures + 1, 10) END,
                       next_run_at = CASE
                           WHEN CAST(:error AS varchar) IS NULL THEN next_run_at
                           -- 15, 30, then 60 minutes between failed logins.
                           WHEN :error = 'HYPER_AUTH_FAILED' THEN CAST(:now AS timestamptz)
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
    private String addressError(UUID tenantId, Source monitor) {
        String current = primaryAddress(tenantId, monitor.entityId()).orElse(null);
        if (current == null) {
            return "HYPER_NO_ENDPOINT";
        }
        return current.equals(monitor.address()) ? null : "HYPER_ADDRESS_CHANGED";
    }

    private void auditConfigured(UUID tenantId, String actor, Map<String, String> metadata) {
        UUID subject;
        try {
            subject = UUID.fromString(actor);
        } catch (IllegalArgumentException ex) {
            audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.HYPERVISOR_CONFIGURE,
                    AuditOutcome.SUCCESS, tenantId, "HYPERVISOR_CONFIGURED", metadata);
            return;
        }
        audit.emitUserEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.HYPERVISOR_CONFIGURE,
                AuditOutcome.SUCCESS, subject, tenantId, "HYPERVISOR_CONFIGURED", metadata);
    }

    private Optional<Source> find(UUID tenantId, UUID entityId) {
        return jdbc.query("SELECT * FROM platform.hypervisor_source WHERE tenant_id = :tenant "
                        + "AND entity_id = :entity", key(tenantId, entityId), (rs, n) -> source(rs))
                .stream().findFirst();
    }

    private static Source source(ResultSet rs) throws SQLException {
        Timestamp lastRun = rs.getTimestamp("last_run_at");
        return new Source(rs.getObject("entity_id", UUID.class), rs.getString("kind"), rs.getString("address"),
                rs.getInt("port"), rs.getObject("credential_profile_id", UUID.class), rs.getString("sensor_id"),
                rs.getInt("interval_seconds"), rs.getString("tls_policy"), rs.getString("tls_sha256"),
                rs.getBoolean("enabled"), rs.getString("last_status"), rs.getString("last_error_code"),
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
