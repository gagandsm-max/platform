package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.logging.CoreSupportabilityEventCodes;
import com.platform.core.logging.SupportabilityMdc;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class ClickHouseTelemetryConsumer {
    private static final Logger log = LoggerFactory.getLogger(ClickHouseTelemetryConsumer.class);
    private static final String ERR_KAFKA_POISON_EVENT = "ERR_KAFKA_POISON_EVENT";
    /** flow_record_raw is partitioned by UTC day and ClickHouse refuses more than 100 partitions per insert. */
    static final int MAX_FLOW_DAYS_PER_INSERT = 100;
    /** More unclassified single-row failures than this in one poll is treated as a server problem. */
    static final int MAX_UNCLASSIFIED_FLOW_SKIPS = 10;

    private final ClickHouseClient clickHouseClient;
    private final ObjectMapper objectMapper;
    private final IngestionMetrics metrics;
    private final int maxRetries;
    private final long backoffMs;
    private final int flowMaxBatchSize;

    public ClickHouseTelemetryConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics
    ) {
        this(clickHouseClient, objectMapper, metrics, 5, 200, 500);
    }

    public ClickHouseTelemetryConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics,
            int maxRetries,
            long backoffMs
    ) {
        this(clickHouseClient, objectMapper, metrics, maxRetries, backoffMs, 500);
    }

    @Autowired
    public ClickHouseTelemetryConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics,
            @Value("${platform.telemetry.consumer.max-retries:5}") int maxRetries,
            @Value("${platform.telemetry.consumer.backoff-ms:200}") long backoffMs,
            @Value("${platform.telemetry.flow.consumer.max-batch-size:500}") int flowMaxBatchSize
    ) {
        this.clickHouseClient = clickHouseClient;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
        this.maxRetries = maxRetries;
        this.backoffMs = backoffMs;
        this.flowMaxBatchSize = boundFlowBatchSize(flowMaxBatchSize);
    }

    static int boundFlowBatchSize(int requested) {
        if (requested < 1) {
            return 1;
        }
        return Math.min(requested, 2000);
    }

    /**
     * Inserts one Kafka poll of metric telemetry with one ClickHouse insert per table, and acknowledges
     * the poll only after both are stored. One insert per record cannot keep up with a few hundred devices.
     * A malformed record, or one ClickHouse rejects, still halts its partition at that record: the rows
     * before it are stored and {@link BatchListenerFailedException} lets only their offsets commit.
     */
    @KafkaListener(
            topics = "${platform.ingestion.kafka.topic:telemetry.numeric.v1}",
            groupId = "${spring.kafka.consumer.group-id:platform-core-group}",
            autoStartup = "${platform.telemetry.consumer.enabled:false}",
            containerFactory = "telemetryKafkaListenerContainerFactory"
    )
    public void consumeBatch(List<ConsumerRecord<String, String>> records, Acknowledgment acknowledgment) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<CanonicalObservation> numeric = new ArrayList<>(records.size());
        List<CanonicalCounterObservation> counters = new ArrayList<>(records.size());
        int poison = -1;
        Exception poisonCause = null;
        for (int i = 0; i < records.size(); i++) {
            try {
                Object observation = parseMetric(records.get(i).value());
                if (observation instanceof CanonicalCounterObservation counter) {
                    counters.add(counter);
                } else {
                    numeric.add((CanonicalObservation) observation);
                }
            } catch (Exception e) {
                poison = i;
                poisonCause = poisonFailure(records.get(i), e);
                break;
            }
        }

        int stored = poison < 0 ? records.size() : poison;
        if (stored > 0) {
            try {
                if (!numeric.isEmpty()) {
                    clickHouseClient.insertNumericBatch(numeric);
                }
                if (!counters.isEmpty()) {
                    clickHouseClient.insertCounterBatch(counters);
                }
                metrics.recordConsumerHealthy();
            } catch (Exception batchFailure) {
                // One at a time, with the usual retries, finds the record that cannot be stored.
                for (int i = 0; i < stored; i++) {
                    try {
                        consume(records.get(i), null);
                    } catch (RuntimeException e) {
                        throw new BatchListenerFailedException("Metric telemetry was not stored", e, i);
                    }
                }
            }
        }
        if (poison >= 0) {
            throw new BatchListenerFailedException("Malformed Kafka telemetry message", poisonCause, poison);
        }
        if (acknowledgment != null) {
            acknowledgment.acknowledge();
        }
    }

    /** Stores one record; acknowledges it only after it is stored. */
    public void consume(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        final Runnable insert;
        try {
            insert = resolveInsert(record.value());
        } catch (Exception e) {
            throw poisonFailure(record, e);
        }

        persistWithRetries(record, acknowledgment, insert, false);
    }

    private IngestionException poisonFailure(ConsumerRecord<String, String> record, Exception e) {
        logPoisonEvent(record, e);
        metrics.recordConsumerPoisonEvent(record.topic(), record.offset(), e.getClass().getSimpleName());
        return new IngestionException(
                org.springframework.http.HttpStatus.BAD_REQUEST,
                ERR_KAFKA_POISON_EVENT,
                "Malformed Kafka telemetry message at offset " + record.offset()
        );
    }

    /**
     * Inserts one Kafka poll as ClickHouse batches and acknowledges the poll only after
     * every accepted row in that poll has been stored. Poison rows are skipped and are
     * not acknowledged ahead of a failed batch.
     */
    @KafkaListener(
            topics = "${platform.ingestion.kafka.flow-topic:telemetry.flow.v1}",
            groupId = "${spring.kafka.consumer.flow-group-id:platform-core-flow-group}",
            autoStartup = "${platform.telemetry.flow.consumer.enabled:${platform.telemetry.consumer.enabled:false}}",
            containerFactory = "flowKafkaListenerContainerFactory"
    )
    public void consumeFlow(List<ConsumerRecord<String, String>> records, Acknowledgment acknowledgment) {
        if (records == null || records.isEmpty()) {
            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
            return;
        }

        List<CanonicalFlowRecord> accepted = new ArrayList<>(records.size());
        ConsumerRecord<String, String> anchor = records.get(0);
        for (ConsumerRecord<String, String> record : records) {
            try {
                CanonicalFlowRecord flow = parseAndValidateFlowRecord(record == null ? null : record.value());
                requireNotAheadOfBroker(flow, record.timestamp());
                accepted.add(flow);
            } catch (Exception e) {
                noteSkippedFlowRecord(record, e);
            }
        }

        if (!accepted.isEmpty()) {
            persistFlowBatchWithRetries(anchor, accepted);
        }
        if (acknowledgment != null) {
            acknowledgment.acknowledge();
        }
        if (!accepted.isEmpty()) {
            metrics.recordConsumerHealthy();
        }
    }

    private void persistWithRetries(
            ConsumerRecord<String, String> record,
            Acknowledgment acknowledgment,
            Runnable insert,
            boolean skipPermanentRejection
    ) {
        Exception lastException = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                insert.run();
                if (acknowledgment != null) {
                    acknowledgment.acknowledge();
                }
                metrics.recordConsumerHealthy();
                return;
            } catch (ClickHouseClient.ClickHouseRejectedRecordException rejected) {
                if (skipPermanentRejection) {
                    skipBadFlowRecord(record, acknowledgment, rejected);
                    return;
                }
                lastException = rejected;
            } catch (Exception e) {
                if (skipPermanentRejection && findRejectedCause(e) != null) {
                    skipBadFlowRecord(record, acknowledgment, findRejectedCause(e));
                    return;
                }
                lastException = e;
            }
            final int attemptNumber = attempt;
            final String failureClass = lastException.getClass().getSimpleName();
            SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.CLICKHOUSE_INSERT_FAILED, () ->
                    log.warn(
                            "ClickHouse insert attempt {}/{} failed for topic={} partition={} offset={} failureClass={}",
                            attemptNumber,
                            maxRetries,
                            record.topic(),
                            record.partition(),
                            record.offset(),
                            failureClass
                    )
            );
            if (attempt < maxRetries) {
                sleepBackoff(attempt);
            }
        }

        metrics.recordConsumerDegraded(CoreSupportabilityEventCodes.TELEMETRY_CLICKHOUSE_UNAVAILABLE);
        final String exhaustedFailureClass = lastException == null
                ? "unknown"
                : lastException.getClass().getSimpleName();
        SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.TELEMETRY_RETRIES_EXHAUSTED, () ->
                log.error(
                        "ClickHouse retries exhausted for topic={} partition={} offset={} attempts={} failureClass={}. Offset will NOT progress.",
                        record.topic(),
                        record.partition(),
                        record.offset(),
                        maxRetries,
                        exhaustedFailureClass
                )
        );
        throw new RuntimeException(
                "ClickHouse persistence unavailable; stopping offset progression at offset " + record.offset(),
                lastException
        );
    }

    private void persistFlowBatchWithRetries(
            ConsumerRecord<String, String> anchor,
            List<CanonicalFlowRecord> accepted
    ) {
        int[] unclassifiedSkips = {0};
        for (int start = 0; start < accepted.size(); start += flowMaxBatchSize) {
            int end = Math.min(accepted.size(), start + flowMaxBatchSize);
            for (List<CanonicalFlowRecord> chunk : splitByEventDays(accepted.subList(start, end))) {
                persistFlowChunk(anchor, chunk, unclassifiedSkips);
            }
        }
    }

    /** Keeps arrival order and starts a new insert before the ClickHouse partition limit is passed. */
    static List<List<CanonicalFlowRecord>> splitByEventDays(List<CanonicalFlowRecord> rows) {
        List<List<CanonicalFlowRecord>> parts = new ArrayList<>();
        Set<Long> days = new HashSet<>();
        int start = 0;
        for (int i = 0; i < rows.size(); i++) {
            long day = Math.floorDiv(rows.get(i).eventTime().getEpochSecond(), 86_400L);
            if (!days.contains(day) && days.size() == MAX_FLOW_DAYS_PER_INSERT) {
                parts.add(rows.subList(start, i));
                days.clear();
                start = i;
            }
            days.add(day);
        }
        parts.add(rows.subList(start, rows.size()));
        return parts;
    }

    private void persistFlowChunk(
            ConsumerRecord<String, String> anchor,
            List<CanonicalFlowRecord> chunk,
            int[] unclassifiedSkips
    ) {
        try {
            insertFlowChunkWithRetries(anchor, chunk, true);
        } catch (ClickHouseClient.ClickHouseRejectedRecordException rejected) {
            if (chunk.size() == 1) {
                noteSkippedFlowRecord(anchor, rejected);
            } else {
                isolateRejectedFlowChunk(anchor, chunk, unclassifiedSkips);
            }
        } catch (ClickHouseClient.ClickHouseUnclassifiedFlowException unclassified) {
            if (chunk.size() > 1) {
                int middle = chunk.size() / 2;
                persistFlowChunk(anchor, chunk.subList(0, middle), unclassifiedSkips);
                persistFlowChunk(anchor, chunk.subList(middle, chunk.size()), unclassifiedSkips);
                return;
            }
            if (unclassifiedSkips[0] >= MAX_UNCLASSIFIED_FLOW_SKIPS) {
                insertFlowChunkWithRetries(anchor, chunk, false);
                return;
            }
            unclassifiedSkips[0]++;
            noteSkippedFlowRecord(anchor, unclassified);
        }
    }

    private void isolateRejectedFlowChunk(
            ConsumerRecord<String, String> anchor,
            List<CanonicalFlowRecord> chunk,
            int[] unclassifiedSkips
    ) {
        for (CanonicalFlowRecord flow : chunk) {
            persistFlowChunk(anchor, List.of(flow), unclassifiedSkips);
        }
    }

    private void insertFlowChunkWithRetries(
            ConsumerRecord<String, String> anchor,
            List<CanonicalFlowRecord> chunk,
            boolean mayIsolateUnclassified
    ) {
        Exception lastException = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                clickHouseClient.insertFlowBatch(chunk);
                return;
            } catch (ClickHouseClient.ClickHouseRejectedRecordException rejected) {
                throw rejected;
            } catch (Exception e) {
                ClickHouseClient.ClickHouseRejectedRecordException rejected = findRejectedCause(e);
                if (rejected != null) {
                    throw rejected;
                }
                lastException = e;
            }
            final int attemptNumber = attempt;
            final String failureClass = lastException.getClass().getSimpleName();
            SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.CLICKHOUSE_INSERT_FAILED, () ->
                    log.warn(
                            "ClickHouse flow batch insert attempt {}/{} failed for topic={} partition={} offset={} batchSize={} failureClass={}",
                            attemptNumber,
                            maxRetries,
                            anchor == null ? "unknown" : anchor.topic(),
                            anchor == null ? -1 : anchor.partition(),
                            anchor == null ? -1L : anchor.offset(),
                            chunk.size(),
                            failureClass
                    )
            );
            if (attempt < maxRetries) {
                sleepBackoff(attempt);
            }
        }

        if (mayIsolateUnclassified
                && lastException instanceof ClickHouseClient.ClickHouseUnclassifiedFlowException unclassified
                && clickHouseClient.flowTableAcceptsInserts()) {
            throw unclassified;
        }

        metrics.recordConsumerDegraded(CoreSupportabilityEventCodes.TELEMETRY_CLICKHOUSE_UNAVAILABLE);
        final String exhaustedFailureClass = lastException == null
                ? "unknown"
                : lastException.getClass().getSimpleName();
        SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.TELEMETRY_RETRIES_EXHAUSTED, () ->
                log.error(
                        "ClickHouse flow batch retries exhausted for topic={} partition={} offset={} batchSize={} attempts={} failureClass={}. Offset will NOT progress.",
                        anchor == null ? "unknown" : anchor.topic(),
                        anchor == null ? -1 : anchor.partition(),
                        anchor == null ? -1L : anchor.offset(),
                        chunk.size(),
                        maxRetries,
                        exhaustedFailureClass
                )
        );
        throw new RuntimeException(
                "ClickHouse persistence unavailable; stopping offset progression at offset "
                        + (anchor == null ? -1L : anchor.offset()),
                lastException
        );
    }

    private void noteSkippedFlowRecord(ConsumerRecord<String, String> record, Throwable failure) {
        logPoisonEvent(record, failure);
        metrics.recordFlowConsumerPoisonSkipped();
    }

    private void skipBadFlowRecord(
            ConsumerRecord<String, String> record,
            Acknowledgment acknowledgment,
            Throwable failure
    ) {
        noteSkippedFlowRecord(record, failure);
        if (acknowledgment != null) {
            acknowledgment.acknowledge();
        }
    }

    private void sleepBackoff(int attempt) {
        try {
            Thread.sleep(backoffMs * (1L << (attempt - 1)));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Consumer retry interrupted", ie);
        }
    }

    private void logPoisonEvent(ConsumerRecord<String, String> record, Throwable failure) {
        String topic = record == null ? "unknown" : record.topic();
        int partition = record == null ? -1 : record.partition();
        long offset = record == null ? -1L : record.offset();
        String failureClass = failure == null ? "UnknownException" : failure.getClass().getSimpleName();
        int payloadBytes = (record == null || record.value() == null)
                ? 0
                : record.value().getBytes(StandardCharsets.UTF_8).length;
        SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.TELEMETRY_POISON_EVENT, () ->
                log.error(
                        "Poison/malformed telemetry message from Kafka topic={} partition={} offset={} failureClass={} payloadBytes={} code={}",
                        topic,
                        partition,
                        offset,
                        failureClass,
                        payloadBytes,
                        ERR_KAFKA_POISON_EVENT
                )
        );
    }

    /** ingestTime is supplied by the sender, so the broker timestamp bounds how far ahead a row may be. */
    private static void requireNotAheadOfBroker(CanonicalFlowRecord flow, long brokerTimestampMs) {
        if (brokerTimestampMs > 0
                && flow.eventTime().isAfter(Instant.ofEpochMilli(brokerTimestampMs).plus(ClickHouseClient.MAX_FLOW_CLOCK_LEAD))) {
            throw new IllegalArgumentException("Canonical flow eventTime is ahead of the broker timestamp");
        }
    }

    private CanonicalFlowRecord parseAndValidateFlowRecord(String payload) throws Exception {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("flow payload must not be blank");
        }
        JsonNode root = objectMapper.readTree(payload);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("flow payload is not a JSON object");
        }
        CanonicalFlowRecord flow = objectMapper.treeToValue(root, CanonicalFlowRecord.class);
        ClickHouseClient.validateFlowRecord(flow);
        return flow;
    }

    private static ClickHouseClient.ClickHouseRejectedRecordException findRejectedCause(Throwable throwable) {
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth < 16) {
            if (cursor instanceof ClickHouseClient.ClickHouseRejectedRecordException rejected) {
                return rejected;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return null;
    }

    private Runnable resolveInsert(String payload) throws Exception {
        Object observation = parseMetric(payload);
        return () -> {
            try {
                if (observation instanceof CanonicalCounterObservation counter) {
                    clickHouseClient.insertCounterBatch(List.of(counter));
                } else {
                    clickHouseClient.insertNumericBatch(List.of((CanonicalObservation) observation));
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
    }

    /** A {@link CanonicalCounterObservation} or a {@link CanonicalObservation}; anything else is poison. */
    private Object parseMetric(String payload) throws Exception {
        JsonNode root = objectMapper.readTree(payload);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("telemetry payload is not a JSON object");
        }

        String kind = root.path("observationKind").asText("").trim();
        if (CanonicalCounterObservation.KIND.equals(kind) || root.hasNonNull("counterValue")) {
            CanonicalCounterObservation counter = objectMapper.treeToValue(root, CanonicalCounterObservation.class);
            if (counter.counterValue() == null || counter.counterValue().isBlank()) {
                throw new IllegalArgumentException("Counter64 payload missing counterValue");
            }
            // Counter64 has one authoritative exact value field. Any ordinary numeric
            // value alias makes the event ambiguous and must fail closed.
            if (root.has("value")) {
                throw new IllegalArgumentException("Counter64 payload must not also contain numeric value");
            }
            return counter;
        }

        if (!root.has("value") || !root.get("value").isNumber()) {
            throw new IllegalArgumentException("numeric telemetry payload missing numeric value");
        }
        return objectMapper.treeToValue(root, CanonicalObservation.class);
    }
}
