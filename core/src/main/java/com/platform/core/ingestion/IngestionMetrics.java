package com.platform.core.ingestion;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class IngestionMetrics {
    private final AtomicLong batchesReceived = new AtomicLong(0);
    private final AtomicLong batchesRejected = new AtomicLong(0);
    private final AtomicLong batchesReplayed = new AtomicLong(0);
    private final AtomicLong recordsAccepted = new AtomicLong(0);

    private final AtomicLong kafkaPublishes = new AtomicLong(0);
    private final AtomicLong kafkaPublishTotalMs = new AtomicLong(0);
    private final AtomicLong kafkaFailures = new AtomicLong(0);

    private final AtomicLong clickHouseInserts = new AtomicLong(0);
    private final AtomicLong clickHouseInsertTotalMs = new AtomicLong(0);
    private final AtomicLong clickHouseFailures = new AtomicLong(0);

    private final AtomicLong consumerPoisonEvents = new AtomicLong(0);
    private final AtomicBoolean consumerDegraded = new AtomicBoolean(false);
    private final AtomicReference<String> consumerDegradedReason = new AtomicReference<>("");

    private final AtomicLong previousBatchPending = new AtomicLong(0);
    private final AtomicLong replayConflicts = new AtomicLong(0);
    private final AtomicLong sequenceGaps = new AtomicLong(0);
    private final AtomicLong sequenceRegressions = new AtomicLong(0);
    private final AtomicLong streamMismatches = new AtomicLong(0);
    private final AtomicLong publisherLeaseContentions = new AtomicLong(0);
    private final AtomicLong finalizeFailures = new AtomicLong(0);
    private final AtomicLong pendingReservationsObserved = new AtomicLong(0);
    private final AtomicLong flowRecordsDropped = new AtomicLong(0);
    private final AtomicLong flowOversizedDropped = new AtomicLong(0);

    private final AtomicReference<Instant> lastPersistenceTimestamp = new AtomicReference<>(null);
    private final AtomicReference<String> lastError = new AtomicReference<>("");

    public void recordBatchReceived() {
        batchesReceived.incrementAndGet();
    }

    public void recordBatchRejected(String errorCode) {
        batchesRejected.incrementAndGet();
        lastError.set(errorCode);
    }

    public void recordBatchReplayed() {
        batchesReplayed.incrementAndGet();
    }

    public void recordDuplicateReplay() {
        recordBatchReplayed();
    }

    public void recordKafkaPublish(int count, long durationMs) {
        recordsAccepted.addAndGet(count);
        kafkaPublishes.incrementAndGet();
        kafkaPublishTotalMs.addAndGet(durationMs);
        lastPersistenceTimestamp.set(Instant.now());
    }

    public void recordKafkaFailure(String errorCode) {
        kafkaFailures.incrementAndGet();
        lastError.set(stableOrEmpty(errorCode));
    }

    public void recordClickHouseInsert(long count, long durationMs) {
        clickHouseInserts.addAndGet(count);
        clickHouseInsertTotalMs.addAndGet(durationMs);
        lastPersistenceTimestamp.set(Instant.now());
    }

    public void recordClickHouseFailure(String errorCode) {
        clickHouseFailures.incrementAndGet();
        lastError.set(stableOrEmpty(errorCode));
    }

    public void recordConsumerPoisonEvent(String topic, long offset, String error) {
        consumerPoisonEvents.incrementAndGet();
        consumerDegraded.set(true);
        consumerDegradedReason.set(com.platform.core.logging.CoreSupportabilityEventCodes.TELEMETRY_POISON_EVENT);
        lastError.set(com.platform.core.logging.CoreSupportabilityEventCodes.TELEMETRY_POISON_EVENT);
    }

    /**
     * Records a malformed/rejected flow message that was skipped and offset-acknowledged
     * without stalling the partition or latching consumer readiness as permanently degraded.
     */
    public void recordFlowConsumerPoisonSkipped() {
        consumerPoisonEvents.incrementAndGet();
        lastError.set(com.platform.core.logging.CoreSupportabilityEventCodes.TELEMETRY_POISON_EVENT);
    }

    public void recordConsumerDegraded(String reasonCode) {
        consumerDegraded.set(true);
        consumerDegradedReason.set(stableOrEmpty(reasonCode));
    }

    public void recordConsumerHealthy() {
        consumerDegraded.set(false);
        consumerDegradedReason.set("");
    }

    public void recordPreviousBatchPending() { previousBatchPending.incrementAndGet(); }
    public void recordReplayConflict() { replayConflicts.incrementAndGet(); }
    public void recordSequenceGap() { sequenceGaps.incrementAndGet(); }
    public void recordSequenceRegression() { sequenceRegressions.incrementAndGet(); }
    public void recordStreamMismatch() { streamMismatches.incrementAndGet(); }
    public void recordPublisherLeaseContention() { publisherLeaseContentions.incrementAndGet(); }
    public void recordFinalizeFailure(String errorCode) {
        finalizeFailures.incrementAndGet();
        lastError.set(stableOrEmpty(errorCode));
    }
    public void recordPendingReservationObserved() { pendingReservationsObserved.incrementAndGet(); }
    public void recordFlowDropped(String errorCode) {
        flowRecordsDropped.incrementAndGet();
        if ("ERR_RECORD_TOO_LARGE".equals(errorCode)) {
            flowOversizedDropped.incrementAndGet();
        }
    }

    public long getBatchesReceived() { return batchesReceived.get(); }
    public long getBatchesRejected() { return batchesRejected.get(); }
    public long getBatchesReplayed() { return batchesReplayed.get(); }
    public long getRecordsAccepted() { return recordsAccepted.get(); }

    public long getKafkaPublishes() { return kafkaPublishes.get(); }
    public long getKafkaPublishTotalMs() { return kafkaPublishTotalMs.get(); }
    public long getKafkaFailures() { return kafkaFailures.get(); }

    public long getClickHouseInserts() { return clickHouseInserts.get(); }
    public long getClickHouseInsertTotalMs() { return clickHouseInsertTotalMs.get(); }
    public long getClickHouseFailures() { return clickHouseFailures.get(); }

    public long getConsumerPoisonEvents() { return consumerPoisonEvents.get(); }
    public boolean isConsumerDegraded() { return consumerDegraded.get(); }
    public String getConsumerDegradedReason() { return consumerDegradedReason.get(); }

    public long getPreviousBatchPending() { return previousBatchPending.get(); }
    public long getReplayConflicts() { return replayConflicts.get(); }
    public long getSequenceGaps() { return sequenceGaps.get(); }
    public long getSequenceRegressions() { return sequenceRegressions.get(); }
    public long getStreamMismatches() { return streamMismatches.get(); }
    public long getPublisherLeaseContentions() { return publisherLeaseContentions.get(); }
    public long getFinalizeFailures() { return finalizeFailures.get(); }
    public long getPendingReservationsObserved() { return pendingReservationsObserved.get(); }
    public long getFlowRecordsDropped() { return flowRecordsDropped.get(); }
    public long getFlowOversizedDropped() { return flowOversizedDropped.get(); }

    public Instant getLastPersistenceTimestamp() { return lastPersistenceTimestamp.get(); }
    public String getLastError() { return lastError.get(); }

    private static String stableOrEmpty(String code) {
        return code == null ? "" : code;
    }
}
