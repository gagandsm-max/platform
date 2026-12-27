package com.platform.core.domain.ncm;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Read models returned by the NCM service. None of them carries a secret or raw configuration text. */
public final class NcmModels {

    private NcmModels() {
    }

    public record CredentialProfile(UUID profileId, UUID tenantId, String type, String displayName,
                                    String username, String authKind, String createdBy, Instant createdAt) {
    }

    public record Device(UUID tenantId, UUID entityId, String vendor, int sshPort, UUID credentialProfileId,
                         String sensorId, int intervalSeconds, String hostKeyPolicy, String hostKeySha256,
                         boolean enabled, Instant nextRunAt) {
    }

    public record Job(UUID jobId, UUID tenantId, UUID entityId, String mode, String state, String targetState,
                      String errorCode, UUID resultConfigVersionId, String requestedBy, Instant createdAt,
                      Instant updatedAt) {
    }

    public record ConfigVersion(UUID configVersionId, UUID tenantId, UUID entityId, String scope,
                                @JsonIgnore String contentDigest, long sizeBytes, UUID previousVersionId, Instant capturedAt,
                                UUID captureJobId, String sensorId) {
    }

    /**
     * Backup and change status of one configured device. {@code status} is DISABLED, FAILING (the newest
     * finished attempt failed), NEVER_BACKED_UP, STALE (no success within twice the interval) or CURRENT.
     */
    public record DeviceStatus(UUID entityId, String displayName, String vendor, boolean enabled, String sensorId,
                               int intervalSeconds, Instant nextRunAt, String hostKeyPolicy, boolean hostKeyPinned,
                               String status, String lastAttemptState, String lastErrorCode, Instant lastAttemptAt,
                               Instant lastSuccessAt, int versionCount, Instant lastChangeAt) {
    }

    public record DeviceStatusPage(List<DeviceStatus> items, int page, int limit, long total, boolean hasMore) {
    }

    /** A null version id means nothing was stored because the tenant's storage limit is reached. */
    public record CaptureResult(boolean changed, UUID configVersionId) {
    }
}
