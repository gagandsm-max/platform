package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.dto.ValidatedTelemetryBatch;
import com.platform.core.logging.CoreSupportabilityEventCodes;
import com.platform.core.logging.SupportabilityMdc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Component
public class KafkaTelemetryProducer {
    private static final Logger log = LoggerFactory.getLogger(KafkaTelemetryProducer.class);
    public static final String TOPIC_TELEMETRY_NUMERIC = "telemetry.numeric.v1";
    public static final String TOPIC_TELEMETRY_FLOW = "telemetry.flow.v1";

    /** Whole-batch wall-clock deadline compatible with the 60s publisher lease. */
    public static final long BATCH_PUBLICATION_DEADLINE_SECONDS = 20L;

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final IngestionMetrics metrics;
    private final long batchDeadlineSeconds;
    private final String topic;
    private final String flowTopic;

    public KafkaTelemetryProducer(
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            IngestionMetrics metrics,
            long batchDeadlineSeconds
    ) {
        this(kafkaTemplate, objectMapper, metrics, batchDeadlineSeconds, TOPIC_TELEMETRY_FLOW);
    }

    @Autowired
    public KafkaTelemetryProducer(
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            IngestionMetrics metrics,
            @Value("${platform.kafka.batch-publish-deadline-seconds:20}") long batchDeadlineSeconds,
            @Value("${platform.ingestion.kafka.flow-topic:telemetry.flow.v1}") String flowTopic
    ) {
        if (batchDeadlineSeconds <= 0 || batchDeadlineSeconds > BATCH_PUBLICATION_DEADLINE_SECONDS) {
            throw new IllegalArgumentException(
                    "platform.kafka.batch-publish-deadline-seconds must be >0 and <="
                            + BATCH_PUBLICATION_DEADLINE_SECONDS
                            + " to remain compatible with the 60s publisher lease; got "
                            + batchDeadlineSeconds
            );
        }
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
        this.batchDeadlineSeconds = batchDeadlineSeconds;
        this.topic = TOPIC_TELEMETRY_NUMERIC;
        this.flowTopic = (flowTopic == null || flowTopic.isBlank()) ? TOPIC_TELEMETRY_FLOW : flowTopic.trim();
    }

    public boolean isTransactionCapable() {
        return kafkaTemplate != null && kafkaTemplate.isTransactional();
    }

    /**
     * Publishes all numeric and Counter64 observations of a batch in one atomic Kafka transaction.
     * Mixed batches remain inside the same transactional boundary (PR #81).
     * Agent numeric-only callers should wrap with {@link TelemetryObservationBatch#ofNumeric(List)}.
     * Whole-batch wall-clock deadline is bounded (default 20s) for publisher-lease compatibility.
     */
    public void publishBatchTransactionally(TelemetryObservationBatch batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        publishTypedBatchTransactionally(new ValidatedTelemetryBatch(batch, List.of()));
    }

    /**
     * Publishes flow records atomically in one Kafka transaction to telemetry.flow.v1.
     */
    public void publishFlowsTransactionally(List<CanonicalFlowRecord> flows) {
        if (flows == null || flows.isEmpty()) {
            return;
        }
        publishTypedBatchTransactionally(new ValidatedTelemetryBatch(null, flows));
    }

    /**
     * Publishes numeric, Counter64, and flow records of a validated batch in one atomic
     * Kafka transaction. Whole-batch wall-clock deadline is bounded (default 20s).
     */
    public void publishTypedBatchTransactionally(ValidatedTelemetryBatch batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        int metricCount = batch.metrics() == null ? 0 : batch.metrics().size();
        int flowCount = batch.flows().size();
        int totalCount = metricCount + flowCount;
        String logTopic = flowCount > 0 && metricCount == 0 ? flowTopic : topic;

        if (!isTransactionCapable()) {
            metrics.recordKafkaFailure(CoreSupportabilityEventCodes.KAFKA_PUBLICATION_FAILED);
            throw new IngestionException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "ERR_KAFKA_TRANSACTIONS_UNAVAILABLE",
                    "Kafka producer is not configured for transactions; atomic batch publication is required"
            );
        }

        long startTime = System.currentTimeMillis();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(batchDeadlineSeconds);
        try {
            kafkaTemplate.executeInTransaction(operations -> {
                try {
                    if (batch.metrics() != null) {
                        for (CanonicalObservation obs : batch.metrics().numericObservations()) {
                            sendOne(operations, topic, obs.sequenceId(), objectMapper.writeValueAsString(obs), deadlineNanos);
                        }
                        for (CanonicalCounterObservation obs : batch.metrics().counterObservations()) {
                            sendOne(operations, topic, obs.sequenceId(), objectMapper.writeValueAsString(obs), deadlineNanos);
                        }
                    }
                    for (CanonicalFlowRecord flow : batch.flows()) {
                        sendOne(operations, flowTopic, flow.sequenceId(), objectMapper.writeValueAsString(flow), deadlineNanos);
                    }
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new RuntimeException("Failed to serialize telemetry observation for Kafka", e);
                }
                return true;
            });
            metrics.recordKafkaPublish(totalCount, System.currentTimeMillis() - startTime);
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.KAFKA_PUBLICATION_FAILED, () ->
                    log.error(
                            "Kafka atomic batch publication failed after {}ms for topic={} count={} failureClass={}",
                            duration,
                            logTopic,
                            totalCount,
                            e.getClass().getSimpleName()
                    )
            );
            metrics.recordKafkaFailure(CoreSupportabilityEventCodes.KAFKA_PUBLICATION_FAILED);
            throw new IngestionException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "ERR_KAFKA_PUBLICATION_FAILED",
                    "Failed to atomically publish telemetry batch to Kafka cluster",
                    e
            );
        }
    }

    private void sendOne(
            KafkaOperations<String, String> operations,
            String targetTopic,
            String key,
            String payload,
            long deadlineNanos
    ) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            throw new RuntimeException("Kafka batch publication exceeded whole-batch deadline of "
                    + batchDeadlineSeconds + "s");
        }
        try {
            CompletableFuture<?> future = operations.send(targetTopic, key, payload);
            future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (Exception e) {
            throw new RuntimeException(
                    "Failed to send observation to Kafka topic=" + targetTopic
                            + " key=" + key
                            + " failureClass=" + e.getClass().getSimpleName(),
                    e
            );
        }
    }
}
