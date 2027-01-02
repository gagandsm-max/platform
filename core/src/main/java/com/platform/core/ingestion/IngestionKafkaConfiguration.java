package com.platform.core.ingestion;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.util.HashMap;
import java.util.Map;

@Configuration
@ConditionalOnClass(KafkaTemplate.class)
public class IngestionKafkaConfiguration {

    @Value("${spring.kafka.producer.transaction-id-prefix:${SPRING_KAFKA_PRODUCER_TRANSACTION_ID_PREFIX:}}")
    private String transactionIdPrefix;

    @Value("${platform.telemetry.flow.consumer.max-batch-size:500}")
    private int flowMaxBatchSize = 500;

    @Bean
    @ConditionalOnMissingBean(ProducerFactory.class)
    public ProducerFactory<String, String> kafkaProducerFactory(KafkaProperties properties) {
        Map<String, Object> producerProperties = properties.buildProducerProperties(null);
        // BUILD-003 safety pins: hostile/external producer properties must not weaken fencing.
        producerProperties.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        producerProperties.put(ProducerConfig.ACKS_CONFIG, "all");
        producerProperties.put(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG, 30_000);
        // Bound Kafka client blocking (including commitTransaction wait) below the 60s publisher lease.
        // This is not a hard wall-clock cancel of executeInTransaction; it limits max.block.ms wait.
        producerProperties.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 20_000);
        DefaultKafkaProducerFactory<String, String> factory = new DefaultKafkaProducerFactory<>(producerProperties);
        if (transactionIdPrefix != null && !transactionIdPrefix.isBlank()) {
            factory.setTransactionIdPrefix(transactionIdPrefix);
        }
        return factory;
    }

    @Bean
    @ConditionalOnMissingBean(KafkaTemplate.class)
    public KafkaTemplate<String, String> kafkaTemplate(ProducerFactory<String, String> producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }

    @Bean
    @ConditionalOnMissingBean(name = "telemetryKafkaListenerContainerFactory")
    public ConcurrentKafkaListenerContainerFactory<String, String> telemetryKafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory
    ) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        // One poll is stored with one insert per table.
        factory.setBatchListener(true);
        // Manual immediate acknowledgement ensures offsets ONLY commit after ClickHouse persistence succeeds
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        // Default error handler with fail-closed recoverer: halts offset progression without skipping failed records
        DefaultErrorHandler errorHandler = new DefaultErrorHandler((record, exception) -> {
            throw new org.springframework.kafka.KafkaException(
                    "Exhausted retries for record at topic=" + record.topic()
                            + " partition=" + record.partition()
                            + " offset=" + record.offset()
                            + "; halting partition progression",
                    exception
            );
        }, new FixedBackOff(500L, 3L));
        errorHandler.setAckAfterHandle(false);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }

    /**
     * Flow listener container factory: retains unacknowledged offsets indefinitely during
     * ClickHouse outages so valid flow records are never dropped or skipped, while permanent
     * poison records are skipped cleanly in {@link ClickHouseTelemetryConsumer#consumeFlow}.
     * The listener is a batch listener so one poll becomes one ClickHouse insert, and the
     * poll is acknowledged only after that insert is accepted.
     */
    @Bean
    @ConditionalOnMissingBean(name = "flowKafkaListenerContainerFactory")
    public ConcurrentKafkaListenerContainerFactory<String, String> flowKafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory,
            @Value("${platform.telemetry.flow.consumer.container-retry-backoff-ms:1000}") long containerRetryBackoffMs
    ) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(boundedFlowConsumerFactory(consumerFactory));
        factory.setBatchListener(true);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        long boundedBackoff = Math.max(10L, containerRetryBackoffMs);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                new FixedBackOff(boundedBackoff, FixedBackOff.UNLIMITED_ATTEMPTS)
        );
        errorHandler.setAckAfterHandle(false);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }

    private ConsumerFactory<String, String> boundedFlowConsumerFactory(ConsumerFactory<String, String> consumerFactory) {
        if (!(consumerFactory instanceof DefaultKafkaConsumerFactory<?, ?> base)) {
            return consumerFactory;
        }
        Map<String, Object> props = new HashMap<>(base.getConfigurationProperties());
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, ClickHouseTelemetryConsumer.boundFlowBatchSize(flowMaxBatchSize));
        return new DefaultKafkaConsumerFactory<>(props);
    }
}
