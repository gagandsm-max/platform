package com.platform.core.domain.ncm;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.NcmModels.DeviceStatus;
import com.platform.core.domain.ncm.NcmModels.DeviceStatusPage;
import com.platform.core.domain.ncm.NcmModels.CaptureResult;
import com.platform.core.domain.ncm.NcmModels.ConfigVersion;
import com.platform.core.domain.ncm.NcmModels.CredentialProfile;
import com.platform.core.domain.ncm.NcmModels.Device;
import com.platform.core.domain.ncm.NcmModels.Job;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.EntityRepository;
import com.platform.core.persistence.NcmRepository;
import com.platform.core.security.audit.AuditAction;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

@Service
public class NcmService {

    public static final int MAX_CONFIG_BYTES = 4 * 1024 * 1024;
    public static final int MAX_VERSIONS_PER_DEVICE = 100;
    public static final int MIN_INTERVAL_SECONDS = 300;
    public static final int DEFAULT_INTERVAL_SECONDS = 86_400;
    private static final int MAX_INTERVAL_SECONDS = 2_592_000;
    private static final int MAX_SECRET_BYTES = 16 * 1024;
    private static final int LIST_LIMIT = 200;
    private static final String SCOPE_RUNNING = "RUNNING";
    /** OpenSSH form printed by ssh-keygen -lf: "SHA256:" and 43 base64 characters. */
    private static final Pattern FINGERPRINT = Pattern.compile("SHA256:[A-Za-z0-9+/]{43}");

    private final NcmRepository repository;
    private final EntityRepository entities;
    private final SecretSealer sealer;
    private final SecurityAuditEmitter audit;

    public NcmService(NcmRepository repository, EntityRepository entities, SecretSealer sealer,
                      SecurityAuditEmitter audit) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    @Value("${platform.ncm.max-stored-bytes:5368709120}")
    private long maxStoredBytes = 5L * 1024 * 1024 * 1024;

    void setMaxStoredBytes(long bytes) {
        this.maxStoredBytes = bytes;
    }

    public static String secretAssociatedData(UUID tenantId, UUID profileId) {
        return "credential_profile|" + tenantId + "|" + profileId;
    }

    private static String contentAssociatedData(UUID tenantId, UUID contentId) {
        return "ncm_config_content|" + tenantId + "|" + contentId;
    }

    @Transactional("transactionManager")
    public CredentialProfile createProfile(UUID tenantId, String displayName, String username, String authKind,
                                           String secret) {
        String name = required(displayName, "displayName", 128);
        String user = required(username, "username", 128);
        if (!"PASSWORD".equals(authKind) && !"PRIVATE_KEY".equals(authKind)) {
            throw new DomainException("VALIDATION_FAILED", "authKind must be PASSWORD or PRIVATE_KEY");
        }
        if (secret == null || secret.isEmpty()
                || secret.getBytes(StandardCharsets.UTF_8).length > MAX_SECRET_BYTES) {
            throw new DomainException("VALIDATION_FAILED", "secret is required and must be at most 16 KiB");
        }
        CredentialProfile profile = new CredentialProfile(UuidV7.generate(), tenantId, "SSH", name, user, authKind,
                actor(), now());
        SecretSealer.Sealed sealed = sealer.seal(secret.getBytes(StandardCharsets.UTF_8),
                secretAssociatedData(tenantId, profile.profileId()));
        repository.insertProfile(profile, sealed.nonce(), sealed.ciphertext(), sealed.keyId());
        emit(tenantId, AuditActions.NCM_CREDENTIAL_PROFILE_CREATE, "NCM_CREDENTIAL_PROFILE_CREATED",
                Map.of("credential_profile_id", profile.profileId().toString()));
        return profile;
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<CredentialProfile> listProfiles(UUID tenantId) {
        return repository.listProfiles(tenantId, LIST_LIMIT);
    }

    @Transactional("transactionManager")
    public Device configureDevice(UUID tenantId, UUID entityId, String vendor, Integer sshPort,
                                  UUID credentialProfileId, String sensorId, Integer intervalSeconds,
                                  String hostKeyPolicy, String hostKeySha256, Boolean enabled) {
        requireEntity(tenantId, entityId);
        NcmVendor known = NcmVendor.fromId(vendor);
        int port = sshPort == null ? 22 : sshPort;
        int interval = intervalSeconds == null ? DEFAULT_INTERVAL_SECONDS : intervalSeconds;
        String policy = hostKeyPolicy == null ? "STRICT" : hostKeyPolicy;
        String fingerprint = hostKeySha256 == null || hostKeySha256.isBlank() ? null : hostKeySha256.trim();
        if (port < 1 || port > 65_535) {
            throw new DomainException("VALIDATION_FAILED", "sshPort is out of range");
        }
        if (interval < MIN_INTERVAL_SECONDS || interval > MAX_INTERVAL_SECONDS) {
            throw new DomainException("VALIDATION_FAILED", "intervalSeconds must be between 300 and 2592000");
        }
        if (!"STRICT".equals(policy) && !"ACCEPT_NEW".equals(policy)) {
            throw new DomainException("VALIDATION_FAILED", "hostKeyPolicy must be STRICT or ACCEPT_NEW");
        }
        if (fingerprint != null && !FINGERPRINT.matcher(fingerprint).matches()) {
            throw new DomainException("VALIDATION_FAILED", "hostKeySha256 must be in the form SHA256:<43 characters>");
        }
        if ("STRICT".equals(policy) && fingerprint == null) {
            throw new DomainException("VALIDATION_FAILED", "STRICT host key policy requires hostKeySha256");
        }
        if (credentialProfileId == null || !repository.profileExists(tenantId, credentialProfileId)) {
            throw new DomainException("CREDENTIAL_PROFILE_NOT_FOUND", "Credential profile not found");
        }
        String sensor = required(sensorId, "sensorId", 128);
        if (!repository.sensorMayServe(tenantId, sensor, entityId)) {
            throw new DomainException("VALIDATION_FAILED", "Sensor is not an active Sensor allowed for this entity");
        }
        Instant now = now();
        Device device = new Device(tenantId, entityId, known.id(), port, credentialProfileId, sensor, interval,
                policy, fingerprint, enabled == null || enabled, now);
        repository.upsertDevice(device, actor(), now);
        emit(tenantId, AuditActions.NCM_DEVICE_CONFIGURE, "NCM_DEVICE_CONFIGURED",
                Map.of("entity_id", entityId.toString(), "sensor_id", sensor, "host_key_policy", policy));
        return device;
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public Device getDevice(UUID tenantId, UUID entityId) {
        return repository.findDevice(tenantId, entityId)
                .orElseThrow(() -> new DomainException("NCM_DEVICE_NOT_FOUND", "NCM device not configured"));
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public DeviceStatusPage listDeviceStatus(UUID tenantId, int page, int limit) {
        if (page < 1 || page > 1_000_000 || limit < 1 || limit > 100) {
            throw new DomainException("VALIDATION_FAILED", "page must be positive and limit between 1 and 100");
        }
        long total = repository.countDevices(tenantId);
        long offset = (page - 1L) * limit;
        List<DeviceStatus> items = repository.listDeviceStatus(tenantId, now(), limit, offset);
        return new DeviceStatusPage(items, page, limit, total, offset + items.size() < total);
    }

    /** Queues an on-demand backup. A second open request for the same entity is a conflict. */
    @Transactional("transactionManager")
    public UUID requestBackup(UUID tenantId, UUID entityId, String reason) {
        Device device = getDevice(tenantId, entityId);
        if (!device.enabled()) {
            throw new DomainException("VALIDATION_FAILED", "NCM device is disabled");
        }
        if (reason != null && reason.length() > 1000) {
            throw new DomainException("VALIDATION_FAILED", "reason is too long");
        }
        // An abandoned lease would otherwise block this request until some Sensor polls again.
        repository.expireLeases(tenantId, now());
        UUID jobId = UuidV7.generate();
        repository.insertJob(tenantId, jobId, entityId, "ON_DEMAND", reason, actor(), now());
        emit(tenantId, AuditActions.NCM_JOB_CREATE, "NCM_JOB_CREATED",
                Map.of("job_id", jobId.toString(), "entity_id", entityId.toString()));
        return jobId;
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<Job> listJobs(UUID tenantId) {
        return repository.listJobs(tenantId, LIST_LIMIT);
    }

    /**
     * Stores a captured configuration if it differs from the newest stored version. The caller has already
     * established that this Sensor holds the job for this tenant and entity.
     */
    @Transactional("transactionManager")
    public CaptureResult recordCapture(UUID tenantId, UUID entityId, byte[] captured, String sensorId, UUID jobId) {
        if (captured == null || captured.length == 0 || captured.length > MAX_CONFIG_BYTES) {
            throw new DomainException("VALIDATION_FAILED", "Captured configuration is empty or larger than 4 MiB");
        }
        Device device = getDevice(tenantId, entityId);
        repository.lockDevice(tenantId, entityId);
        String text = NcmVendor.fromId(device.vendor()).normalise(new String(captured, StandardCharsets.UTF_8));
        if (text.isEmpty()) {
            throw new DomainException("VALIDATION_FAILED", "Captured configuration has no content");
        }
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        // Invalid input bytes grow when decoded; a version larger than the limit could never be read back.
        if (plain.length > MAX_CONFIG_BYTES + 1) {
            throw new DomainException("VALIDATION_FAILED", "Captured configuration is larger than 4 MiB as text");
        }
        String digest = sealer.contentDigest(plain);
        ConfigVersion latest = repository.listVersions(tenantId, entityId, 1).stream().findFirst().orElse(null);
        if (latest != null && latest.contentDigest().equals(digest)) {
            return new CaptureResult(false, latest.configVersionId());
        }
        Instant capturedAt = now();
        if (latest != null && !capturedAt.isAfter(latest.capturedAt())) {
            capturedAt = latest.capturedAt().plus(1, ChronoUnit.MICROS);
        }
        UUID contentId = UuidV7.generate();
        SecretSealer.Sealed sealed = sealer.seal(gzip(plain), contentAssociatedData(tenantId, contentId));
        // Core has no volume watermark yet, so configuration storage carries its own bound per tenant.
        repository.lockTenantStorage(tenantId);
        if (repository.storedContentBytes(tenantId) + sealed.ciphertext().length > maxStoredBytes) {
            emit(tenantId, AuditActions.NCM_CONFIG_STORE_REFUSED, "NCM_STORAGE_LIMIT",
                    Map.of("entity_id", entityId.toString()));
            return new CaptureResult(false, null);
        }
        ConfigVersion version = new ConfigVersion(UuidV7.generate(), tenantId, entityId, SCOPE_RUNNING, digest,
                plain.length, latest == null ? null : latest.configVersionId(), capturedAt, jobId, sensorId);
        repository.insertVersion(version, new NcmRepository.SealedContent(
                contentId, sealed.nonce(), sealed.ciphertext(), sealed.keyId()));
        repository.pruneVersions(tenantId, entityId, MAX_VERSIONS_PER_DEVICE);
        return new CaptureResult(latest != null, version.configVersionId());
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<ConfigVersion> listVersions(UUID tenantId, UUID entityId) {
        requireEntity(tenantId, entityId);
        return repository.listVersions(tenantId, entityId, LIST_LIMIT);
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<ConfigVersion> listChanges(UUID tenantId) {
        return repository.listChanges(tenantId, LIST_LIMIT);
    }

    public record VersionContent(ConfigVersion version, String redactedContent) {
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public VersionContent getContent(UUID tenantId, UUID entityId, UUID versionId) {
        ConfigVersion version = requireVersion(tenantId, versionId);
        if (!version.entityId().equals(entityId)) {
            throw new DomainException("NCM_CONFIG_NOT_FOUND", "Configuration version not found");
        }
        String content = String.join("\n", redactedLines(version));
        emit(tenantId, AuditActions.NCM_CONFIG_READ, "NCM_CONFIG_READ",
                Map.of("config_version_id", versionId.toString()));
        return new VersionContent(version, content.isEmpty() ? "" : content + "\n");
    }

    /** Unified diff of two versions of one entity, with secrets replaced by keyed digests. */
    @Transactional(value = "transactionManager", readOnly = true)
    public String diff(UUID tenantId, UUID fromId, UUID toId) {
        ConfigVersion from = requireVersion(tenantId, fromId);
        ConfigVersion to = requireVersion(tenantId, toId);
        if (!from.entityId().equals(to.entityId())) {
            throw new DomainException("VALIDATION_FAILED", "Versions belong to different entities");
        }
        String diff = UnifiedDiff.of(fromId.toString(), redactedLines(from), toId.toString(), redactedLines(to));
        emit(tenantId, AuditActions.NCM_CONFIG_READ, "NCM_CONFIG_DIFF_READ",
                Map.of("config_version_id", toId.toString()));
        return diff;
    }

    private List<String> redactedLines(ConfigVersion version) {
        NcmRepository.SealedContent content = repository
                .findContent(version.tenantId(), version.configVersionId())
                .orElseThrow(() -> new DomainException("NCM_CONFIG_NOT_FOUND", "Configuration version not found"));
        byte[] compressed = sealer.open(
                new SecretSealer.Sealed(content.nonce(), content.ciphertext(), content.keyId()),
                contentAssociatedData(version.tenantId(), content.contentId()));
        return ConfigRedactor.redact(new String(gunzip(compressed), StandardCharsets.UTF_8).lines().toList(),
                sealer::redactionTag);
    }

    private ConfigVersion requireVersion(UUID tenantId, UUID versionId) {
        return repository.findVersion(tenantId, versionId)
                .orElseThrow(() -> new DomainException("NCM_CONFIG_NOT_FOUND", "Configuration version not found"));
    }

    private void requireEntity(UUID tenantId, UUID entityId) {
        entities.findByTenantAndId(tenantId, entityId)
                .orElseThrow(() -> new DomainException("ENTITY_NOT_FOUND", "Entity not found"));
    }

    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new DomainException("VALIDATION_FAILED", field + " is required and must be at most " + max);
        }
        return value.trim();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static String actor() {
        try {
            return PlatformSecurityContext.requirePrincipal().subjectId();
        } catch (RuntimeException ex) {
            return "system";
        }
    }

    private void emit(UUID tenantId, AuditAction action, String reason, Map<String, String> metadata) {
        audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, action, AuditOutcome.SUCCESS, tenantId,
                reason, metadata);
    }

    private static byte[] gzip(byte[] plain) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream zip = new GZIPOutputStream(out)) {
                zip.write(plain);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] gunzip(byte[] compressed) {
        try (GZIPInputStream zip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] plain = zip.readNBytes(MAX_CONFIG_BYTES + 2);
            if (plain.length > MAX_CONFIG_BYTES + 1) {
                throw new DomainException("DATA_INTEGRITY_ERROR", "Stored configuration exceeds the size limit");
            }
            return plain;
        } catch (IOException e) {
            throw new DomainException("DATA_INTEGRITY_ERROR", "Stored configuration cannot be decompressed");
        }
    }
}
