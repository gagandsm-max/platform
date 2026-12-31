package com.platform.core.domain.ncm;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.EntityManagementEndpoint;
import com.platform.core.domain.inventory.EntityManagementEndpointService;
import com.platform.core.domain.ncm.NcmModels.CaptureResult;
import com.platform.core.domain.ncm.NcmModels.Device;
import com.platform.core.id.UuidV7;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.persistence.NcmRepository;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Hands backup work to the assigned Sensor and accepts its result. The Sensor's tenant and entity scope
 * come from server-side authority, never from the request.
 */
@Service
public class NcmSensorService {

    /** The Sensor bounds a job at 60 seconds. */
    static final Duration LEASE = Duration.ofSeconds(120);
    private static final int DUE_BATCH = 20;
    private static final Pattern ERROR_CODE = Pattern.compile("NCM_[A-Z_]{1,40}");
    private static final Pattern FINGERPRINT = Pattern.compile("SHA256:[A-Za-z0-9+/]{43}");

    private final NcmRepository repository;
    private final NcmService ncm;
    private final EntityManagementEndpointService endpoints;
    private final SecretSealer sealer;
    private final SecurityAuditEmitter audit;

    public NcmSensorService(NcmRepository repository, NcmService ncm, EntityManagementEndpointService endpoints,
                            SecretSealer sealer, SecurityAuditEmitter audit) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.ncm = Objects.requireNonNull(ncm, "ncm");
        this.endpoints = Objects.requireNonNull(endpoints, "endpoints");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** Carries the credential to the Sensor. Never log this value. */
    public record Task(UUID jobId, UUID entityId, long leaseGeneration, String vendor, String address, int port,
                       String username, String authKind, byte[] secret, String hostKeyPolicy, String hostKeySha256) {
        @Override
        public String toString() {
            return "Task[jobId=" + jobId + ", secret omitted]";
        }
    }

    public record Submission(UUID jobId, UUID entityId, long leaseGeneration, boolean succeeded, String errorCode,
                             String hostKeySha256, byte[] content) {
        @Override
        public String toString() {
            return "Submission[jobId=" + jobId + ", content omitted]";
        }
    }

    @Transactional("transactionManager")
    public Optional<Task> claim(SensorScope scope) {
        UUID tenantId = scope.tenantId();
        String sensorId = scope.sensorId();
        Instant now = now();
        repository.expireLeases(tenantId, now);
        repository.skipDisabled(tenantId, now);
        for (UUID entityId : repository.takeDueDevices(tenantId, sensorId, now, DUE_BATCH)) {
            repository.insertJob(tenantId, UuidV7.generate(), entityId, "SCHEDULED", null, "system", now);
        }
        Optional<NcmRepository.ClaimedTarget> claimed =
                repository.claimTarget(tenantId, sensorId, now, now.plus(LEASE));
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        NcmRepository.ClaimedTarget target = claimed.get();
        // Re-read under a row lock: the credential must go only to the Sensor assigned right now.
        repository.lockDevice(tenantId, target.entityId());
        Device device = repository.findDevice(tenantId, target.entityId()).orElseThrow();
        // The Sensor's role or allow-list may also have changed since the device was configured.
        if (!device.enabled() || !sensorId.equals(device.sensorId())
                || !scope.isEntityAllowed(target.entityId())
                || !repository.sensorMayServe(tenantId, sensorId, target.entityId())) {
            finishFailed(tenantId, target.jobId(), target.entityId(), "NCM_SENSOR_NOT_ALLOWED", now);
            return Optional.empty();
        }
        Optional<EntityManagementEndpoint> endpoint =
                endpoints.resolvePrimaryManagementEndpoint(tenantId, target.entityId());
        if (endpoint.isEmpty()) {
            finishFailed(tenantId, target.jobId(), target.entityId(), "NCM_NO_ENDPOINT", now);
            return Optional.empty();
        }
        NcmRepository.SealedProfile profile = repository
                .findSealedProfile(tenantId, device.credentialProfileId())
                .orElseThrow(() -> new DomainException("CREDENTIAL_PROFILE_NOT_FOUND", "Credential profile not found"));
        byte[] secret = sealer.open(
                new SecretSealer.Sealed(profile.nonce(), profile.ciphertext(), profile.keyId()),
                NcmService.secretAssociatedData(tenantId, profile.profileId()));
        audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION, AuditActions.NCM_CREDENTIAL_RELEASE,
                AuditOutcome.SUCCESS, tenantId, "NCM_CREDENTIAL_RELEASED",
                Map.of("job_id", target.jobId().toString(), "sensor_id", sensorId,
                        "credential_profile_id", profile.profileId().toString()));
        return Optional.of(new Task(target.jobId(), target.entityId(), target.leaseGeneration(), device.vendor(),
                endpoint.get().address(), device.sshPort(), profile.username(), profile.authKind(), secret,
                device.hostKeyPolicy(), device.hostKeySha256()));
    }

    /** Returns ACCEPTED, or ALREADY_ACCEPTED for a repeat of a result that was recorded. */
    @Transactional("transactionManager")
    public String submit(SensorScope scope, Submission submission) {
        UUID tenantId = scope.tenantId();
        if (submission.jobId() == null || submission.entityId() == null) {
            throw new DomainException("VALIDATION_FAILED", "job_id and entity_id are required");
        }
        NcmRepository.TargetState target = repository
                .lockTarget(tenantId, submission.jobId(), submission.entityId())
                .filter(t -> scope.sensorId().equals(t.sensorId()) && scope.isEntityAllowed(submission.entityId()))
                .orElseThrow(() -> new DomainException("NCM_JOB_NOT_FOUND", "Job not found"));
        Instant now = now();
        if (target.leaseGeneration() != submission.leaseGeneration()) {
            throw stale();
        }
        if (!"CAPTURING".equals(target.state())) {
            if ("SKIPPED".equals(target.state()) || "NCM_LEASE_EXPIRED".equals(target.errorCode())) {
                throw stale();
            }
            return "ALREADY_ACCEPTED";
        }
        if (target.leaseExpiresAt().isBefore(now)) {
            throw stale();
        }
        // The device may have been reassigned or disabled since this lease was taken.
        repository.lockDevice(tenantId, submission.entityId());
        Device device = repository.findDevice(tenantId, submission.entityId()).orElseThrow();
        if (!device.enabled() || !scope.sensorId().equals(device.sensorId())) {
            throw stale();
        }
        // A capture taken with earlier device or endpoint settings must not be recorded against new ones.
        Instant claimedAt = target.leaseExpiresAt().minus(LEASE);
        if (repository.deviceConfiguredSince(tenantId, submission.entityId(), claimedAt)
                || endpoints.list(tenantId, submission.entityId()).stream()
                        .anyMatch(endpoint -> endpoint.updatedAt().isAfter(claimedAt))) {
            throw stale();
        }
        if (!submission.succeeded()) {
            String code = submission.errorCode();
            if (code == null || !ERROR_CODE.matcher(code).matches()) {
                throw new DomainException("VALIDATION_FAILED", "error_code is not a recognised NCM code");
            }
            finishFailed(tenantId, submission.jobId(), submission.entityId(), code, now);
            // As SSH clients do, a first key is pinned once seen, even if login or the command then fails.
            if (!"NCM_HOST_KEY_MISMATCH".equals(code)) {
                pinFirstHostKey(tenantId, submission);
            }
            return "ACCEPTED";
        }
        byte[] content = submission.content();
        if (content == null || content.length == 0 || content.length > NcmService.MAX_CONFIG_BYTES) {
            throw new DomainException("VALIDATION_FAILED", "Captured configuration is empty or larger than 4 MiB");
        }
        String text = NcmVendor.fromId(device.vendor()).normalise(new String(content, StandardCharsets.UTF_8));
        String unusable = text.isEmpty() ? "NCM_OUTPUT_EMPTY"
                : text.getBytes(StandardCharsets.UTF_8).length > NcmService.MAX_CONFIG_BYTES + 1
                        ? "NCM_OUTPUT_TOO_LARGE" : null;
        if (unusable != null) {
            finishFailed(tenantId, submission.jobId(), submission.entityId(), unusable, now);
            return "ACCEPTED";
        }
        CaptureResult result = ncm.recordCapture(tenantId, submission.entityId(), content, scope.sensorId(),
                submission.jobId());
        pinFirstHostKey(tenantId, submission);
        if (result.configVersionId() == null) {
            finishFailed(tenantId, submission.jobId(), submission.entityId(), "NCM_STORAGE_LIMIT", now);
            return "ACCEPTED";
        }
        boolean unchanged = !result.changed() && !isFirstVersion(tenantId, submission, result);
        repository.finishTarget(tenantId, submission.jobId(), submission.entityId(),
                unchanged ? "UNCHANGED" : "STORED", null, result.configVersionId(), now);
        return "ACCEPTED";
    }

    /** Records the key only for ACCEPT_NEW devices that have none yet. */
    private void pinFirstHostKey(UUID tenantId, Submission submission) {
        String fingerprint = submission.hostKeySha256();
        if (fingerprint != null && FINGERPRINT.matcher(fingerprint).matches()) {
            repository.rememberHostKey(tenantId, submission.entityId(), fingerprint);
        }
    }

    /** A first backup stores a version although nothing "changed". */
    private boolean isFirstVersion(UUID tenantId, Submission submission, CaptureResult result) {
        return repository.findVersion(tenantId, result.configVersionId())
                .map(version -> submission.jobId().equals(version.captureJobId()))
                .orElse(false);
    }

    private void finishFailed(UUID tenantId, UUID jobId, UUID entityId, String code, Instant now) {
        repository.finishTarget(tenantId, jobId, entityId, "FAILED", code, null, now);
    }

    private static DomainException stale() {
        return new DomainException("NCM_LEASE_STALE", "The job lease is no longer held");
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
