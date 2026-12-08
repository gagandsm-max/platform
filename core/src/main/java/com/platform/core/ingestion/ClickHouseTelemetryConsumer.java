package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.health.TelemetryArrivalListener;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.logging.CoreSupportabilityEventCodes;
import com.platform.core.logging.SupportabilityMdc;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class ClickHouseTelemetryConsumer {
    private static final Logger log = LoggerFactory.getLogger(ClickHouseTelemetryConsumer.class);
    private static final String ERR_KAFKA_POISON_EVENT = "ERR_KAFKA_POISON_EVENT";

    private final ClickHouseClient clickHouseClient;
    private final ObjectMapper objectMapper;
    @Value("${platform.ingestion.kafka.event-topic:telemetry.event.v1}")
    private String eventTopic = "telemetry.event.v1";
    @Value("${platform.ingestion.kafka.flow-topic:telemetry.flow.v1}")
    private String flowTopic = "telemetry.flow.v1";
    @Value("${platform.ingestion.kafka.log-topic:telemetry.log.v1}")
    private String logTopic = "telemetry.log.v1";

    private String typedTopic(com.platform.core.ingestion.typed.CanonicalTypedObservation obs) {
        return switch(obs.topic()) {
            case "telemetry.event.v1" -> eventTopic;
            case "telemetry.flow.v1" -> flowTopic;
            case "telemetry.log.v1" -> logTopic;
            default -> throw new IllegalArgumentException("Unsupported typed destination");
        };
    }

    private final IngestionMetrics metrics;
    private final int maxRetries;
    private final long backoffMs;
    private final TelemetryArrivalListener arrivalListener;

    public ClickHouseTelemetryConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics
    ) {
        this(clickHouseClient, objectMapper, metrics, 5, 200, null);
    }

    public ClickHouseTelemetryConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics,
            int maxRetries,
            long backoffMs
    ) {
        this(clickHouseClient, objectMapper, metrics, maxRetries, backoffMs, null);
    }

    @Autowired
    public ClickHouseTelemetryConsumer(
            ClickHouseClient clickHouseClient,
            ObjectMapper objectMapper,
            IngestionMetrics metrics,
            @Value("${platform.telemetry.consumer.max-retries:5}") int maxRetries,
            @Value("${platform.telemetry.consumer.backoff-ms:200}") long backoffMs,
            @Nullable TelemetryArrivalListener arrivalListener
    ) {
        this.clickHouseClient = clickHouseClient;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
        this.maxRetries = maxRetries;
        this.backoffMs = backoffMs;
        this.arrivalListener = arrivalListener;
    }

    @KafkaListener(
            topics = {"${platform.ingestion.kafka.topic:telemetry.numeric.v1}", "${platform.ingestion.kafka.event-topic:telemetry.event.v1}", "${platform.ingestion.kafka.flow-topic:telemetry.flow.v1}", "${platform.ingestion.kafka.log-topic:telemetry.log.v1}"},
            groupId = "${spring.kafka.consumer.group-id:platform-core-group}",
            autoStartup = "${platform.telemetry.consumer.enabled:false}",
            containerFactory = "telemetryKafkaListenerContainerFactory"
    )
    public void consume(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        final Runnable insert;
        try {
            insert = resolveInsert(record.topic(), record.key(), record.value());
        } catch (Exception e) {
            String failureClass = e.getClass().getSimpleName();
            int payloadBytes = record.value() == null
                    ? 0
                    : record.value().getBytes(StandardCharsets.UTF_8).length;
            SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.TELEMETRY_POISON_EVENT, () ->
                    log.error(
                            "Poison/malformed telemetry message from Kafka topic={} partition={} offset={} failureClass={} payloadBytes={} code={}",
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
                    "Malformed Kafka telemetry message at offset " + record.offset()
            );
        }

        Exception lastException = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                insert.run();
                if (acknowledgment != null) {
                    acknowledgment.acknowledge();
                }
                metrics.recordConsumerHealthy();
                notifyArrivalSafely(record.value());
                return;
            } catch (Exception e) {
                lastException = e;
                final int attemptNumber = attempt;
                final String failureClass = e.getClass().getSimpleName();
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
                    try {
                        Thread.sleep(backoffMs * (1L << (attempt - 1)));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Consumer retry interrupted", ie);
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

    private Runnable resolveInsert(String topic, String key, String payload) throws Exception {
        JsonNode root = objectMapper.readTree(payload);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("telemetry payload is not a JSON object");
        }

        String kind = root.path("observationKind").asText("").trim();
        if (com.platform.core.ingestion.typed.CanonicalTypedObservation.KIND.equals(kind)) {
            try (var parser = objectMapper.copy().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).createParser(payload)) {
                root=objectMapper.readTree(parser);
                if(parser.nextToken()!=null)throw new IllegalArgumentException("Trailing typed Kafka data");
            }
            var typedFields = java.util.Set.of("observationKind","schemaVersion","tenantId","sensorId","entityId","sequenceId","timestamp","recordType","sourceProtocol","quality","status","payloadJson");
            root.fieldNames().forEachRemaining(field -> {if(!typedFields.contains(field))throw new IllegalArgumentException("Unknown canonical typed field");});
            if(!root.path("schemaVersion").isIntegralNumber() || !root.path("schemaVersion").canConvertToInt() || root.path("schemaVersion").intValue()!=1)
                throw new IllegalArgumentException("Invalid canonical typed version");
            var typed = objectMapper.treeToValue(root,com.platform.core.ingestion.typed.CanonicalTypedObservation.class);
            new com.platform.core.ingestion.typed.TypedEvidenceDecoder(objectMapper).validateStored(typed);
            if (!typed.sequenceId().equals(key)) throw new IllegalArgumentException("Typed evidence sequence key mismatch");
            if (!typedTopic(typed).equals(topic)) throw new IllegalArgumentException("Typed evidence topic mismatch");
            return () -> {try {clickHouseClient.insertTypedBatch(List.of(typed));} catch(Exception e) {throw new RuntimeException(e);}};
        }
        if (eventTopic.equals(topic) || flowTopic.equals(topic) || logTopic.equals(topic)) throw new IllegalArgumentException("Non-typed payload on typed evidence topic");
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
            return () -> {
                try {
                    clickHouseClient.insertCounterBatch(List.of(counter));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
        }

        if (!root.has("value") || !root.get("value").isNumber()) {
            throw new IllegalArgumentException("numeric telemetry payload missing numeric value");
        }
        CanonicalObservation obs = objectMapper.treeToValue(root, CanonicalObservation.class);
        return () -> {
            try {
                clickHouseClient.insertNumericBatch(List.of(obs));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
    }

    private void notifyArrivalSafely(String payload) {
        if (arrivalListener == null || payload == null) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(payload);
            String tenantRaw = root.path("tenantId").asText("").trim();
            if (tenantRaw.isEmpty()) {
                return;
            }
            UUID tenantId = UUID.fromString(tenantRaw);
            Instant observedAt = Instant.now();
            String tsRaw = root.path("timestamp").asText("").trim();
            if (!tsRaw.isEmpty()) {
                try {
                    observedAt = Instant.parse(tsRaw);
                } catch (Exception ignored) {
                    // Use current UTC instant if telemetry timestamp format is non-ISO
                }
            }
            arrivalListener.onTelemetryPersisted(tenantId, observedAt);
        } catch (Exception ignored) {
            // Ingestion throughput and ACK durability strictly take precedence over evaluation signaling.
        }
    }
}
