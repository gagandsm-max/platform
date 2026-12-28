package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.logging.CoreSupportabilityEventCodes;
import com.platform.core.logging.SupportabilityMdc;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Consumes canonical flow records from Kafka {@code telemetry.flow.v1} and writes
 * them idempotently to ClickHouse {@code platform.flow_record_raw}.
 * Fails closed on malformed poison events and stops offset progression when ClickHouse
 * retries are exhausted.
 */
@Component
public class ClickHouseFlowConsumer {
    private static final Logger log = LoggerFactory.getLogger(ClickHouseFlowConsumer.class);
    private static final String ERR_KAFKA_POISON_EVENT = "ERR_KAFKA_POISON_EVENT";

    private final ClickHouseClient clickHouseClient;
    private final ObjectMapper objectMapper;
    private final IngestionMetrics metrics;
    private final int maxRetries;
    private final long backoffMs;

    public ClickHouseFlowConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics
    ) {
        this(clickHouseClient, objectMapper, metrics, 5, 200);
    }

    @Autowired
    public ClickHouseFlowConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics,
            @Value("${platform.telemetry.consumer.max-retries:5}") int maxRetries,
            @Value("${platform.telemetry.consumer.backoff-ms:200}") long backoffMs
    ) {
        this.clickHouseClient = clickHouseClient;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
        this.maxRetries = maxRetries;
        this.backoffMs = backoffMs;
    }

    @KafkaListener(
            topics = "${platform.ingestion.kafka.flow-topic:telemetry.flow.v1}",
            groupId = "${spring.kafka.consumer.group-id:platform-core-group}",
            autoStartup = "${platform.telemetry.consumer.enabled:false}",
            containerFactory = "telemetryKafkaListenerContainerFactory"
    )
    public void consume(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        final CanonicalFlowRecord flow;
        try {
            if (record.value() == null || record.value().isBlank()) {
                throw new IllegalArgumentException("flow payload is blank");
            }
            flow = objectMapper.readValue(record.value(), CanonicalFlowRecord.class);
        } catch (Exception e) {
            String failureClass = e.getClass().getSimpleName();
            int payloadBytes = record.value() == null
                    ? 0
                    : record.value().getBytes(StandardCharsets.UTF_8).length;
            SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.TELEMETRY_POISON_EVENT, () ->
                    log.error(
                            "Poison/malformed flow message from Kafka topic={} partition={} offset={} failureClass={} payloadBytes={} code={}",
                            record.topic(),
                            record.partition(),
                            record.offset(),
                            failureClass,
                            payloadBytes,
                            ERR_KAFKA_POISON_EVENT
                    )
            );
            metrics.recordConsumerPoisonEvent(record.topic(), record.offset(), failureClass);
            throw new IngestionException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    ERR_KAFKA_POISON_EVENT,
                    "Malformed Kafka flow message at offset " + record.offset()
            );
        }

        Exception lastException = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                clickHouseClient.insertFlowBatch(List.of(flow));
                if (acknowledgment != null) {
                    acknowledgment.acknowledge();
                }
                metrics.recordConsumerHealthy();
                return;
            } catch (Exception e) {
                lastException = e;
                final int attemptNumber = attempt;
                final String failureClass = e.getClass().getSimpleName();
                SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.CLICKHOUSE_INSERT_FAILED, () ->
                        log.warn(
                                "ClickHouse flow insert attempt {}/{} failed for topic={} partition={} offset={} failureClass={}",
                                attemptNumber,
                                maxRetries,
                                record.topic(),
                                record.partition(),
                                record.offset(),
                                failureClass
                        )
                );
                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(backoffMs * (1L << (attempt - 1)));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Flow consumer retry interrupted", ie);
                    }
                }
            }
        }

        metrics.recordConsumerDegraded(CoreSupportabilityEventCodes.TELEMETRY_CLICKHOUSE_UNAVAILABLE);
        final String exhaustedFailureClass = lastException == null
                ? "unknown"
                : lastException.getClass().getSimpleName();
        SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.TELEMETRY_RETRIES_EXHAUSTED, () ->
                log.error(
                        "ClickHouse retries exhausted for flow topic={} partition={} offset={} attempts={} failureClass={}. Offset will NOT progress.",
                        record.topic(),
                        record.partition(),
                        record.offset(),
                        maxRetries,
                        exhaustedFailureClass
                )
        );
        throw new RuntimeException(
                "ClickHouse persistence unavailable; stopping flow offset progression at offset " + record.offset(),
                lastException
        );
    }
}
