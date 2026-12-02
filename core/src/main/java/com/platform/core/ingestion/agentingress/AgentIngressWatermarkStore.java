package com.platform.core.ingestion.agentingress;

import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import com.platform.core.ingestion.agentingress.dto.AgentIngressRecord;

import java.util.UUID;
import java.util.List;
import java.util.function.Supplier;
import com.platform.core.ingestion.dto.CanonicalObservation;

public interface AgentIngressWatermarkStore {

    long PUBLISHER_LEASE_SECONDS = 60L;

    ReplayReservation reserveBatch(
            UUID tenantId,
            String sensorId,
            String streamId,
            long firstSeq,
            long lastSeq,
            String checksum,
            String batchId,
            String correlationId
    );

    /** Bind the exact encoded request for new dispositions; null legacy digests remain replayable. */
    default ReplayReservation reserveBatchWithBody(
            UUID tenantId, String sensorId, String streamId, long firstSeq, long lastSeq,
            String checksum, String batchId, String correlationId, String requestSha256
    ) {
        return reserveBatch(tenantId, sensorId, streamId, firstSeq, lastSeq,
                checksum, batchId, correlationId);
    }

    /** Clear only this unclaimed, never-published pending generation. False means custody stays retryable. */
    boolean releaseUnpublishedPending(
            UUID tenantId, String sensorId, String streamId, long firstSeq, long lastSeq,
            String checksum, String batchId, String correlationId, String requestSha256,
            UUID pendingReservationId
    );

    ReplayReservation terminallyRejectIdentityConflict(
            UUID tenantId, String sensorId, String streamId, long sequence,
            String checksum, String batchId, String correlationId,
            AgentIngressRecord record, UUID entityId, Long bindingVersion
    );

    boolean terminalReplayMatchesRecord(UUID tenantId, String sensorId,
            UUID dispositionId, AgentIngressRecord record);

    /**
     * Authority checkpoint after validation. {@code counterObservations} carry exact Counter64
     * values that must participate in the canonical digest and Kafka publication batch.
     */
    record AuthorityCheckpoint(List<CanonicalObservation> observations,
            List<com.platform.core.ingestion.dto.CanonicalCounterObservation> counterObservations,
            List<PendingCanonicalBindingV1> bindings, String canonicalBatchSha256) {
        public AuthorityCheckpoint {
            observations = observations == null ? List.of() : List.copyOf(observations);
            counterObservations = counterObservations == null
                    ? List.of() : List.copyOf(counterObservations);
            bindings = bindings == null ? List.of() : List.copyOf(bindings);
        }

        /** Numeric-only checkpoint (pre-Counter64 Agent path callers). */
        public AuthorityCheckpoint(List<CanonicalObservation> observations,
                List<PendingCanonicalBindingV1> bindings, String canonicalBatchSha256) {
            this(observations, List.of(), bindings, canonicalBatchSha256);
        }

        public boolean hasCanonicalObservations() {
            return !observations.isEmpty() || !counterObservations.isEmpty();
        }
    }

    /** Validate and persist all authority evidence in one exact-reservation transaction. */
    default AuthorityCheckpoint checkpointAuthority(UUID tenantId, String sensorId, String streamId,
            long firstSeq, long lastSeq, String checksum, String batchId, String correlationId,
            String requestSha256, UUID reservationId, Supplier<AuthorityCheckpoint> validate) {
        return null;
    }

    default PublisherClaimResult claimPublisherLeaseExact(UUID tenantId, String sensorId,
            String streamId, long firstSeq, long lastSeq, String checksum, String batchId,
            String correlationId, String requestSha256, UUID reservationId) {
        return PublisherClaimResult.rejected("ERR_AGENT_AUTHORITY_CHECKPOINT_REQUIRED",
                "Exact authority checkpoint support is required for Agent-ingress publisher claim");
    }

    PublisherClaimResult claimPublisherLease(
            UUID tenantId,
            String sensorId,
            String streamId,
            long firstSeq,
            long lastSeq,
            String checksum,
            String batchId,
            String correlationId
    );

    void releasePublisherLease(
            UUID tenantId,
            String sensorId,
            String streamId,
            long firstSeq,
            long lastSeq,
            String checksum,
            String batchId,
            String correlationId,
            UUID ownerToken,
            long publisherEpoch
    );

    void finalizeReservedBatch(
            UUID tenantId,
            String sensorId,
            String streamId,
            long firstSeq,
            long lastSeq,
            String checksum,
            String batchId,
            String correlationId,
            UUID ownerToken,
            long publisherEpoch
    );
}
